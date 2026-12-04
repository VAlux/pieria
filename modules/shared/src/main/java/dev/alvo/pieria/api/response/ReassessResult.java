package dev.alvo.pieria.api.response;

/**
 * The result of a re-assess task: how many memories it queued, how many were still queued when it
 * ended, and whether it was cancelled.
 */
public record ReassessResult(int requeued, int remaining, boolean cancelled) {
}
