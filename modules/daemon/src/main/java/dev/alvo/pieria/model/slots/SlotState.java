package dev.alvo.pieria.model.slots;

import java.time.Instant;

/**
 * Which member of a slot is serving, since when, and until when a switch to the fallback holds.
 * {@code fallback}, {@code cooldownUntil} and {@code lastSwitchReason} may be {@code null}.
 */
public record SlotState(Slot slot, ServedBy primary, ServedBy fallback, SlotRole serving, Instant since,
                        Instant cooldownUntil, String lastSwitchReason) {
}
