package dev.alvo.pieria.evaluation;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.alvo.pieria.api.request.ProviderRequest;
import dev.alvo.pieria.model.slots.ModelSlotsService;
import dev.alvo.pieria.model.slots.ModelSlotsService.AssignmentDraft;
import dev.alvo.pieria.model.slots.ModelSlotsService.ProviderDraft;
import dev.alvo.pieria.model.slots.ProviderConnection;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The providers and slots an eval run uses, read from a {@code --models} JSON file and saved into the
 * eval daemon's throwaway store right after it starts:
 *
 * <pre>{@code
 * {"providers": [{"name": "remote", "dialect": "openai", "baseUrl": "https://…", "apiKey": "…"}],
 *  "slots": {"small": {"primary": {"provider": "remote", "model": "…"},
 *                      "fallback": {"provider": "ollama", "model": "…"}},
 *            "big": {"primary": {…}}, "embedding": {"primary": {…}}}}
 * }</pre>
 *
 * <p>Slots reference providers by name: one listed in the file, or the seeded {@code ollama}. A
 * provider whose name is already saved is updated in place. A slot left out keeps the seeded models,
 * and a slot without a fallback keeps none. Unknown fields fail the read, so a typo cannot silently
 * benchmark the defaults.
 */
public final class EvalModels {

  private final List<ProviderRequest> providers;
  private final Map<String, SlotEntry> slots;

  private EvalModels(List<ProviderRequest> providers, Map<String, SlotEntry> slots) {
    this.providers = providers == null ? List.of() : List.copyOf(providers);
    this.slots = slots == null ? Map.of() : slots;
  }

  /**
   * One role of a slot; efforts and prices left out take the shipped defaults.
   */
  public record Member(String provider, String model, String disabledEffort, String enabledEffort,
                       Double inputPricePerMillion, Double outputPricePerMillion) {
  }

  public record SlotEntry(Member primary, Member fallback) {
  }

  private record ModelsFile(List<ProviderRequest> providers, Map<String, SlotEntry> slots) {
  }

  /**
   * @throws IllegalArgumentException when the file cannot be read or does not have the expected shape
   */
  public static EvalModels read(Path json) {
    try {
      ModelsFile file = new ObjectMapper().readValue(json.toFile(), ModelsFile.class);
      return new EvalModels(file.providers(), file.slots());
    } catch (IOException e) {
      throw new IllegalArgumentException("could not read the models file " + json + ": " + e.getMessage(), e);
    }
  }

  /**
   * Saves the providers, then sets each slot listed, through the same service the models API uses,
   * so a left-out limit, effort or price takes the daemon's own default. An embedding model change is
   * acknowledged; it takes effect at the daemon's next start.
   */
  public void apply(ModelSlotsService service) {
    for (ProviderRequest provider : providers) {
      ProviderDraft draft = new ProviderDraft(provider.name(), provider.dialect(), provider.baseUrl(),
        provider.apiKey(), provider.apiVersion(), provider.maxConcurrentCalls());
      ProviderConnection saved = byName(service, provider.name());
      if (saved == null) {
        service.createProvider(draft);
      } else {
        service.updateProvider(saved.id(), draft);
      }
    }
    slots.forEach((name, entry) -> {
      Slot slot = Slot.fromWire(name);
      Objects.requireNonNull(entry.primary(), () -> "the " + name + " slot in the models file needs a primary");
      service.updateSlot(slot, assignment(service, slot, SlotRole.PRIMARY, entry.primary()),
        entry.fallback() == null ? null : assignment(service, slot, SlotRole.FALLBACK, entry.fallback()),
        false, true);
    });
  }

  private static AssignmentDraft assignment(ModelSlotsService service, Slot slot, SlotRole role, Member member) {
    ProviderConnection provider = byName(service, member.provider());
    if (provider == null) {
      throw new IllegalArgumentException("the models file names an unknown provider '" + member.provider()
        + "' for the " + slot.wire() + " " + role.wire());
    }
    return new AssignmentDraft(provider.id(), member.model(), member.disabledEffort(), member.enabledEffort(),
      member.inputPricePerMillion(), member.outputPricePerMillion());
  }

  private static ProviderConnection byName(ModelSlotsService service, String name) {
    return service.providers().stream().map(ModelSlotsService.ProviderOverview::provider)
      .filter(p -> p.name().equalsIgnoreCase(name)).findFirst().orElse(null);
  }
}
