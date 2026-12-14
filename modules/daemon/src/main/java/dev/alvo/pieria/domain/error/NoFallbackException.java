package dev.alvo.pieria.domain.error;

/**
 * A request asked for a slot's fallback member and the slot has none. Mapped to HTTP 409 with the
 * code {@code no_fallback} by the API layer.
 */
public class NoFallbackException extends RuntimeException {

  public NoFallbackException(String slot) {
    super("The " + slot + " slot has no fallback");
  }
}
