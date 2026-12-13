package dev.alvo.pieria.model.slots;

/**
 * What one slot runs: its primary and, when configured, its fallback ({@code null} otherwise).
 * {@link ModelSlots#install} swaps a whole snapshot at once, so a call never mixes two.
 */
public record SlotSnapshot(Slot slot, SlotMember primary, SlotMember fallback) {
}
