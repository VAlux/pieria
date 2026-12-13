package dev.alvo.pieria.api.response;

import java.util.List;

/**
 * A saved model provider. The API key is never returned; {@code hasApiKey} says whether one is saved.
 *
 * @param usedBy the assignments that use the provider, such as {@code "small primary"} or
 *               {@code "embedding primary (pending)"}
 */
public record ProviderResponse(String id, String name, String dialect, String baseUrl, boolean hasApiKey,
                               String apiVersion, int maxConcurrentCalls, List<String> usedBy) {
}
