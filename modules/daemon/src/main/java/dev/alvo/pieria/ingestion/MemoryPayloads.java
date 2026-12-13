package dev.alvo.pieria.ingestion;

import dev.alvo.pieria.domain.memory.MemoryTimes;
import dev.alvo.pieria.model.slots.ServedBy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.Collection;

/**
 * Payload edits applied deterministically in Java on the way to the store.
 *
 * <p>These fields are never asked of the extraction model. A model asked "when did this happen"
 * would be doing date arithmetic, which is exactly what the pipeline computes in code instead — and
 * it would be guessing from text the normalizer has already rewritten.
 */
final class MemoryPayloads {

  /** Payload key naming the model members that produced a stored asset. */
  static final String GENERATED_BY = "generated_by";

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private MemoryPayloads() {
  }

  /**
   * Returns {@code payload} with {@link MemoryTimes#STATED_AT} set to {@code statedAt}.
   *
   * <p>Deliberately <em>not</em> {@code occurred_at}: that field means when an event actually
   * happened, which is frequently not when it was mentioned ("I ran the race last Saturday"). Writing
   * the speaking time there would corrupt the event-date arithmetic that already reads it.
   *
   * <p>A payload that is absent, blank, or not a JSON object is returned unchanged rather than
   * replaced — a malformed payload is a separate problem, and discarding it here would lose data.
   */
  static String withStatedAt(String payload, Instant statedAt) {
    if (statedAt == null) {
      return payload;
    }
    JsonNode parsed = parse(payload == null || payload.isBlank() ? "{}" : payload);
    if (parsed == null || !parsed.isObject()) {
      return payload;
    }
    ObjectNode object = (ObjectNode) parsed;
    object.put(MemoryTimes.STATED_AT, statedAt.toString());
    return object.toString();
  }

  /**
   * Returns {@code payload} with {@code generated_by} set to the members that answered, as a list of
   * {@code {slot, role, provider, model}} objects ({@link ServedBy#toPayload}). A list because one
   * memory's calls can span a switch to the fallback. An empty collection, or a payload that is not
   * a JSON object, is returned unchanged, as in {@link #withStatedAt}.
   */
  static String withGeneratedBy(String payload, Collection<ServedBy> servedBy) {
    if (servedBy == null || servedBy.isEmpty()) {
      return payload;
    }
    JsonNode parsed = parse(payload == null || payload.isBlank() ? "{}" : payload);
    if (parsed == null || !parsed.isObject()) {
      return payload;
    }
    ObjectNode object = (ObjectNode) parsed;
    ArrayNode list = object.putArray(GENERATED_BY);
    for (ServedBy member : servedBy) {
      list.add(MAPPER.valueToTree(member.toPayload()));
    }
    return object.toString();
  }

  private static JsonNode parse(String json) {
    try {
      return MAPPER.readTree(json);
    } catch (RuntimeException e) {
      return null;
    }
  }
}
