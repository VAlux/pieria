package dev.alvo.pieria.api.response;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Text is the complete agent-facing output. Metadata deliberately carries no memory bodies.
 *
 * @param deliveryId        the receipt to acknowledge once the text is handed over; only for {@code unseen} requests
 * @param deliveryStatus    why an {@code unseen} request had nothing to offer: {@code all_seen}, {@code pending_delivery}
 *                          or {@code no_match}
 * @param retryAfterSeconds with {@code pending_delivery}, when the earliest competing claim lapses
 */
public record ContextResponse(String text, int tokens, int tokenBudget, String tokenizer,
                              RecallResponse.TemporalContext temporal, List<Piece> pieces,
                              List<Omission> omissions, boolean omissionsTruncated,
                              @JsonInclude(JsonInclude.Include.NON_NULL) String deliveryId,
                              @JsonInclude(JsonInclude.Include.NON_NULL) String deliveryStatus,
                              @JsonInclude(JsonInclude.Include.NON_NULL) Integer retryAfterSeconds) {

  public ContextResponse withDelivery(String id, String status, Integer retryAfter) {
    return new ContextResponse(text, tokens, tokenBudget, tokenizer, temporal, pieces, omissions, omissionsTruncated,
      id, status, retryAfter);
  }

  public record Piece(String handle, String owner, String reason, Citation citation, int tokens) {}

  public record Omission(String handle, int tokens, String reason) {}
}
