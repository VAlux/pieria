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

  /**
   * Whether the phrase occurs in the content (ignoring case) at least once on its own: not inside a
   * longer number or date. So "2026" is not quoted from "Pay by 2026-12-05", nor "12-05".
   */
  private static boolean quotedFrom(String phrase, String content) {
    if (content == null) {
      return false;
    }
    String text = content.toLowerCase(Locale.ROOT);
    String quoted = phrase.strip().toLowerCase(Locale.ROOT);
    for (int at = text.indexOf(quoted); at >= 0; at = text.indexOf(quoted, at + 1)) {
      if (standsAlone(text, at - 1, -1) && standsAlone(text, at + quoted.length(), 1)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether the character at {@code edge}, just outside a match, leaves the match on its own: it is
   * not a letter or a digit, and not a date or number joiner ({@code - / . :}) with a digit on its
   * far side ({@code step} points away from the match).
   */
  private static boolean standsAlone(String text, int edge, int step) {
    if (edge < 0 || edge >= text.length()) {
      return true;
    }
    char c = text.charAt(edge);
    if (Character.isLetterOrDigit(c)) {
      return false;
    }
    int far = edge + step;
    boolean joiner = c == '-' || c == '/' || c == '.' || c == ':';
    return !(joiner && far >= 0 && far < text.length() && Character.isDigit(text.charAt(far)));
  }

  private static Anchor unresolved(AnchorKind kind, String phrase) {
    return new Anchor(kind, AnchorStatus.UNRESOLVED, null, null, phrase);
  }
}
