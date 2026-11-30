package dev.alvo.pieria.ingestion;

import dev.alvo.pieria.api.response.RevisionResponse;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.temporal.ConflictDecision;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ConflictJudgeTests {
  private static final String INCOMING = "Alice uses editor Vim";
  private final RevisionResponse candidate = new RevisionResponse("a", "r", "m", "Alice uses editor Emacs",
    Instant.EPOCH, null, Instant.EPOCH, Instant.EPOCH, null, null, "turn-1", false);

  private static ConflictDecision decision(String revision, String relationship, String subject) {
    return new ConflictDecision(revision, relationship, subject, "editor", "editor Vim", "editor Emacs");
  }

  private ConflictDecision accept(ConflictDecision... decisions) {
    return ConflictJudge.accept(INCOMING, List.of(candidate), List.of(decisions)).orElse(null);
  }

  @Test void groundedReplacementAcrossKeysIsAccepted() {
    var replacement = decision("r", "replacement", "Alice");
    assertEquals(replacement, accept(replacement));
  }

  @Test void groundedCorrectionIsAccepted() {
    var correction = decision("r", "correction", "Alice");
    assertEquals(correction, accept(correction));
  }

  @Test void compatibleMultivaluedUncertainAndDifferentSubjectsAreRetained() {
    assertNull(accept(decision("r", "compatible", "Alice")));
    assertNull(accept(decision("r", "uncertain", "Alice")));
    assertNull(accept(decision("r", "equivalent", "Alice")));
    assertNull(accept(decision("r", "replacement", "Bob")));
  }

  @Test void ungroundedEvidenceOrUnknownRevisionIsRejected() {
    assertNull(accept(new ConflictDecision("r", "replacement", "Alice", "editor", "editor Nano", "editor Emacs")));
    assertNull(accept(new ConflictDecision("r", "replacement", "Alice", "editor", "editor Vim", "editor Nano")));
    assertNull(accept(new ConflictDecision("r", "replacement", "Alice", " ", "editor Vim", "editor Emacs")));
    assertNull(accept(decision("unknown", "replacement", "Alice")));
  }

  @Test void groundingIgnoresCase() {
    var shouted = new ConflictDecision("r", "replacement", "ALICE", "EDITOR", "EDITOR VIM", "EDITOR EMACS");
    assertEquals(shouted, accept(shouted));
  }

  @Test void missingDecisionsYieldNone() {
    assertTrue(ConflictJudge.accept(INCOMING, List.of(candidate), null).isEmpty());
    assertTrue(ConflictJudge.accept(INCOMING, List.of(candidate), List.of()).isEmpty());
    assertTrue(ConflictJudge.accept(INCOMING, List.of(candidate), Arrays.asList((ConflictDecision) null)).isEmpty());
  }

  @Test void twoAcceptedDecisionsYieldNone() {
    assertNull(accept(decision("r", "replacement", "Alice"), decision("r", "correction", "Alice")));
  }

  @Test void onlyUncodedFactsAndInstructionsWithResolvedTimesAreEligible() {
    assertTrue(ConflictJudge.eligible(Memory.of(MemoryType.FACT, INCOMING, "s", "editor", "{}")));
    assertTrue(ConflictJudge.eligible(Memory.of(MemoryType.INSTRUCTION, "Use Vim", "s", null, "{}")));
    assertFalse(ConflictJudge.eligible(Memory.of(MemoryType.EVENT, INCOMING, "s", null, "{}")));
    assertFalse(ConflictJudge.eligible(Memory.of(MemoryType.TASK, INCOMING, "s", null, "{}")));
    assertFalse(ConflictJudge.eligible(Memory.of(MemoryType.FACT, INCOMING, "s", "code:Editor", "{}")));
    assertFalse(ConflictJudge.eligible(Memory.of(MemoryType.FACT, INCOMING, "s", null,
      "{\"temporal_unresolved\":true}")));
  }
}
