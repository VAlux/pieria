package dev.alvo.pieria.documents;

import java.util.Map;

/** One extracted part of a document; {@code idx} is the message index within the document's session. */
public record DocumentPart(String documentId, int idx, Map<String, Object> locator, String label, String text) {
}
