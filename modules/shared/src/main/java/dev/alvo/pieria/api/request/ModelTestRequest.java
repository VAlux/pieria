package dev.alvo.pieria.api.request;

/**
 * Body of {@code POST /v1/models/test}: try {@code model} for {@code slot} with one minimal call.
 * At least one of {@code providerId} and {@code draft} names the provider:
 * <ul>
 *   <li>{@code providerId} alone: the saved provider, with its saved key.</li>
 *   <li>{@code draft} alone: a new provider, with only the key it carries.</li>
 *   <li>both: an unsaved edit of the saved provider. Blank draft fields keep the saved values, and a
 *   blank key uses the saved one only while the base URL keeps its root; otherwise the draft must
 *   carry its own key, or the call fails with {@code api_key_required}.</li>
 * </ul>
 *
 * @param slot {@code small}, {@code big} or {@code embedding}
 */
public record ModelTestRequest(String providerId, ProviderRequest draft, String slot, String model) {
}
