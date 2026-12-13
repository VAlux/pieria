package dev.alvo.pieria.model.slots;

/**
 * A provider or slot change that the registry refused; the message says why and is safe to show.
 */
public class SlotValidationException extends RuntimeException {

  public SlotValidationException(String message) {
    super(message);
  }
}
