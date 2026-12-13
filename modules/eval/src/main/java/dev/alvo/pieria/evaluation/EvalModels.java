package dev.alvo.pieria.evaluation;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.alvo.pieria.api.request.ProviderRequest;
import dev.alvo.pieria.model.slots.DefaultProviderSeeder;
import dev.alvo.pieria.model.slots.ModelAssignment;
import dev.alvo.pieria.model.slots.ModelSlotRegistry;
import dev.alvo.pieria.model.slots.ProviderConnection;
import dev.alvo.pieria.model.slots.ProviderDialect;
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
   * Saves the providers, then sets each slot listed. An embedding model change is acknowledged; it
   * takes effect at the daemon's next start.
   */
  public void apply(ModelSlotRegistry registry) {
    for (ProviderRequest provider : providers) {
      ProviderConnection saved = byName(registry, provider.name());
      int limit = provider.maxConcurrentCalls() != null ? provider.maxConcurrentCalls()
        : saved != null ? saved.maxConcurrentCalls() : DefaultProviderSeeder.MAX_CONCURRENT_CALLS;
      ProviderConnection draft = new ProviderConnection(saved == null ? null : saved.id(), provider.name(),
        ProviderDialect.fromWire(provider.dialect()), provider.baseUrl(), provider.apiKey(), provider.apiVersion(),
        limit);
      if (saved == null) {
        registry.createProvider(draft);
      } else {
        registry.updateProvider(saved.id(), draft);
      }
    }
    slots.forEach((name, entry) -> {
      Slot slot = Slot.fromWire(name);
      Objects.requireNonNull(entry.primary(), () -> "the " + name + " slot in the models file needs a primary");
      registry.updateSlot(slot, assignment(registry, slot, SlotRole.PRIMARY, entry.primary()),
        entry.fallback() == null ? null : assignment(registry, slot, SlotRole.FALLBACK, entry.fallback()),
        false, true);
    });
  }

  private static ModelAssignment assignment(ModelSlotRegistry registry, Slot slot, SlotRole role, Member member) {
    ProviderConnection provider = byName(registry, member.provider());
    if (provider == null) {
      throw new IllegalArgumentException("the models file names an unknown provider '" + member.provider()
        + "' for the " + slot.wire() + " " + role.wire());
    }
    return new ModelAssignment(slot, role, provider.id(), member.model(),
      member.disabledEffort() == null ? DefaultProviderSeeder.DISABLED_EFFORT : member.disabledEffort(),
      member.enabledEffort() == null ? DefaultProviderSeeder.ENABLED_EFFORT : member.enabledEffort(),
      member.inputPricePerMillion() == null ? 0.0 : member.inputPricePerMillion(),
      member.outputPricePerMillion() == null ? 0.0 : member.outputPricePerMillion(),
      null);
  }

  private static ProviderConnection byName(ModelSlotRegistry registry, String name) {
    return registry.providers().stream().filter(p -> p.name().equalsIgnoreCase(name)).findFirst().orElse(null);
  }
}
