package dev.alvo.pieria.domain.memory;

import java.util.List;
import java.util.Map;

/**
 * The document an ingest's messages were read from, so each stored memory can cite it. Message
 * {@code i} of the normalized ingest is part {@code i} of the document, so {@code parts} holds one
 * entry per message, in order.
 *
 * @param documentId the document's id
 * @param format     the document's format, e.g. {@code "pdf"}
 * @param title      the document's title
 * @param url        the link the document was fetched from; null for an uploaded file
 * @param parts      the parts in message order
 */
public record IngestCitations(String documentId, String format, String title, String url, List<PartRef> parts) {

  public IngestCitations {
    parts = List.copyOf(parts);
  }

  /**
   * Where one part sits in the document.
   *
   * @param locator the reader's locator, e.g. {@code {"page": 3}}
   * @param label   the reader's label, e.g. {@code "page 3"}
   */
  public record PartRef(Map<String, Object> locator, String label) {
  }
}
