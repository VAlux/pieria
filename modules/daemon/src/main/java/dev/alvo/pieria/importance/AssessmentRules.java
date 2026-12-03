package dev.alvo.pieria.importance;

import dev.alvo.pieria.domain.importance.Anchor;
import dev.alvo.pieria.domain.importance.Assessment;
import dev.alvo.pieria.domain.importance.Importance;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryTimes;
import dev.alvo.pieria.domain.memory.MemoryType;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

/**
 * What the assessment decides without a model: which memories are never judged, and the day a
 * memory was stated.
 */
final class AssessmentRules {

  /** The classifier name stored on a row written by a rule. */
  static final String RULE = "rule";

  private static final String CODE_PREFIX = "code:";
  private static final String TRACE_PREFIX = "trace:";

  private AssessmentRules() {
  }

  /** Clusters and code- or trace-derived memories are never worth a model call. */
  static boolean ruleOnly(Memory m) {
    String key = m.topicKey();
    return m.type() == MemoryType.CLUSTER
      || key != null && (key.startsWith(CODE_PREFIX) || key.startsWith(TRACE_PREFIX));
  }

  /** The UTC date the memory was stated, else when it occurred, else when it was stored; null if none. */
  static LocalDate statedOn(Memory m) {
    LocalDate stated = MemoryTimes.dateField(m.payload(), MemoryTimes.STATED_AT);
    if (stated != null) {
      return stated;
    }
    LocalDate occurred = MemoryTimes.dateField(m.payload(), MemoryTimes.OCCURRED_AT);
    if (occurred != null) {
      return occurred;
    }
    return m.createdAt() == null ? null : LocalDate.ofInstant(m.createdAt(), ZoneOffset.UTC);
  }

  /** The row for an excluded kind: low importance, no date, so that "unassessed" always means "waiting". */
  static Assessment ruleAssessment(Memory m, String profileId, Instant at) {
    return new Assessment(m.id(), profileId, Importance.LOW, Anchor.NONE, null, RULE, null, null, at);
  }
}
