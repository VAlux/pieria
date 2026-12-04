package dev.alvo.pieria.api.response;

/**
 * Importance assessment progress over a space and its sub-spaces, from
 * {@code GET /v1/profiles/{name}/assessment/status}.
 *
 * @param queued         memories waiting to be assessed
 * @param failed         memories with no assessment and nothing queued
 * @param assessable     memories that can be assessed
 * @param lastAssessedAt when the latest assessment was made (ISO-8601); null when there is none
 * @param runningTaskId  the running re-assess task's id; null when none runs
 */
public record AssessmentStatusResponse(long queued, long failed, long assessable, String lastAssessedAt,
                                       String runningTaskId) {
}
