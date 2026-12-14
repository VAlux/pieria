package dev.alvo.pieria.domain.importance;

import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;

import java.time.Instant;

/**
 * The memories judged by a rule instead of a model: clusters and code- or trace-derived memories
 * are never worth a model call. Their row is written when they are stored, so they never wait in
 * the assessment queue, and "unassessed" always means "still waiting".
 */
public final class RuleAssessments {

  /** The classifier name stored on a row written by a rule. */
  public static final String CLASSIFIER = "rule";

  private static final String CODE_PREFIX = "code:";
  private static final String TRACE_PREFIX = "trace:";

  private RuleAssessments() {
  }

  /** Clusters and code- or trace-derived memories are never worth a model call. */
  public static boolean ruleOnly(Memory m) {
    String key = m.topicKey();
    return m.type() == MemoryType.CLUSTER
      || key != null && (key.startsWith(CODE_PREFIX) || key.startsWith(TRACE_PREFIX));
  }

  /** The row for a rule-only memory: low importance, no date. */
  public static Assessment ruleAssessment(Memory m, String profileId, Instant at) {
    return new Assessment(m.id(), profileId, Importance.LOW, Anchor.NONE, null, CLASSIFIER, null, null, null, null, at);
  }
}
