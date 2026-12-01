package dev.alvo.pieria.model;

/**
 * Thrown when the underlying model provider (Ollama by default) cannot be reached or fails.
 * Mapped to HTTP 503 by the API layer; the message must not leak provider secrets or hosts.
 */
public class ModelUnavailableException extends RuntimeException {

  public ModelUnavailableException(String message, Throwable cause) {
    super(message, cause);
  }

  public ModelUnavailableException(String message) {
    super(message);
  }

  /**
   * The extraction model could not be used ({@link ModelGateway#isExtractionModelUsable()} said no),
   * named so the user can see what was looked for; the daemon log lists what the provider serves.
   *
   * @param model       the configured extraction model, or {@code null} when there is none to name
   * @param consequence what did not happen because of it, e.g. {@code "nothing was slept"}
   */
  public static ModelUnavailableException extractionModelUnusable(String model, String consequence) {
    String named = model == null || model.isBlank() ? "" : " '" + model.strip() + "'";
    return new ModelUnavailableException("The model provider is unreachable or does not serve the extraction model"
      + named + " (pieria.model.extraction-model), so " + consequence
      + ". The daemon log lists the models the provider serves.");
  }
}
