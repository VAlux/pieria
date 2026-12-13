package dev.alvo.pieria.model.slots;

import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.model.ProviderProbeService;
import dev.alvo.pieria.model.ProviderProbeService.TierResult;
import dev.alvo.pieria.tools.ProviderUrls;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The saved model providers and slot assignments, and what {@link ModelSlots} runs from them.
 *
 * <p>At startup it seeds the shipped local provider on a fresh install, promotes any pending
 * embedding change saved before the restart, and installs every slot from its running assignments.
 * Afterwards each provider or slot change is validated, saved, and installed live, except a change
 * of the embedding primary to another model or width: that re-embeds every memory, so it needs an
 * acknowledgement and is saved as pending until the next start.
 *
 * <p>The serving guard: an embedding member whose model or width differs from the running index
 * identity ({@link #runningEmbedding()}) is never installed, whatever is saved.
 *
 * <p>Every change and every install runs under one lock, so two saves cannot interleave a limiter
 * replacement with a snapshot install.
 */
@Service
@DependsOnDatabaseInitialization
public class ModelSlotRegistry {

  private static final Logger LOGGER = LoggerFactory.getLogger(ModelSlotRegistry.class);

  private final ProviderRepository repo;
  private final SlotMemberFactory factory;
  private final ModelSlots slots;
  private final DefaultProviderSeeder seeder;
  private final ProviderProbeService probe;
  private final Object lock = new Object();

  private volatile EmbeddingSpec runningEmbedding;
  private volatile EmbeddingSpec previousEmbedding;

  public ModelSlotRegistry(ProviderRepository repo, SlotMemberFactory factory, ModelSlots slots,
                           DefaultProviderSeeder seeder, ProviderProbeService probe) {
    this.repo = repo;
    this.factory = factory;
    this.slots = slots;
    this.seeder = seeder;
    this.probe = probe;
  }

  /**
   * Whether a slot change took effect now or waits for a restart.
   */
  public record SlotUpdate(boolean restartRequired) {
  }

  /**
   * The embedding model and vector width the index is built for, and the provider serving it.
   */
  public record EmbeddingSpec(String model, int dimension, ProviderConnection provider) {

    boolean serves(ModelAssignment assignment) {
      return model.equals(assignment.model()) && Objects.equals(dimension, assignment.embeddingDimension());
    }
  }

  @PostConstruct
  public void start() {
    synchronized (lock) {
      try {
        seeder.seedIfEmpty();
      } catch (RuntimeException e) {
        throw new IllegalStateException("could not create the initial model provider: " + e.getMessage(), e);
      }
      EmbeddingSpec before = embeddingSpec(running(repo.assignments()), providersById());
      boolean promotedThisStart = repo.promotePending();
      previousEmbedding = promotedThisStart ? before : null;
      if (promotedThisStart) {
        LOGGER.info("applied the model slot changes saved for this restart");
      }
      installAll();
    }
  }

  /**
   * Installs every slot from its running assignments, leaving out an embedding member that does not
   * serve the running index identity.
   */
  public void installAll() {
    synchronized (lock) {
      Map<String, ProviderConnection> providers = providersById();
      List<ModelAssignment> running = running(repo.assignments());
      EmbeddingSpec spec = embeddingSpec(running, providers);
      runningEmbedding = spec;
      for (Slot slot : Slot.values()) {
        slots.install(snapshot(slot, running, providers, spec));
      }
    }
  }

  public List<ProviderConnection> providers() {
    return repo.providers();
  }

  /**
   * Which assignments use each provider, by provider id: {@code "small primary"},
   * {@code "embedding fallback (pending)"}, and so on, in slot order.
   */
  public Map<String, List<String>> usage() {
    Map<String, List<String>> usage = new LinkedHashMap<>();
    repo.assignments().stream()
      .sorted(Comparator.comparing((StoredAssignment s) -> s.assignment().slot())
        .thenComparing(s -> s.assignment().role())
        .thenComparing(StoredAssignment::pending))
      .forEach(s -> usage.computeIfAbsent(s.assignment().providerId(), _ -> new ArrayList<>()).add(label(s)));
    return usage;
  }

  public ProviderConnection createProvider(ProviderConnection draft) {
    synchronized (lock) {
      ProviderConnection clean = validated(null, draft, draft.apiKey());
      requireUniqueName(clean.name(), null);
      return repo.insertProvider(clean);
    }
  }

  /**
   * Saves {@code draft} over provider {@code id} and re-installs every slot that runs on it. A blank
   * key keeps the stored one when the base URL is unchanged; a changed URL needs a new key unless no
   * key is stored or the new URL is loopback, and then the provider is saved with no key, so a saved
   * key never follows a provider to a new host. Every slot that runs on the provider is built before
   * anything is written, so an edit those slots cannot run on is refused and changes nothing.
   */
  public ProviderConnection updateProvider(String id, ProviderConnection draft) {
    synchronized (lock) {
      ProviderConnection stored = repo.provider(id).orElseThrow(() -> unknownProvider(id));
      String key = draft.apiKey();
      if (blank(key)) {
        boolean sameUrl = ProviderUrls.sameRoot(stored.baseUrl(), draft.baseUrl());
        if (!sameUrl && !blank(stored.apiKey()) && !ProviderUrls.isLoopback(draft.baseUrl())) {
          throw new SlotValidationException("api_key_required: enter the API key for the new base URL");
        }
        key = sameUrl ? stored.apiKey() : "";
      }
      ProviderConnection clean = validated(id, draft, key);
      requireUniqueName(clean.name(), id);
      Map<String, ProviderConnection> providers = new LinkedHashMap<>(providersById());
      providers.put(id, clean);
      List<ModelAssignment> running = running(repo.assignments());
      EmbeddingSpec spec = embeddingSpec(running, providers);
      List<SlotSnapshot> rebuilt = new ArrayList<>();
      for (Slot slot : Slot.values()) {
        if (running.stream().anyMatch(a -> a.slot() == slot && a.providerId().equals(id))) {
          rebuilt.add(buildable(slot, running, providers, spec));
        }
      }
      ProviderConnection updated = repo.updateProvider(clean);
      runningEmbedding = spec;
      rebuilt.forEach(slots::install);
      return updated;
    }
  }

  /**
   * @throws ProviderInUseException when any assignment, running or pending, uses the provider
   */
  public void deleteProvider(String id) {
    synchronized (lock) {
      repo.provider(id).orElseThrow(() -> unknownProvider(id));
      List<String> used = usage().getOrDefault(id, List.of());
      if (!used.isEmpty()) {
        throw new ProviderInUseException(used);
      }
      repo.deleteProvider(id);
    }
  }

  /**
   * Sets the primary and/or the fallback of {@code slot}, or clears its fallback. A {@code null}
   * primary or fallback keeps the saved one. See the class comment for what takes effect when.
   *
   * @throws SlotValidationException when the change is refused
   */
  public SlotUpdate updateSlot(Slot slot, ModelAssignment primary, ModelAssignment fallback, boolean clearFallback,
                               boolean acknowledgeReembed) {
    synchronized (lock) {
      if (fallback != null && clearFallback) {
        throw new SlotValidationException("set a fallback or clear it, not both");
      }
      return slot == Slot.EMBEDDING
        ? updateEmbedding(primary, fallback, clearFallback, acknowledgeReembed)
        : updateChat(slot, primary, fallback, clearFallback);
    }
  }

  /**
   * The embedding model and width the vector index is built for this run.
   */
  public EmbeddingSpec runningEmbedding() {
    return runningEmbedding;
  }

  /**
   * The embedding that ran before a pending change was promoted at this start; {@code null} when no
   * pending change was promoted.
   */
  public EmbeddingSpec previousEmbeddingIfPromoted() {
    return previousEmbedding;
  }

  /**
   * Whether any running or pending assignment points at a provider outside this machine.
   */
  public boolean anyRemote() {
    Map<String, ProviderConnection> providers = providersById();
    return repo.assignments().stream()
      .map(s -> providers.get(s.assignment().providerId()))
      .anyMatch(p -> p != null && !p.isLoopback());
  }

  /**
   * Probes the three slots on a draft of the small slot's running provider, for the console's
   * pre-save provider test. Blank fields keep the running value; a blank key borrows the saved one
   * only for the saved base URL. The embedding result says whether its width matches the index.
   */
  public List<TierResult> probeRunningDraft(String dialect, String baseUrl, String apiKey, String apiVersion,
                                            String smallModel, String bigModel, String embeddingModel) {
    SlotMember small = slots.snapshot(Slot.SMALL).primary();
    ProviderConnection running = small.provider();
    ProviderConnection draft = new ProviderConnection(running.id(), running.name(),
      blank(dialect) ? running.dialect() : ProviderDialect.fromWire(dialect),
      blank(baseUrl) ? running.baseUrl() : baseUrl.strip(),
      blank(apiKey) ? null : apiKey,
      blank(apiVersion) ? running.apiVersion() : apiVersion.strip(),
      1);
    String smallName = blank(smallModel) ? small.assignment().model() : smallModel.strip();
    String big = blank(bigModel) ? slots.snapshot(Slot.BIG).primary().assignment().model() : bigModel.strip();
    EmbeddingSpec index = runningEmbedding;
    String embedding = blank(embeddingModel) ? index.model() : embeddingModel.strip();
    try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<TierResult> smallResult = pool.submit(() -> probe.probe(draft, Slot.SMALL, smallName));
      Future<TierResult> bigResult = pool.submit(() -> probe.probe(draft, Slot.BIG, big));
      Future<TierResult> vectors = pool.submit(() -> probe.probe(draft, Slot.EMBEDDING, embedding));
      return List.of(smallResult.get(), bigResult.get(), vectors.get().comparedTo(index.dimension()));
    } catch (Exception e) {
      throw new IllegalStateException("provider probe was interrupted", e);
    }
  }

  private SlotUpdate updateChat(Slot slot, ModelAssignment primary, ModelAssignment fallback, boolean clearFallback) {
    ModelAssignment newPrimary = primary == null ? null : chatAssignment(slot, SlotRole.PRIMARY, primary);
    ModelAssignment newFallback = fallback == null ? null : chatAssignment(slot, SlotRole.FALLBACK, fallback);
    List<ModelAssignment> after = running(repo.assignments());
    if (newPrimary != null) {
      after = replaced(after, newPrimary);
    }
    if (newFallback != null) {
      after = replaced(after, newFallback);
    } else if (clearFallback) {
      after = without(after, slot, SlotRole.FALLBACK);
    }
    SlotSnapshot snapshot = buildable(slot, after, providersById(), runningEmbedding);
    if (newPrimary != null) {
      repo.putAssignment(newPrimary, false);
    }
    if (newFallback != null) {
      repo.putAssignment(newFallback, false);
    } else if (clearFallback) {
      repo.removeAssignment(slot, SlotRole.FALLBACK, false);
    }
    slots.install(snapshot);
    return new SlotUpdate(false);
  }

  private SlotUpdate updateEmbedding(ModelAssignment primary, ModelAssignment fallback, boolean clearFallback,
                                     boolean acknowledgeReembed) {
    List<StoredAssignment> stored = repo.assignments();
    ModelAssignment runningPrimary = find(stored, SlotRole.PRIMARY, false);
    if (runningPrimary == null) {
      throw new IllegalStateException("the embedding slot has no running primary");
    }
    ModelAssignment pendingPrimary = find(stored, SlotRole.PRIMARY, true);
    ModelAssignment runningFallback = find(stored, SlotRole.FALLBACK, false);
    ModelAssignment pendingFallback = find(stored, SlotRole.FALLBACK, true);

    ModelAssignment newPrimary = null;
    boolean primaryPending = false;
    if (primary != null) {
      newPrimary = probedEmbedding(SlotRole.PRIMARY, primary);
      if (!sameIndex(newPrimary, runningPrimary)) {
        if (!acknowledgeReembed) {
          throw new SlotValidationException(
            "changing the embedding model re-embeds every memory; acknowledge to continue");
        }
        primaryPending = true;
      }
    }
    // The primary a fallback has to back once this request is saved: pending if there is one.
    ModelAssignment effective = newPrimary != null ? newPrimary
      : pendingPrimary != null ? pendingPrimary : runningPrimary;
    boolean effectivePending = newPrimary != null ? primaryPending : pendingPrimary != null;

    ModelAssignment newFallback = null;
    if (fallback != null) {
      newFallback = probedEmbedding(SlotRole.FALLBACK, fallback);
      if (!sameIndex(newFallback, effective)) {
        throw new SlotValidationException("an embedding fallback must serve the same model and width as its"
          + " primary (" + describe(effective) + "), not " + describe(newFallback));
      }
    } else if (!clearFallback) {
      ModelAssignment existing = effectivePending && pendingFallback != null ? pendingFallback : runningFallback;
      if (existing != null && !sameIndex(existing, effective)) {
        throw new SlotValidationException("the embedding fallback (" + describe(existing) + ") would not match the"
          + " new primary (" + describe(effective) + "); replace or clear the fallback in the same request");
      }
    }

    // The running assignments once this request is saved, built before anything is written.
    List<ModelAssignment> before = running(stored);
    List<ModelAssignment> after = before;
    if (newPrimary != null && !primaryPending) {
      after = replaced(after, newPrimary);
    }
    if (newFallback != null && !effectivePending) {
      after = replaced(after, newFallback);
    } else if (newFallback == null && clearFallback) {
      after = without(after, Slot.EMBEDDING, SlotRole.FALLBACK);
    }
    Map<String, ProviderConnection> providers = providersById();
    EmbeddingSpec spec = embeddingSpec(after, providers);
    SlotSnapshot snapshot = buildable(Slot.EMBEDDING, after, providers, spec);
    if (effectivePending && (primaryPending || newFallback != null)) {
      // A staged member is built too: one that cannot be would fail the start that promotes it.
      List<ModelAssignment> staging = replaced(before, effective);
      if (newFallback != null) {
        staging = replaced(staging, newFallback);
      }
      buildable(Slot.EMBEDDING, staging, providers, embeddingSpec(staging, providers));
    }

    boolean live = false;
    boolean staged = false;
    if (newPrimary != null) {
      if (primaryPending) {
        repo.putAssignment(newPrimary, true);
        staged = true;
      } else {
        // The running model is kept, so any change still waiting for a restart is dropped.
        repo.putAssignment(newPrimary, false);
        repo.removeAssignment(Slot.EMBEDDING, SlotRole.PRIMARY, true);
        repo.removeAssignment(Slot.EMBEDDING, SlotRole.FALLBACK, true);
        live = true;
      }
    }
    if (newFallback != null) {
      repo.putAssignment(newFallback, effectivePending);
      staged |= effectivePending;
      live |= !effectivePending;
    } else if (clearFallback) {
      repo.removeAssignment(Slot.EMBEDDING, SlotRole.FALLBACK, true);
      if (runningFallback != null) {
        repo.removeAssignment(Slot.EMBEDDING, SlotRole.FALLBACK, false);
        live = true;
      }
    }
    if (live) {
      runningEmbedding = spec;
      slots.install(snapshot);
    }
    return new SlotUpdate(staged);
  }

  /**
   * {@link #snapshot} for a save: a member that cannot be built refuses the save, before anything is
   * written, instead of failing the next start.
   */
  private SlotSnapshot buildable(Slot slot, List<ModelAssignment> running, Map<String, ProviderConnection> providers,
                                 EmbeddingSpec index) {
    try {
      return snapshot(slot, running, providers, index);
    } catch (SlotValidationException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new SlotValidationException("the " + slot.wire() + " slot could not be set up with this change: "
        + e.getMessage());
    }
  }

  private SlotSnapshot snapshot(Slot slot, List<ModelAssignment> running, Map<String, ProviderConnection> providers,
                                EmbeddingSpec index) {
    ModelAssignment primary = running.stream().filter(a -> a.slot() == slot && a.role() == SlotRole.PRIMARY)
      .findFirst().orElseThrow(() -> new IllegalStateException("the " + slot.wire() + " slot has no primary"));
    ModelAssignment fallback = running.stream().filter(a -> a.slot() == slot && a.role() == SlotRole.FALLBACK)
      .findFirst().orElse(null);
    if (slot == Slot.EMBEDDING && fallback != null && !index.serves(fallback)) {
      LOGGER.warn("not serving the embedding fallback {}: the index is built for {} at {} dimensions",
        describe(fallback), index.model(), index.dimension());
      fallback = null;
    }
    SlotMember primaryMember = factory.build(primary, provider(providers, primary));
    SlotMember fallbackMember = fallback == null ? null : factory.build(fallback, provider(providers, fallback));
    return new SlotSnapshot(slot, primaryMember, fallbackMember);
  }

  private static List<ModelAssignment> replaced(List<ModelAssignment> running, ModelAssignment a) {
    List<ModelAssignment> result = new ArrayList<>(without(running, a.slot(), a.role()));
    result.add(a);
    return List.copyOf(result);
  }

  private static List<ModelAssignment> without(List<ModelAssignment> running, Slot slot, SlotRole role) {
    return running.stream().filter(a -> a.slot() != slot || a.role() != role).toList();
  }

  private ModelAssignment chatAssignment(Slot slot, SlotRole role, ModelAssignment a) {
    ProviderConnection provider = requireProvider(a.providerId());
    String model = requireModel(a);
    requirePrices(a);
    return new ModelAssignment(slot, role, provider.id(), model, a.disabledEffort(), a.enabledEffort(),
      a.inputPricePerMillion(), a.outputPricePerMillion(), null);
  }

  private ModelAssignment probedEmbedding(SlotRole role, ModelAssignment a) {
    ProviderConnection provider = requireProvider(a.providerId());
    String model = requireModel(a);
    requirePrices(a);
    TierResult result = probe.probe(provider, Slot.EMBEDDING, model);
    if (!result.reachable() || result.embeddingDimensions() == null || result.embeddingDimensions() <= 0) {
      String reason = result.error() == null ? "it returned no vector" : result.error();
      throw new SlotValidationException("could not probe the embedding model '" + model + "': " + reason);
    }
    return new ModelAssignment(Slot.EMBEDDING, role, provider.id(), model, "", "", a.inputPricePerMillion(),
      a.outputPricePerMillion(), result.embeddingDimensions());
  }

  private ProviderConnection requireProvider(String id) {
    if (blank(id)) {
      throw new SlotValidationException("choose a provider");
    }
    return repo.provider(id).orElseThrow(() -> new SlotValidationException("unknown provider: " + id));
  }

  private static String requireModel(ModelAssignment a) {
    if (blank(a.model())) {
      throw new SlotValidationException("enter a model name");
    }
    return a.model().strip();
  }

  private static void requirePrices(ModelAssignment a) {
    if (a.inputPricePerMillion() < 0 || a.outputPricePerMillion() < 0) {
      throw new SlotValidationException("prices cannot be negative");
    }
  }

  private static ProviderConnection validated(String id, ProviderConnection draft, String apiKey) {
    if (blank(draft.name())) {
      throw new SlotValidationException("enter a provider name");
    }
    if (draft.dialect() == null) {
      throw new SlotValidationException("choose a provider dialect");
    }
    if (blank(draft.baseUrl()) || !isHttpUrl(draft.baseUrl())) {
      throw new SlotValidationException("enter the provider's base URL, starting with http:// or https://");
    }
    if (draft.maxConcurrentCalls() < 1) {
      throw new SlotValidationException("max concurrent calls must be at least 1");
    }
    if (draft.dialect() == ProviderDialect.AZURE && blank(apiKey)) {
      throw new SlotValidationException("api_key_required: an Azure provider needs an API key");
    }
    return new ProviderConnection(id, draft.name().strip(), draft.dialect(), draft.baseUrl().strip(),
      apiKey == null ? "" : apiKey, draft.apiVersion() == null ? "" : draft.apiVersion().strip(),
      draft.maxConcurrentCalls());
  }

  private static boolean isHttpUrl(String url) {
    try {
      URI uri = URI.create(url.strip());
      return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
        && uri.getHost() != null;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  private void requireUniqueName(String name, String id) {
    boolean taken = repo.providers().stream()
      .anyMatch(p -> p.name().equalsIgnoreCase(name) && !p.id().equals(id));
    if (taken) {
      throw new SlotValidationException("a provider named '" + name + "' already exists");
    }
  }

  private Map<String, ProviderConnection> providersById() {
    return repo.providers().stream().collect(Collectors.toMap(ProviderConnection::id, Function.identity()));
  }

  private static ProviderConnection provider(Map<String, ProviderConnection> providers, ModelAssignment a) {
    ProviderConnection provider = providers.get(a.providerId());
    if (provider == null) {
      throw new IllegalStateException("the " + a.slot().wire() + " " + a.role().wire()
        + " uses a provider that no longer exists");
    }
    return provider;
  }

  private static EmbeddingSpec embeddingSpec(List<ModelAssignment> running, Map<String, ProviderConnection> providers) {
    ModelAssignment primary = running.stream()
      .filter(a -> a.slot() == Slot.EMBEDDING && a.role() == SlotRole.PRIMARY)
      .findFirst().orElseThrow(() -> new IllegalStateException("the embedding slot has no primary"));
    if (primary.embeddingDimension() == null) {
      throw new IllegalStateException("the embedding primary has no recorded width");
    }
    return new EmbeddingSpec(primary.model(), primary.embeddingDimension(), provider(providers, primary));
  }

  private static List<ModelAssignment> running(List<StoredAssignment> stored) {
    return stored.stream().filter(s -> !s.pending()).map(StoredAssignment::assignment).toList();
  }

  private static ModelAssignment find(List<StoredAssignment> stored, SlotRole role, boolean pending) {
    return stored.stream()
      .filter(s -> s.pending() == pending && s.assignment().slot() == Slot.EMBEDDING && s.assignment().role() == role)
      .map(StoredAssignment::assignment)
      .findFirst().orElse(null);
  }

  private static boolean sameIndex(ModelAssignment a, ModelAssignment b) {
    return a.model().equals(b.model()) && Objects.equals(a.embeddingDimension(), b.embeddingDimension());
  }

  private static String describe(ModelAssignment a) {
    return a.model() + ", width " + a.embeddingDimension();
  }

  private static String label(StoredAssignment s) {
    return s.assignment().slot().wire() + " " + s.assignment().role().wire() + (s.pending() ? " (pending)" : "");
  }

  private static NotFoundException unknownProvider(String id) {
    return new NotFoundException("No model provider with id '" + id + "'");
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }
}
