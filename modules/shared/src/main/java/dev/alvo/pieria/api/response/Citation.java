package dev.alvo.pieria.api.response;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Map;

/**
 * Where in a document a memory came from. A citation without a {@code part} is document-level: the
 * memory came from the document, but which part could not be told.
 *
 * @param documentId the document's id
 * @param format     the document's format, e.g. {@code "pdf"}
 * @param title      the document's title, usually its file name
 * @param part       the index of the part the memory came from; null for a document-level citation
 * @param label      the part's label as the reader gave it, e.g. {@code "page 3"}; null without a part
 * @param locator    the part's locator, e.g. {@code {"page": 3}}; null without a part
 * @param url        the link the document was fetched from; null for an uploaded file
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Citation(String documentId, String format, String title, Integer part, String label,
                       Map<String, Object> locator, String url) {
}
