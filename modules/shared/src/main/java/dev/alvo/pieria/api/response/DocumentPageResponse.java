package dev.alvo.pieria.api.response;

import java.util.List;

/** One page of a space's documents, newest first; {@code total} counts all of them. */
public record DocumentPageResponse(List<DocumentResponse> items, long total) {
}
