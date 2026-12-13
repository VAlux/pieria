package dev.alvo.pieria.model.slots;

import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.model.ProviderProbeService;
import dev.alvo.pieria.model.ProviderProbeService.TierResult;
import dev.alvo.pieria.model.provider.ModelProviderAdapter;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The providers-and-slots use cases behind the models API and the status: reads that join the saved
 * assignments with the router's live state, edits that fill in defaults before the
 * {@link ModelSlotRegistry} validates and applies them, and one-call model tests.
 *
 * <p>A slot is reported as serving its fallback only while the cooldown lasts. Once it has expired
 * the next call tries the primary, so the slot reads as back on its primary since the cooldown's end,
 * keeping the reason it last switched.
 */
@Service
public class ModelSlotsService {

  private final ModelSlotRegistry registry;
  private final ModelSlots slots;
  private final ProviderProbeService probe;
  private final Clock clock;

  public ModelSlotsService(ModelSlotRegistry registry, ModelSlots slots, ProviderProbeService probe, Clock clock) {
    this.registry = registry;
    this.slots = slots;
    this.probe = probe;
    this.clock = clock;
  }

  /**
   * A provider as entered: blank text means "not given", and a {@code null} limit keeps the saved one
   * on an update and takes the default on a create. The key never appears in {@link #toString()}.
   */
  public record ProviderDraft(String name, String dialect, String baseUrl, String apiKey, String apiVersion,
                              Integer maxConcurrentCalls) {

    @Override
    public String toString() {
      return "ProviderDraft[name=" + name + ", dialect=" + dialect + ", baseUrl=" + baseUrl + ", apiKey=***"
        + ", apiVersion=" + apiVersion + ", maxConcurrentCalls=" + maxConcurrentCalls + "]";
    }
  }

  /**
   * A model for one role of a slot as entered; {@code null} efforts and prices take the shipped
   * defaults (disabled effort {@code none}, no enabled effort, no price).
   */
  public record AssignmentDraft(String providerId, String model, String disabledEffort, String enabledEffort,
                                Double inputPricePerMillion, Double outputPricePerMillion) {
  }

  /**
   * A saved provider and the assignments that use it, such as {@code "small primary"}.
   */
  public record ProviderOverview(ProviderConnection provider, List<String> usedBy) {
  }

  /**
   * An assignment and the name of the provider it runs on.
   */
  public record AssignedModel(ModelAssignment assignment, String providerName) {
  }

  /**
   * One slot: its running and pending assignments ({@code null} when absent) and which member serves.
   *
   * @param cooldownUntil    when the slot tries its primary again; {@code null} while on the primary
   * @param lastSwitchReason why the slot last moved to its fallback, kept after it returns
   */
  public record SlotOverview(Slot slot, AssignedModel primary, AssignedModel fallback, AssignedModel pendingPrimary,
                             AssignedModel pendingFallback, SlotRole serving, Instant since, Instant cooldownUntil,
                             String lastSwitchReason) {
  }

  /**
   * A slot after a change, and whether part of the change waits for a restart.
   */
  public record SlotChange(SlotOverview slot, boolean restartRequired) {
  }

  public List<ProviderOverview> providers() {
    Map<String, List<String>> usage = registry.usage();
    return registry.providers().stream()
      .map(p -> new ProviderOverview(p, usage.getOrDefault(p.id(), List.of())))
      .toList();
  }

  public ProviderOverview createProvider(ProviderDraft draft) {
    int limit = draft.maxConcurrentCalls() == null ? DefaultProviderSeeder.MAX_CONCURRENT_CALLS
      : draft.maxConcurrentCalls();
    ProviderConnection created = registry.createProvider(connection(null, draft, limit));
    return overview(created);
  }

  /**
   * Saves {@code draft} over provider {@code id}; the registry decides what a blank key means.
   */
  public ProviderOverview updateProvider(String id, ProviderDraft draft) {
    ProviderConnection stored = saved(id);
    int limit = draft.maxConcurrentCalls() == null ? stored.maxConcurrentCalls() : draft.maxConcurrentCalls();
    ProviderConnection updated = registry.updateProvider(id, connection(id, draft, limit));
    return overview(updated);
  }

  /**
   * @throws ProviderInUseException when an assignment still uses the provider
   */
  public void deleteProvider(String id) {
    registry.deleteProvider(id);
  }

  /**
   * The model names the saved provider reports, sorted; empty when it reports none or cannot be read.
   */
  public List<String> providerModels(String id) {
    ProviderConnection provider = saved(id);
    return ModelProviderAdapter.of(provider.dialect()).availableModels(provider).stream().sorted().toList();
  }

  /**
   * The three slots in slot order.
   */
  public List<SlotOverview> slots() {
    List<StoredAssignment> stored = registry.assignments();
    Map<String, String> names = registry.providers().stream()
      .collect(Collectors.toMap(ProviderConnection::id, ProviderConnection::name));
    Map<Slot, SlotState> states = new EnumMap<>(Slot.class);
    slots.states().forEach(s -> states.put(s.slot(), s));
    Instant now = clock.instant();
    List<SlotOverview> result = new ArrayList<>();
    for (Slot slot : Slot.values()) {
      result.add(overview(slot, stored, names, states.get(slot), now));
    }
    return result;
  }

  public SlotOverview slot(Slot slot) {
    return slots().stream().filter(s -> s.slot() == slot).findFirst().orElseThrow();
  }

  /**
   * Sets the primary and/or the fallback of {@code slot}, or clears its fallback; a {@code null} draft
   * keeps the saved one.
   *
   * @throws SlotValidationException when the registry refuses the change
   */
  public SlotChange updateSlot(Slot slot, AssignmentDraft primary, AssignmentDraft fallback, boolean clearFallback,
                               boolean acknowledgeReembed) {
    ModelSlotRegistry.SlotUpdate update = registry.updateSlot(slot, assignment(slot, SlotRole.PRIMARY, primary),
      assignment(slot, SlotRole.FALLBACK, fallback), clearFallback, acknowledgeReembed);
    return new SlotChange(slot(slot), update.restartRequired());
  }

  /**
   * Tries {@code model} for {@code slot} on a saved provider, with its saved key. An embedding result
   * says whether its width matches the running index.
   */
  public TierResult testSaved(String providerId, Slot slot, String model) {
    return compared(slot, probe.probe(saved(providerId), slot, model.strip()));
  }

  /**
   * Tries {@code model} for {@code slot} on an unsaved provider, with only the key it carries.
   *
   * @throws SlotValidationException {@code api_key_required} for an Azure draft with no key, as on save
   */
  public TierResult testDraft(ProviderDraft draft, Slot slot, String model) {
    String name = blank(draft.name()) ? "draft" : draft.name();
    ProviderDialect dialect = dialect(draft.dialect());
    ModelSlotRegistry.requireKeyFor(dialect, draft.apiKey());
    ProviderConnection provider = new ProviderConnection(null, name, dialect,
      draft.baseUrl() == null ? "" : draft.baseUrl().strip(), draft.apiKey(),
      draft.apiVersion() == null ? "" : draft.apiVersion().strip(), 1);
    return compared(slot, probe.probe(provider, slot, model.strip()));
  }

  /**
   * Tries {@code model} for {@code slot} on an unsaved edit of a saved provider: blank fields of
   * {@code draft} keep the saved values, and a blank key takes the saved key only when the base URL
   * keeps its root, by the same rule as {@link ModelSlotRegistry#updateProvider}.
   *
   * @throws SlotValidationException {@code api_key_required} when the edit moves a saved key to
   *                                 another host without entering a new one
   */
  public TierResult testEdit(String providerId, ProviderDraft draft, Slot slot, String model) {
    ProviderConnection stored = saved(providerId);
    String baseUrl = blank(draft.baseUrl()) ? stored.baseUrl() : draft.baseUrl().strip();
    ProviderDialect dialect = blank(draft.dialect()) ? stored.dialect() : dialect(draft.dialect());
    String key = ModelSlotRegistry.keyForEdit(stored, baseUrl, draft.apiKey());
    ModelSlotRegistry.requireKeyFor(dialect, key);
    ProviderConnection edited = new ProviderConnection(null,
      blank(draft.name()) ? stored.name() : draft.name().strip(),
      dialect,
      baseUrl,
      key,
      blank(draft.apiVersion()) ? stored.apiVersion() : draft.apiVersion().strip(),
      1);
    return compared(slot, probe.probe(edited, slot, model.strip()));
  }

  private TierResult compared(Slot slot, TierResult result) {
    return slot == Slot.EMBEDDING ? result.comparedTo(registry.runningEmbedding().dimension()) : result;
  }

  private SlotOverview overview(Slot slot, List<StoredAssignment> stored, Map<String, String> names, SlotState state,
                                Instant now) {
    Function<ModelAssignment, AssignedModel> named = a -> a == null ? null
      : new AssignedModel(a, names.get(a.providerId()));
    AssignedModel primary = named.apply(find(stored, slot, SlotRole.PRIMARY, false));
    AssignedModel fallback = named.apply(find(stored, slot, SlotRole.FALLBACK, false));
    AssignedModel pendingPrimary = named.apply(find(stored, slot, SlotRole.PRIMARY, true));
    AssignedModel pendingFallback = named.apply(find(stored, slot, SlotRole.FALLBACK, true));
    if (state == null) {
      return new SlotOverview(slot, primary, fallback, pendingPrimary, pendingFallback, SlotRole.PRIMARY, null, null,
        null);
    }
    if (state.serving() == SlotRole.FALLBACK && (state.cooldownUntil() == null || !now.isBefore(state.cooldownUntil()))) {
      // The cooldown is over, so the next call goes to the primary.
      return new SlotOverview(slot, primary, fallback, pendingPrimary, pendingFallback, SlotRole.PRIMARY,
        state.cooldownUntil() == null ? state.since() : state.cooldownUntil(), null, state.lastSwitchReason());
    }
    return new SlotOverview(slot, primary, fallback, pendingPrimary, pendingFallback, state.serving(), state.since(),
      state.cooldownUntil(), state.lastSwitchReason());
  }

  private ProviderOverview overview(ProviderConnection provider) {
    return new ProviderOverview(provider, registry.usage().getOrDefault(provider.id(), List.of()));
  }

  private ProviderConnection saved(String id) {
    return registry.providers().stream().filter(p -> p.id().equals(id)).findFirst()
      .orElseThrow(() -> new NotFoundException("No model provider with id '" + id + "'"));
  }

  private static ProviderConnection connection(String id, ProviderDraft draft, int maxConcurrentCalls) {
    return new ProviderConnection(id, draft.name(), dialect(draft.dialect()), draft.baseUrl(), draft.apiKey(),
      draft.apiVersion(), maxConcurrentCalls);
  }

  /**
   * The dialect named by {@code value}; {@code null} when blank, which the registry refuses.
   */
  private static ProviderDialect dialect(String value) {
    if (blank(value)) {
      return null;
    }
    try {
      return ProviderDialect.fromWire(value);
    } catch (IllegalArgumentException e) {
      throw new SlotValidationException("unknown provider dialect '" + value.strip() + "': use openai or azure");
    }
  }

  private static ModelAssignment assignment(Slot slot, SlotRole role, AssignmentDraft draft) {
    if (draft == null) {
      return null;
    }
    return new ModelAssignment(slot, role, draft.providerId(), draft.model(),
      draft.disabledEffort() == null ? DefaultProviderSeeder.DISABLED_EFFORT : draft.disabledEffort().strip(),
      draft.enabledEffort() == null ? DefaultProviderSeeder.ENABLED_EFFORT : draft.enabledEffort().strip(),
      draft.inputPricePerMillion() == null ? 0.0 : draft.inputPricePerMillion(),
      draft.outputPricePerMillion() == null ? 0.0 : draft.outputPricePerMillion(),
      null);
  }

  private static ModelAssignment find(List<StoredAssignment> stored, Slot slot, SlotRole role, boolean pending) {
    return stored.stream()
      .filter(s -> s.pending() == pending && s.assignment().slot() == slot && s.assignment().role() == role)
      .map(StoredAssignment::assignment)
      .findFirst().orElse(null);
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }
}
