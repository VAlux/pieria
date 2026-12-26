package dev.alvo.pieria.api.response;

import java.util.List;

/** One page of a space's conflicts, newest first; {@code nextCursor} is null on the last page. */
public record ConflictListResponse(List<ConflictResponse> conflicts, String nextCursor) {
}
