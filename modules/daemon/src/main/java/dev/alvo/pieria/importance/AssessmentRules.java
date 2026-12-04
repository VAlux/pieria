package dev.alvo.pieria.importance;

import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryTimes;

import java.time.LocalDate;
import java.time.ZoneOffset;

/**
 * The day a memory was stated, which the assessment reads relative dates against. Which memories
 * are judged by a rule is in {@link dev.alvo.pieria.domain.importance.RuleAssessments}.
 */
final class AssessmentRules {

  private AssessmentRules() {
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
}
