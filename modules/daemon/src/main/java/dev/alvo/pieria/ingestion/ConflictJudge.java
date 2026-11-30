package dev.alvo.pieria.ingestion;

import dev.alvo.pieria.api.response.RevisionResponse;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.temporal.ConflictDecision;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/** The conservative rules a semantic conflict proposal must pass, shared by ingest and sleep. */
public final class ConflictJudge {
  private ConflictJudge() {}

  /** Facts and instructions with resolved timing; code-derived memories stay outside semantic matching. */
  public static boolean eligible(Memory memory) {
    return (memory.type() == MemoryType.FACT || memory.type() == MemoryType.INSTRUCTION)
      && (memory.topicKey() == null || !memory.topicKey().startsWith("code:"))
      && !memory.payload().contains("\"temporal_unresolved\":true");
  }

  /**
   * The one grounded {@code replacement} or {@code correction} among {@code decisions}: its
   * subject, property and quotes appear in both texts and it targets one of {@code candidates}.
   */
  public static Optional<ConflictDecision> accept(String incomingContent, List<RevisionResponse> candidates,
                                                  List<ConflictDecision> decisions) {
    if (decisions == null) return Optional.empty();
    var accepted = decisions.stream().filter(d -> d != null &&
      ("replacement".equals(d.relationship()) || "correction".equals(d.relationship()))
      && grounded(incomingContent, d.incomingEvidence()) && grounded(incomingContent, d.subject())
      && grounded(incomingContent, d.property())
      && candidates.stream().anyMatch(c -> c.revisionId().equals(d.revisionId())
        && grounded(c.content(), d.existingEvidence()) && grounded(c.content(), d.subject())
        && grounded(c.content(), d.property()))).toList();
    // Multiple possible properties/targets are ambiguous, so keep every assertion independent.
    return accepted.size() == 1 ? Optional.of(accepted.getFirst()) : Optional.empty();
  }

  private static boolean grounded(String source, String quote) {
    return quote != null && !quote.isBlank() && source.toLowerCase(Locale.ROOT).contains(quote.toLowerCase(Locale.ROOT));
  }
}
