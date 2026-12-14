package dev.alvo.pieria.model.slots;

/**
 * A provider or slot change that the registry refused; the message says why and is safe to show.
 * {@link #code()} names the kind of refusal: {@code api_key_required} when a key must be entered,
 * {@code reembed_required} when an embedding model or width change needs the re-embed acknowledged,
 * else {@code invalid_slot}.
 */
public class SlotValidationException extends RuntimeException {

  public static final String INVALID = "invalid_slot";
  public static final String API_KEY_REQUIRED = "api_key_required";
  public static final String REEMBED_REQUIRED = "reembed_required";

  private final String code;

  public SlotValidationException(String message) {
    this(INVALID, message);
  }

  public SlotValidationException(String code, String message) {
    super(message);
    this.code = code;
  }

  public static SlotValidationException apiKeyRequired(String message) {
    return new SlotValidationException(API_KEY_REQUIRED, message);
  }

  public static SlotValidationException reembedRequired(String message) {
    return new SlotValidationException(REEMBED_REQUIRED, message);
  }

  public String code() {
    return code;
  }
}
