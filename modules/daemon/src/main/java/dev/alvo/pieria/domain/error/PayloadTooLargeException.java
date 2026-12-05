package dev.alvo.pieria.domain.error;

/**
 * An upload is larger than the daemon accepts. Mapped to HTTP 413 by the API layer.
 */
public class PayloadTooLargeException extends RuntimeException {

  public PayloadTooLargeException(String message) {
    super(message);
  }
}
