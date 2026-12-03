package dev.alvo.pieria.api.conversion;

import dev.alvo.pieria.domain.importance.AnchorKind;
import dev.alvo.pieria.domain.importance.AnchorPrecision;
import dev.alvo.pieria.domain.importance.Importance;
import dev.alvo.pieria.importance.AttentionChange;
import dev.alvo.pieria.importance.AttentionChange.AnchorOverride;
import dev.alvo.pieria.importance.AttentionChange.Field;
import tools.jackson.databind.JsonNode;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Iterator;
import java.util.Set;

/**
 * Reads the body of {@code PUT /v1/profiles/{name}/memories/{id}/attention}. A field left out stays as
 * it was; one sent as {@code null} is cleared. Anything unexpected is an {@link IllegalArgumentException},
 * which is a 400.
 */
public final class AttentionChangeParser {

  private static final Set<String> FIELDS = Set.of("importance", "anchor", "pinned", "dismissed");
  private static final Set<String> ANCHOR_FIELDS = Set.of("kind", "value");

  private AttentionChangeParser() {
  }

  public static AttentionChange parse(JsonNode body) {
    if (body == null || !body.isObject()) {
      throw new IllegalArgumentException("the body must be a JSON object");
    }
    rejectUnknown(body, FIELDS, "field");
    return new AttentionChange(importance(body), anchor(body), flag(body, "pinned"), flag(body, "dismissed"));
  }

  private static Field<Importance> importance(JsonNode body) {
    if (!body.has("importance")) {
      return Field.absent();
    }
    JsonNode node = body.get("importance");
    if (node.isNull()) {
      return Field.clear();
    }
    if (!node.isString()) {
      throw new IllegalArgumentException("importance must be high, normal, low or null");
    }
    return Field.set(Importance.fromWire(node.asString()));
  }

  private static Field<AnchorOverride> anchor(JsonNode body) {
    if (!body.has("anchor")) {
      return Field.absent();
    }
    JsonNode node = body.get("anchor");
    if (node.isNull()) {
      return Field.clear();
    }
    if (!node.isObject()) {
      throw new IllegalArgumentException("anchor must be an object or null");
    }
    rejectUnknown(node, ANCHOR_FIELDS, "anchor field");
    if (!node.path("kind").isString()) {
      throw new IllegalArgumentException("anchor kind must be deadline, scheduled or none");
    }
    AnchorKind kind = AnchorKind.fromWire(node.get("kind").asString());
    if (kind == AnchorKind.NONE) {
      if (node.has("value")) {
        throw new IllegalArgumentException("an anchor of kind none has no value");
      }
      return Field.set(AnchorOverride.none());
    }
    if (!node.path("value").isString()) {
      throw new IllegalArgumentException("anchor kind " + kind.wire() + " needs a value: a date or a date-time with an offset");
    }
    String value = node.get("value").asString().strip();
    return Field.set(new AnchorOverride(kind, value, precisionOf(value)));
  }

  /** A date is a day; a date-time with an offset is a moment; nothing else is a date the person gave. */
  private static AnchorPrecision precisionOf(String value) {
    try {
      if (value.indexOf('T') >= 0) {
        OffsetDateTime.parse(value);
        return AnchorPrecision.DATETIME;
      }
      LocalDate.parse(value);
      return AnchorPrecision.DAY;
    } catch (DateTimeException e) {
      throw new IllegalArgumentException(
        "anchor value must be a date such as 2026-12-10 or a date-time with an offset such as 2026-12-10T09:30:00+02:00",
        e);
    }
  }

  private static Boolean flag(JsonNode body, String name) {
    if (!body.has(name)) {
      return null;
    }
    JsonNode node = body.get(name);
    if (!node.isBoolean()) {
      throw new IllegalArgumentException(name + " must be true or false");
    }
    return node.asBoolean();
  }

  private static void rejectUnknown(JsonNode node, Set<String> allowed, String what) {
    Iterator<String> names = node.propertyNames().iterator();
    while (names.hasNext()) {
      String name = names.next();
      if (!allowed.contains(name)) {
        throw new IllegalArgumentException("Unknown " + what + ": " + name);
      }
    }
  }
}
