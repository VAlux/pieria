package dev.alvo.pieria.domain.memory;

import dev.alvo.pieria.api.response.DerivedSource;
import dev.alvo.pieria.api.response.MemoryOrigin;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Reads and writes the {@code origin} object in a memory's payload. The payload is the single source
 * of truth for where a memory came from; the {@code memories.origin_source_id} column is generated
 * from the {@code source_id} field written here. A derived memory (a cluster synthesis) has no origin
 * of its own; it carries {@code derivedFrom}, the outside sources among its inputs, so its label can
 * be rendered without a lookup. The {@code memory_sources} table, not this field, decides filtering
 * and hiding.
 */
public final class MemoryOrigins {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private static final String ORIGIN = "origin";
  private static final String SOURCE_ID = "source_id";
  private static final String HARVESTER = "harvester";
  private static final String EXTERNAL_ID = "external_id";
  private static final String URL = "url";
  private static final String FRAGMENT = "fragment";
  private static final String TRUST = "trust";
  private static final String DERIVED_FROM = "derivedFrom";
  private static final String DERIVED_SOURCE_ID = "sourceId";

  private MemoryOrigins() {
  }

  /**
   * The origin recorded in {@code payload}, or empty when it has none or is not a JSON object.
   */
  public static Optional<MemoryOrigin> parse(String payload) {
    JsonNode origin = readObject(payload).path(ORIGIN);
    if (!origin.isObject() || !origin.path(SOURCE_ID).isString()) {
      return Optional.empty();
    }
    return Optional.of(new MemoryOrigin(
      origin.path(SOURCE_ID).asString(),
      text(origin, HARVESTER),
      text(origin, EXTERNAL_ID),
      text(origin, URL),
      text(origin, TRUST)));
  }

  /**
   * Returns {@code payload} with its origin set to {@code origin}, overwriting any origin already
   * there: the extractor's payload is model output and must not be able to claim its own provenance.
   * A payload that is not a JSON object is replaced, because a harvested memory without an origin
   * would lose its untrusted label.
   */
  public static String withOrigin(String payload, IngestOrigin origin) {
    ObjectNode object = readObject(payload);
    ObjectNode stamped = object.putObject(ORIGIN);
    stamped.put(SOURCE_ID, origin.sourceId());
    stamped.put(HARVESTER, origin.harvester());
    stamped.put(EXTERNAL_ID, origin.externalId());
    if (origin.url() != null) {
      stamped.put(URL, origin.url());
    }
    stamped.put(TRUST, MemoryOrigin.UNTRUSTED);
    return object.toString();
  }

  /**
   * Returns {@code payload} with {@code derivedFrom} set to exactly {@code sources}, or removed when
   * there are none. A payload that is not a JSON object is replaced.
   */
  public static String withDerivedFrom(String payload, List<DerivedSource> sources) {
    ObjectNode object = readObject(payload);
    object.remove(DERIVED_FROM);
    if (!sources.isEmpty()) {
      ArrayNode derived = object.putArray(DERIVED_FROM);
      for (DerivedSource source : sources) {
        derived.addObject()
          .put(DERIVED_SOURCE_ID, source.sourceId())
          .put(HARVESTER, source.harvester())
          .put(TRUST, source.trust());
      }
    }
    return object.toString();
  }

  /**
   * {@code payload} without any {@code derivedFrom}, returned as it was when it has none. Only a
   * cluster publish may write that field: it is what labels a memory as derived from outside
   * sources, so a model- or caller-supplied one would put a false label on an own memory.
   */
  public static String withoutDerivedFrom(String payload) {
    if (payload == null || !payload.contains(DERIVED_FROM)) {
      return payload;
    }
    ObjectNode object = readObject(payload);
    if (!object.has(DERIVED_FROM)) {
      return payload;
    }
    object.remove(DERIVED_FROM);
    return object.toString();
  }

  /** The outside sources recorded in {@code payload}'s {@code derivedFrom}; empty when it has none. */
  public static List<DerivedSource> derivedFrom(String payload) {
    JsonNode derived = readObject(payload).path(DERIVED_FROM);
    if (!derived.isArray()) {
      return List.of();
    }
    List<DerivedSource> sources = new ArrayList<>();
    for (JsonNode item : derived) {
      if (item.isObject() && item.path(DERIVED_SOURCE_ID).isString()) {
        sources.add(new DerivedSource(item.path(DERIVED_SOURCE_ID).asString(), text(item, HARVESTER), text(item, TRUST)));
      }
    }
    return List.copyOf(sources);
  }

  /**
   * The untrusted label for a memory: its origin's, else {@code "derived from: "} and the label of
   * every source it was derived from, else empty for the person's own memory.
   */
  public static Optional<String> label(String payload) {
    return parse(payload).map(MemoryOrigin::renderLabel).or(() -> {
      List<DerivedSource> sources = derivedFrom(payload);
      return sources.isEmpty()
        ? Optional.empty()
        : Optional.of(sources.stream().map(DerivedSource::renderLabel)
            .collect(Collectors.joining(", ", "derived from: ", "")));
    });
  }

  /** Records which part of the item the memory came from: a name that stays the same between versions of it. */
  public static String withFragment(String payload, String fragment) {
    ObjectNode object = readObject(payload);
    if (!(object.path(ORIGIN) instanceof ObjectNode origin)) {
      return payload;
    }
    origin.put(FRAGMENT, fragment);
    return object.toString();
  }

  public static Optional<String> fragment(String payload) {
    return Optional.ofNullable(text(readObject(payload).path(ORIGIN), FRAGMENT));
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node.path(field);
    return value.isString() ? value.asString() : null;
  }

  private static ObjectNode readObject(String payload) {
    if (payload != null && !payload.isBlank()) {
      try {
        if (MAPPER.readTree(payload) instanceof ObjectNode object) {
          return object;
        }
      } catch (RuntimeException e) {
        // Opaque or malformed payloads are legal; they simply carry no fields.
      }
    }
    return MAPPER.createObjectNode();
  }
}
