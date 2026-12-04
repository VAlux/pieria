package dev.alvo.pieria.api.response;

/**
 * Response to {@code POST /v1/profiles/{name}/assessment/reassess}: the task to poll at
 * {@code GET /v1/tasks/{taskId}}. When {@code alreadyRunning} the id is the re-assess that was already
 * running and {@code requeued} is 0.
 */
public record ReassessResponse(String taskId, boolean alreadyRunning, int requeued) {
}
