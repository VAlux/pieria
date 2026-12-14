package dev.alvo.pieria.domain.error;

/**
 * A re-assess asked for one model role while a re-assess of the same space is already running with
 * another. Mapped to HTTP 409 with the code {@code reassess_running} by the API layer.
 */
public class ReassessRunningException extends RuntimeException {

  /**
   * @param runningRole the role the running re-assess judges with, or {@code null} when the slot chooses
   */
  public ReassessRunningException(String runningRole) {
    super("A re-assess of this space is already running "
      + (runningRole == null ? "with the slot choosing the model" : "with the " + runningRole + " model")
      + "; wait for it to finish or stop it first");
  }
}
