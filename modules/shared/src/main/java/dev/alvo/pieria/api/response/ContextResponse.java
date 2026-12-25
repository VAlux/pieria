package dev.alvo.pieria.api.response;

import java.util.List;

/** Text is the complete agent-facing output. Metadata deliberately carries no memory bodies. */
public record ContextResponse(String text, int tokens, int tokenBudget, String tokenizer,
                              RecallResponse.TemporalContext temporal, List<Piece> pieces,
                              List<Omission> omissions, boolean omissionsTruncated) {

  public record Piece(String handle, String owner, String reason, Citation citation, int tokens) {}

  public record Omission(String handle, int tokens, String reason) {}
}
