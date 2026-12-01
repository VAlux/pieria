package dev.alvo.pieria.api.response;

/**
 * Response to {@code POST /v1/profiles/{name}/sleep/async}: the task to poll at
 * {@code GET /v1/tasks/{taskId}}. {@code alreadyRunning} is true on a {@code 409}, where the id is
 * the sleep that was already running for the profile.
 */
public record SleepStartResponse(String taskId, boolean alreadyRunning) {
}
