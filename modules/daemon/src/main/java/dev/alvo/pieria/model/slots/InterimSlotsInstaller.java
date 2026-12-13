package dev.alvo.pieria.model.slots;

import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.model.LegacyProviderConnection;
import org.springframework.stereotype.Component;

/**
 * Installs the three slots from the file-configured provider and models at startup, each with a
 * primary only, until saved providers and slot assignments take over.
 */
@Component
public class InterimSlotsInstaller {

  public InterimSlotsInstaller(PieriaProperties properties, SlotMemberFactory factory, ModelSlots slots) {
    PieriaProperties.Model model = properties.model();
    ProviderConnection provider =
      LegacyProviderConnection.of(properties.provider(), model.maxConcurrentStructuredCalls());
    PieriaProperties.Model.Reasoning reasoning = model.reasoning();
    install(slots, factory, provider, Slot.SMALL, model.extractionModel(), reasoning, null);
    install(slots, factory, provider, Slot.BIG, model.synthesisModel(), reasoning, null);
    install(slots, factory, provider, Slot.EMBEDDING, model.embedding(), reasoning, model.embeddingDimension());
  }

  private static void install(ModelSlots slots, SlotMemberFactory factory, ProviderConnection provider, Slot slot,
                              String modelName, PieriaProperties.Model.Reasoning reasoning, Integer dimension) {
    ModelAssignment assignment = new ModelAssignment(slot, SlotRole.PRIMARY, provider.id(), modelName,
      reasoning.disabledEffort(), reasoning.enabledEffort(), 0.0, 0.0, dimension);
    slots.install(new SlotSnapshot(slot, factory.build(assignment, provider), null));
  }
}
