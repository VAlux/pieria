package dev.alvo.pieria.domain.importance;

import java.time.Instant;

/**
 * Assessment progress over a set of profiles.
 *
 * @param queued         memories waiting in the queue
 * @param failed         memories with no assessment and no queue row
 * @param assessable     non-forgotten memories in scope
 * @param lastAssessedAt when the latest assessment was made; null when there is none
 */
public record AssessmentCounts(long queued, long failed, long assessable, Instant lastAssessedAt) {
}
