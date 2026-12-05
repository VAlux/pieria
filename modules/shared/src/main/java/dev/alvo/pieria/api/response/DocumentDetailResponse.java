package dev.alvo.pieria.api.response;

import java.util.List;
import java.util.Map;

/** A document with the parts its reader extracted. */
public record DocumentDetailResponse(DocumentResponse document, List<Part> parts) {

  /**
   * One extracted part.
   *
   * @param idx     the part's index within the document
   * @param locator where the part sits, e.g. {@code {"page": 3}}
   * @param label   the part's label as the reader gave it, e.g. {@code "page 3"}
   * @param text    the reader's text for the part
   */
  public record Part(int idx, Map<String, Object> locator, String label, String text) {
  }
}
