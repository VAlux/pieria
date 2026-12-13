package dev.alvo.pieria.api.response;

/**
 * Which model produced a stored asset: the slot, the role in it, the provider's name and the model.
 *
 * @param slot {@code small}, {@code big} or {@code embedding}
 * @param role {@code primary} or {@code fallback}
 */
public record GeneratedBy(String slot, String role, String provider, String model) {
}
