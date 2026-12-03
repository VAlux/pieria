package dev.alvo.pieria.domain.importance;

/** A memory waiting to be assessed, and how many attempts have failed so far. */
public record AssessmentQueueEntry(String memoryId, int attempts) {
}
