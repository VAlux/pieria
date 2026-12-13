package dev.alvo.pieria.api.response;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Results of provider probes: one tiny call per model. {@code POST /v1/models/test} answers with one
 * {@link Tier}. {@code error} is a sanitized description that never contains the API key or the
 * provider host.
 */
public record ProviderTestResponse(List<Tier> tiers) {

  /**
   * @param tier                the slot probed: {@code small}, {@code big} or {@code embedding}
   * @param errorKind           {@code unauthorized}, {@code not_found}, {@code rate_limited},
   *                            {@code unreachable}, {@code api_key_required} or {@code error}
   * @param embeddingDimensions vector width the embedding model returned (embedding tier only)
   * @param dimensionMatches    whether that width equals the running vector index's width
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Tier(String tier, String model, boolean reachable, long latencyMs, String errorKind, String error,
                     Integer embeddingDimensions, Boolean dimensionMatches) {
  }
}
