package dev.alvo.pieria.ingestion;

import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.Message;
import dev.alvo.pieria.ingestion.model.Chunk;
import dev.alvo.pieria.tools.DatePhrases;
import dev.alvo.pieria.tools.Hash;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.*;
import java.util.Locale;

/** Ground effective phrases in a referenced source turn before resolving dates in Java. */
final class EffectiveDates {
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private EffectiveDates() {}

  static Memory apply(Memory memory, Chunk chunk) {
    if (chunk == null) return memory;
    try {
      var parsed = MAPPER.readTree(memory.payload());
      if (!(parsed instanceof ObjectNode payload)) return memory;
      int absolute = payload.path("source_message_index").asInt(-1);
      int local = absolute - chunk.firstMessageIndex();
      Message turn = local >= 0 && local < chunk.messages().size() ? chunk.messages().get(local) : null;
      Instant stated = turn == null ? null : turn.createdAt();
      String source = turn == null ? chunk.transcript() : turn.content();
      String occurrence = turn == null ? "chunk:" + Hash.hash128(memory.sessionId(), chunk.transcript())
        : "turn:" + Hash.hash128(memory.sessionId(), Integer.toString(absolute), turn.role(), turn.content());
      if (stated != null) payload.put("stated_at", stated.toString());
      payload.put("temporal_source", turn == null ? "chunk-fallback" : "source-turn");
      String phrase = payload.path("effective_phrase").asText("").trim();
      Instant from = null, to = null;
      if (!phrase.isEmpty()) {
        boolean period = payload.path("effective_kind").asText("").equals("period");
        Bounds bounds = source.toLowerCase(Locale.ROOT).contains(phrase.toLowerCase(Locale.ROOT))
          ? resolve(phrase, stated, period) : null;
        if (bounds == null) payload.put("temporal_unresolved", true);
        else { from = bounds.from(); to = bounds.to(); }
      } else payload.put("temporal_default", stated == null ? "store-time" : "stated-at");
      return new Memory(memory.id(), memory.sessionId(), memory.type(), memory.content(), memory.topicKey(),
        memory.supersedes(), memory.superseded(), payload.toString(), memory.embedText(), memory.createdAt())
        .withValidity(from, to, occurrence);
    } catch (RuntimeException e) { return memory; }
  }

  record Bounds(Instant from, Instant to) {}
  static Bounds resolve(String phrase, Instant anchor, boolean period) {
    DatePhrases.Resolved resolved = DatePhrases.resolveStrict(phrase, anchor == null ? null : anchor.atOffset(ZoneOffset.UTC).toLocalDate());
    if (resolved == null) return null;
    return switch (resolved.precision()) {
      case DATETIME -> new Bounds(resolved.dateTime().toInstant(), null);
      case DAY -> new Bounds(startOfDay(resolved.start()), null);
      // A month-only change date is uncertain. Only explicit applicability for a whole period yields bounds.
      case WEEK, WEEKEND, MONTH -> period ? new Bounds(startOfDay(resolved.start()), startOfDay(resolved.end().plusDays(1))) : null;
      case YEAR -> null;
    };
  }

  private static Instant startOfDay(LocalDate date) {
    return date.atStartOfDay(ZoneOffset.UTC).toInstant();
  }
}
