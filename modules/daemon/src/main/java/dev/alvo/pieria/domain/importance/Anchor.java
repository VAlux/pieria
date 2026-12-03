package dev.alvo.pieria.domain.importance;

/**
 * The date a memory is about.
 *
 * @param value     an ISO date ({@code 2026-12-05}) or an ISO offset date-time; for a period, its first day
 * @param precision how exactly {@code value} is known; null when there is no date
 * @param phrase    the words the date came from, such as "next Friday"; null when there is none
 */
public record Anchor(AnchorKind kind, AnchorStatus status, String value, AnchorPrecision precision, String phrase) {

  /** A memory with no date. */
  public static final Anchor NONE = new Anchor(AnchorKind.NONE, AnchorStatus.NONE, null, null, null);
}
