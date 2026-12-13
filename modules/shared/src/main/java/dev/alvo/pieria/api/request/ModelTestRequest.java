package dev.alvo.pieria.api.request;

/**
 * Body of {@code POST /v1/models/test}: try {@code model} for {@code slot} with one minimal call.
 * Exactly one of {@code providerId} (a saved provider, with its saved key) and {@code draft} (an
 * unsaved provider, with only the key it carries) names the provider.
 *
 * @param slot {@code small}, {@code big} or {@code embedding}
 */
public record ModelTestRequest(String providerId, ProviderRequest draft, String slot, String model) {
}
