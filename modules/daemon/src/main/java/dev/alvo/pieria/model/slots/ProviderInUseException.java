package dev.alvo.pieria.model.slots;

import java.util.List;

/**
 * A provider cannot be deleted while a slot assignment, running or pending, still uses it.
 */
public class ProviderInUseException extends RuntimeException {

  private final List<String> slots;

  /**
   * @param slots the assignments that use the provider, such as {@code "small primary"}
   */
  public ProviderInUseException(List<String> slots) {
    super("the provider is still used by " + String.join(", ", slots));
    this.slots = List.copyOf(slots);
  }

  public List<String> slots() {
    return slots;
  }
}
