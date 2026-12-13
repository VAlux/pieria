package dev.alvo.pieria.model;

import dev.alvo.pieria.model.slots.SlotMember;

/**
 * A model call's result together with the slot member that produced it, so the gateway records usage
 * against the member that actually answered. Top level rather than nested in the gateway, whose nested
 * records are all structured-output shapes registered for native reflection.
 */
record SlotReply<T>(SlotMember member, T value) {
}
