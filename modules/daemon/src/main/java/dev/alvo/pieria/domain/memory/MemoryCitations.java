package dev.alvo.pieria.domain.memory;

import dev.alvo.pieria.api.response.Citation;
import dev.alvo.pieria.ingestion.model.Chunk;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Optional;

/**
 * Reads and writes the {@code citation} object in a memory's payload: the document the memory came
 * from and, when it can be told, the part. Java writes it at store time from the extractor's
 * {@code source_message_index}; the model never does, so a {@code citation} in the extractor's payload
 * is always removed.
 */
public final class MemoryCitations {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final TypeReference<Map<String, Object>> LOCATOR = new TypeReference<>() {
  };

  private static final String CITATION = "citation";
  private static final String SOURCE_MESSAGE_INDEX = "source_message_index";
  private static final String DOCUMENT_ID = "document_id";
  private static final String FORMAT = "format";
  private static final String TITLE = "title";
  private static final String PART = "part";
  private static final String LABEL = "label";
  private static final String LOCATOR_FIELD = "locator";
  private static final String URL = "url";

  private MemoryCitations() {
  }

  /**
   * Returns {@code payload} with any {@code citation} removed and, when {@code citations} is non-null,
   * the document's citation written in its place.
   *
   * <p>The citation names a part only when {@code source_message_index} is an integer {@code i} (a
   * number, or a string of digits, as the extractor sometimes writes it) inside {@code chunk}'s
   * messages and below the number of parts. Otherwise it is document-level: less precise, but never
   * wrong.
   *
   * <p>With no document and no citation to remove, {@code payload} is returned as it was, so an
   * ordinary ingest stores exactly what it stored before citations existed. With a document, a payload
   * that is not a JSON object is replaced, so the memory still cites its document.
   */
  public static String withCitation(String payload, IngestCitations citations, Chunk chunk) {
    ObjectNode object = readObject(payload);
    if (citations == null) {
      if (object == null || !object.has(CITATION)) {
        return payload;
      }
      object.remove(CITATION);
      return object.toString();
    }
    if (object == null) {
      object = MAPPER.createObjectNode();
    }
    object.remove(CITATION);
    ObjectNode citation = object.putObject(CITATION);
    citation.put(DOCUMENT_ID, citations.documentId());
    citation.put(FORMAT, citations.format());
    citation.put(TITLE, citations.title());
    int part = messageIndex(object.path(SOURCE_MESSAGE_INDEX), citations.parts().size(), chunk);
    if (part >= 0) {
      IngestCitations.PartRef ref = citations.parts().get(part);
      citation.put(PART, part);
      citation.put(LABEL, ref.label());
      citation.set(LOCATOR_FIELD, MAPPER.valueToTree(ref.locator()));
    }
    citation.put(URL, citations.url());
    return object.toString();
  }

  /**
   * The citation recorded in {@code payload}, or empty when it has none, it has no document id, or the
   * payload is not a JSON object. A field of the wrong type is left out rather than failing the read.
   */
  public static Optional<Citation> parse(String payload) {
    ObjectNode object = readObject(payload);
    JsonNode citation = object == null ? null : object.get(CITATION);
    if (citation == null || !citation.isObject() || !citation.path(DOCUMENT_ID).isString()) {
      return Optional.empty();
    }
    JsonNode part = citation.path(PART);
    JsonNode locator = citation.path(LOCATOR_FIELD);
    return Optional.of(new Citation(
      citation.path(DOCUMENT_ID).asString(),
      text(citation, FORMAT),
      text(citation, TITLE),
      part.isIntegralNumber() && part.canConvertToInt() ? part.intValue() : null,
      text(citation, LABEL),
      locator.isObject() ? MAPPER.convertValue(locator, LOCATOR) : null,
      text(citation, URL)));
  }

  /** The message of {@code chunk} the extractor says the memory came from, or -1. The ingest has {@code count} messages. */
  public static int sourceMessage(String payload, Chunk chunk, int count) {
    ObjectNode object = readObject(payload);
    return object == null ? -1 : messageIndex(object.path(SOURCE_MESSAGE_INDEX), count, chunk);
  }

  /** The part {@code index} names, or -1 when it names none in {@code chunk}. */
  private static int messageIndex(JsonNode index, int parts, Chunk chunk) {
    if (chunk == null) {
      return -1;
    }
    int i = messageIndex(index);
    boolean inChunk = i >= chunk.firstMessageIndex() && i <= chunk.lastMessageIndex();
    return inChunk && i >= 0 && i < parts ? i : -1;
  }

  private static int messageIndex(JsonNode index) {
    if (index.isIntegralNumber() && index.canConvertToInt()) {
      return index.intValue();
    }
    if (index.isString()) {
      try {
        return Integer.parseInt(index.asString().strip());
      } catch (NumberFormatException e) {
        return -1;
      }
    }
    return -1;
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node.path(field);
    return value.isString() ? value.asString() : null;
  }

  /** {@code payload} as a JSON object, or null when it is absent, blank, malformed or not an object. */
  private static ObjectNode readObject(String payload) {
    if (payload == null || payload.isBlank()) {
      return null;
    }
    try {
      return MAPPER.readTree(payload) instanceof ObjectNode object ? object : null;
    } catch (RuntimeException e) {
      // Opaque or malformed payloads are legal; they simply carry no fields.
      return null;
    }
  }
}
