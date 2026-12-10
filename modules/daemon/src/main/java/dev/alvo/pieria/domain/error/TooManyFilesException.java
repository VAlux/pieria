package dev.alvo.pieria.domain.error;

/**
 * A drop holds more files than one request may. Mapped to HTTP 413 {@code too_many_files} by the API layer.
 */
public class TooManyFilesException extends RuntimeException {
  /** Files in one drop. The servlet part limit is sized from it: each file may carry a date part, plus {@code own}. */
  public static final int MAX_FILES = 100;

  public TooManyFilesException() {
    super("Too many files in one drop: at most " + MAX_FILES + " at a time");
  }
}
