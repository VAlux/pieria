package dev.alvo.pieria.domain.importance;

import dev.alvo.pieria.model.slots.SlotRole;

/**
 * A memory waiting to be assessed, and how many attempts have failed so far.
 *
 * @param use the member of the small slot that must judge it, or null to let the slot choose
 */
public record AssessmentQueueEntry(String memoryId, int attempts, SlotRole use) {
}
