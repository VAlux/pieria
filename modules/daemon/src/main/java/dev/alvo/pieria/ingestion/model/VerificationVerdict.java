package dev.alvo.pieria.ingestion.model;

import java.util.Locale;

/**
 * Outcome of verifying an extracted candidate against the source transcript:
 * {@code PASS} (kept as-is), {@code CORRECT} (kept with corrected content), or {@code DROP}
 * (unsupported/ambiguous, discarded). {@code INCOMPLETE} means the model did not produce a
 * usable verdict and the chunk needs another attempt.
 */
public enum VerificationVerdict {
  PASS,
  CORRECT,
  DROP,
  INCOMPLETE;

  /**
   * Parse a model/wire value (case-insensitive); throws {@link IllegalArgumentException} if unknown.
   */
  public static VerificationVerdict fromWire(String value) {
    if (value == null) {
      throw new IllegalArgumentException("verification verdict must not be null");
    }
    VerificationVerdict verdict = VerificationVerdict.valueOf(value.trim().toUpperCase(Locale.ROOT));
    if (verdict == INCOMPLETE) {
      throw new IllegalArgumentException("incomplete is an internal verification outcome");
    }
    return verdict;
  }
}
