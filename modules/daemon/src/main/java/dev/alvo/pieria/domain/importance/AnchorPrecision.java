package dev.alvo.pieria.domain.importance;

import dev.alvo.pieria.tools.DatePhrases;

import java.util.Locale;

/** How exactly a date is known: the span a phrase such as "next week" or "in June" stands for. */
public enum AnchorPrecision {
  DATETIME, DAY, WEEK, WEEKEND, MONTH, YEAR;

  /** The lowercase value used in storage and on the wire. */
  public String wire() {
    return name().toLowerCase(Locale.ROOT);
  }

  /** Parses a wire value, ignoring case; {@link IllegalArgumentException} when it is unknown. */
  public static AnchorPrecision fromWire(String wire) {
    if (wire == null) {
      throw new IllegalArgumentException("Unknown AnchorPrecision: null");
    }
    try {
      return valueOf(wire.toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("Unknown AnchorPrecision: " + wire, e);
    }
  }

  /** The matching precision of a resolved date phrase. */
  public static AnchorPrecision of(DatePhrases.Precision precision) {
    return valueOf(precision.name());
  }
}
