package dev.alvo.pieria.model.slots;

import dev.alvo.pieria.model.ModelFailures;

/**
 * Both members of a slot failed one call: the primary with a transient failure, then the fallback.
 * The message names both and their sanitized reasons ({@link ModelFailures#describe}), never a URL
 * or a key; the fallback's failure is the cause, so {@link ModelFailures#isTransient} still sees it.
 */
public class SlotExhaustedException extends RuntimeException {

  public SlotExhaustedException(Slot slot, ServedBy primary, Throwable primaryFailure, ServedBy fallback,
                                Throwable fallbackFailure) {
    super(slot.wire() + " slot: primary " + name(primary) + " failed (" + ModelFailures.describe(primaryFailure)
      + "); fallback " + name(fallback) + " failed (" + ModelFailures.describe(fallbackFailure) + ")",
      fallbackFailure);
  }

  private static String name(ServedBy member) {
    return member.providerName() + "/" + member.model();
  }
}
