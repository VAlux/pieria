package dev.alvo.pieria.importance;

import dev.alvo.pieria.domain.importance.Anchor;
import dev.alvo.pieria.domain.importance.AnchorKind;
import dev.alvo.pieria.domain.importance.AnchorPrecision;
import dev.alvo.pieria.domain.importance.AnchorStatus;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryTimes;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.tools.DatePhrases;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Locale;

/**
 * Turns what the model quoted from a memory into a date. The model only names the words; the
 * arithmetic is done here, against the day the memory was stated.
 */
final class AnchorResolver {

  private AnchorResolver() {
  }

  /**
   * @param statedOn   the day the memory was stated, which relative phrases are read against
   * @param assessedAt when the assessment is made, which decides whether an event is still ahead
   */
  static Anchor resolve(ModelJudgement j, Memory m, LocalDate statedOn, Instant assessedAt) {
    if (j.anchorKind() == AnchorKind.NONE) {
      return scheduledEvent(m, assessedAt);
    }
    String phrase = j.phrase();
    if (phrase == null || phrase.isBlank() || !quotedFrom(phrase, m.content())) {
      return unresolved(j.anchorKind(), phrase);
    }
    DatePhrases.Resolved resolved = DatePhrases.resolve(phrase, statedOn);
    if (resolved == null) {
      return unresolved(j.anchorKind(), phrase);
    }
    String value = resolved.precision() == DatePhrases.Precision.DATETIME
      ? resolved.dateTime().toString()
      : resolved.start().toString();
    return new Anchor(j.anchorKind(), AnchorStatus.RESOLVED, value, AnchorPrecision.of(resolved.precision()), phrase);
  }

  /** An event that has not happened yet is scheduled, even when the model saw no date in its words. */
  private static Anchor scheduledEvent(Memory m, Instant assessedAt) {
    if (m.type() == MemoryType.EVENT) {
      LocalDate occurred = MemoryTimes.dateField(m.payload(), MemoryTimes.OCCURRED_AT);
      if (occurred != null && occurred.isAfter(LocalDate.ofInstant(assessedAt, ZoneOffset.UTC))) {
        return new Anchor(AnchorKind.SCHEDULED, AnchorStatus.RESOLVED, occurred.toString(), AnchorPrecision.DAY, null);
      }
    }
    return Anchor.NONE;
  }

  private static boolean quotedFrom(String phrase, String content) {
    return content != null
      && content.toLowerCase(Locale.ROOT).contains(phrase.strip().toLowerCase(Locale.ROOT));
  }

  private static Anchor unresolved(AnchorKind kind, String phrase) {
    return new Anchor(kind, AnchorStatus.UNRESOLVED, null, null, phrase);
  }
}
