package dev.alvo.pieria.api.response;

/** Number of failed task attempts restarted by a bulk retry request. */
public record TaskRetryResponse(int retried) {
}
