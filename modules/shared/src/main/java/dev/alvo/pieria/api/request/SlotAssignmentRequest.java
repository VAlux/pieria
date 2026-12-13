package dev.alvo.pieria.api.request;

/**
 * One model for one role of a slot, replacing the saved one in full. Efforts and prices left
 * {@code null} take the shipped defaults, not the replaced assignment's values: disabled effort
 * {@code none}, no enabled effort, and no price. Efforts are ignored for the
 * {@code embedding} slot.
 *
 * @param inputPricePerMillion  price per million prompt tokens
 * @param outputPricePerMillion price per million completion tokens
 */
public record SlotAssignmentRequest(String providerId, String model, String disabledEffort, String enabledEffort,
                                    Double inputPricePerMillion, Double outputPricePerMillion) {
}
