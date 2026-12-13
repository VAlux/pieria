package dev.alvo.pieria.api.response;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Result of {@code POST /v1/models/test}: one tiny call to one model. {@code error} is a sanitized
 * description that never contains the API key or the provider host.
 *
 * @param tier                the slot probed: {@code small}, {@code big} or {@code embedding}
 * @param errorKind           {@code unauthorized}, {@code not_found}, {@code rate_limited},
 *                            {@code unreachable}, {@code api_key_required} or {@code error}
 * @param embeddingDimensions vector width the embedding model returned (embedding slot only)
 * @param dimensionMatches    whether that width equals the running vector index's width
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ModelTestResponse(String tier, String model, boolean reachable, long latencyMs, String errorKind,
                                String error, Integer embeddingDimensions, Boolean dimensionMatches) {
}
