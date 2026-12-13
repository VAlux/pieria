package dev.alvo.pieria.model.slots;

/**
 * One model placed in one role of one slot. Prices are per million tokens.
 */
public record ModelAssignment(Slot slot, SlotRole role, String providerId, String model, String disabledEffort,
                              String enabledEffort, double inputPricePerMillion, double outputPricePerMillion,
                              Integer embeddingDimension) {

  public double cost(long promptTokens, long completionTokens) {
    return (promptTokens * inputPricePerMillion + completionTokens * outputPricePerMillion) / 1_000_000.0;
  }
}
