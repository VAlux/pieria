package dev.alvo.pieria.domain.importance;

import java.time.Instant;

/**
 * The person's corrections to one memory. A null {@code importance} or {@code anchorKind} means
 * "no override"; an anchor kind of {@link AnchorKind#NONE} means "this has no date".
 */
public record Attention(String memoryId, String profileId, Importance importance, AnchorKind anchorKind,
                        String anchorValue, AnchorPrecision anchorPrecision, boolean pinned, Instant dismissedAt,
                        Instant updatedAt) {
}
