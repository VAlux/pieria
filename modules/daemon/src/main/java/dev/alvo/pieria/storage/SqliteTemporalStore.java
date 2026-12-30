package dev.alvo.pieria.storage;

import dev.alvo.pieria.api.response.MemoryOrigin;
import dev.alvo.pieria.api.response.RevisionResponse;
import dev.alvo.pieria.api.response.TemporalValidity;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.memory.MemoryTimes;
import dev.alvo.pieria.domain.temporal.ConflictDecision;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.domain.temporal.ValidityResolver;
import dev.alvo.pieria.tools.Hash;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static dev.alvo.pieria.domain.temporal.TemporalSnapshot.timestamp;

/** SQL temporal persistence, invoked inside the owning MemoryStore write transaction. */
final class SqliteTemporalStore {
  private final JdbcClient jdbc;
  SqliteTemporalStore(JdbcClient jdbc) { this.jdbc = jdbc; }

  TemporalSnapshot snapshot(String asOf, String knownAsOf) {
    Instant now = Instant.now();
    long sequence = jdbc.sql("SELECT COALESCE(MAX(sequence), 0) FROM temporal_transactions")
      .query(Long.class).single();
    return TemporalSnapshot.resolve(asOf, knownAsOf, now, sequence);
  }

  record Transaction(long sequence, Instant at) {}
  Transaction transaction() {
    String previous = jdbc.sql("SELECT recorded_at FROM temporal_transactions ORDER BY sequence DESC LIMIT 1")
      .query(String.class).optional().orElse(null);
    Instant at = Instant.now();
    if (previous != null && !at.isAfter(Instant.parse(previous))) at = Instant.parse(previous).plusNanos(1);
    jdbc.sql("INSERT INTO temporal_transactions(recorded_at) VALUES (?)").param(timestamp(at)).update();
    long sequence = jdbc.sql("SELECT MAX(sequence) FROM temporal_transactions").query(Long.class).single();
    return new Transaction(sequence, at);
  }

  boolean append(String profile, Memory memory, Memory source, Instant explicitFrom, Instant explicitTo,
                 String occurrence, String predecessor) {
    Instant stated = MemoryTimes.knowledgeTime(new Memory(null, null, source.type(), source.content(),
      null, null, false, source.payload(), null, null));
    String identity = Hash.hash128(profile, memory.id(), source.topicKey() == null ? "" : source.topicKey(),
      occurrence == null ? "" : occurrence, occurrence != null || stated == null ? "" : timestamp(stated),
      explicitFrom == null ? "" : timestamp(explicitFrom), explicitTo == null ? "" : timestamp(explicitTo));
    if (jdbc.sql("SELECT COUNT(*) FROM memory_assertions WHERE id = ?").param(identity).query(Integer.class).single() > 0)
      return false;
    if (jdbc.sql("SELECT forgotten FROM memories WHERE id = ?").param(memory.id()).query(Integer.class).single() != 0)
      return false;
    Instant from = explicitFrom != null ? explicitFrom : stated != null ? stated : memory.createdAt();
    new ValidityResolver.Assertion(identity, from, explicitTo, stated, identity, 0);
    boolean keyedState = source.topicKey() != null
      && (source.type().wire().equals("fact") || source.type().wire().equals("instruction")
        || source.topicKey().startsWith("trace:outcome:"));
    String originId = MemoryOrigins.parse(source.payload()).map(MemoryOrigin::sourceId).orElse(null);
    String group = "assertion:" + identity;
    if (keyedState) {
      group = originId == null ? source.type().wire() + ":" + source.topicKey()
        : "origin:" + Hash.hash128(originId, ":", source.type().wire(), ":", source.topicKey());
      group = jdbc.sql("SELECT a.fact_group FROM memory_assertions a JOIN assertion_revisions r ON r.assertion_id = a.id "
        + "JOIN memories m ON m.id = r.memory_id WHERE a.profile_id = ? AND m.type = ? AND m.topic_key = ? "
        + "AND m.origin_source_id IS ? "
        + "ORDER BY r.from_sequence DESC, a.id LIMIT 1")
        .params(profile, source.type().wire(), source.topicKey(), originId).query(String.class).optional().orElse(group);
    }
    if (predecessor != null) {
      group = jdbc.sql("SELECT a.fact_group FROM memory_assertions a JOIN assertion_revisions r ON r.assertion_id = a.id "
        + "JOIN memories m ON m.id = r.memory_id WHERE a.profile_id = ? AND m.id = ? AND m.origin_source_id IS ? LIMIT 1")
        .params(profile, predecessor, originId).query(String.class).optional().orElse(group);
    }
    RevisionResponse target = null;
    if (source.conflict() != null) {
      String targetMemory = jdbc.sql("SELECT r.memory_id FROM assertion_revisions r JOIN memory_assertions a ON a.id = r.assertion_id "
          + "JOIN memories m ON m.id = r.memory_id WHERE r.id = ? AND r.to_sequence IS NULL AND r.invalidated = 0 "
          + "AND a.profile_id = ? AND m.forgotten = 0 AND m.origin_source_id IS ?")
        .params(source.conflict().revisionId(), profile, originId).query(String.class).optional().orElse(null);
      if (targetMemory != null) {
        RevisionResponse match = history(profile, targetMemory).stream()
          .filter(r -> r.revisionId().equals(source.conflict().revisionId())).findFirst().orElseThrow();
        if (!hasOtherOrigin(profile, match.factGroup(), originId)) {
          target = match;
          group = target.factGroup();
          if ("correction".equals(source.conflict().relationship()) && explicitFrom == null) from = target.validFrom();
        }
      }
    }
    // It joins the correction's subject here, and completing the item moves it beside the correction for a person to compare.
    if (target != null && originId != null && "correction".equals(source.conflict().relationship()) && isCorrection(target.assertionId())) {
      target = null;
      if (explicitFrom == null) from = stated != null ? stated : memory.createdAt();
    }
    Transaction tx = transaction();
    jdbc.sql("INSERT INTO memory_assertions(id, profile_id, source_occurrence, fact_group) VALUES (?, ?, ?, ?)")
      .params(identity, profile, occurrence == null ? identity : occurrence, group).update();
    if (target != null && "correction".equals(source.conflict().relationship())) {
      jdbc.sql("UPDATE assertion_revisions SET recorded_to = ?, to_sequence = ? WHERE id = ? AND to_sequence IS NULL")
        .params(timestamp(tx.at()), tx.sequence(), target.revisionId()).update();
      insertRevision(identity + ":corrected", target.assertionId(), target.memoryId(), target.validFrom(), target.validTo(),
        target.statedAt(), tx, target.revisionId(), true);
    }
    insertRevision(identity + ":0", identity, memory.id(), from, explicitTo, stated, tx,
      target == null ? null : target.revisionId(), false);
    jdbc.sql("UPDATE assertion_revisions SET source_payload = ?, conflict_evidence = ? WHERE id = ?")
      .params(source.payload(), target == null ? null : new ObjectMapper().writeValueAsString(source.conflict()), identity + ":0").update();
    resolve(profile, group, tx);
    return true;
  }

  private boolean hasOtherOrigin(String profile, String group, String originId) {
    return jdbc.sql("""
      SELECT EXISTS (SELECT 1 FROM memory_assertions a
        JOIN assertion_revisions r ON r.assertion_id = a.id AND r.to_sequence IS NULL
        JOIN memories m ON m.id = r.memory_id
        WHERE a.profile_id = ? AND a.fact_group = ? AND m.origin_source_id IS NOT ?)
      """).params(profile, group, originId).query(Boolean.class).single();
  }

  /**
   * Applies an accepted conflict between two memories that are both already stored. Every fact group
   * holding {@code memory}'s current assertions merges into the target revision's group, and a
   * correction also invalidates the target, as {@link #append} does for an incoming memory. Nothing
   * is written unless the target is still current and not forgotten, the two memories are distinct
   * and not yet in one group, and a correction leaves every moved revision a non-empty interval.
   */
  boolean relate(String profile, String memory, ConflictDecision decision) {
    String targetMemory = jdbc.sql("SELECT r.memory_id FROM assertion_revisions r JOIN memory_assertions a ON a.id = r.assertion_id "
        + "JOIN memories m ON m.id = r.memory_id JOIN memories incoming ON incoming.id = ? AND incoming.profile_id = a.profile_id "
        + "WHERE r.id = ? AND r.to_sequence IS NULL AND r.invalidated = 0 AND a.profile_id = ? AND m.forgotten = 0 "
        + "AND m.origin_source_id IS incoming.origin_source_id")
      .params(memory, decision.revisionId(), profile).query(String.class).optional().orElse(null);
    if (targetMemory == null || targetMemory.equals(memory)) return false;
    RevisionResponse target = history(profile, targetMemory).stream()
      .filter(r -> r.revisionId().equals(decision.revisionId())).findFirst().orElseThrow();
    List<RevisionResponse> own = history(profile, memory).stream()
      .filter(r -> r.memoryId().equals(memory) && r.recordedTo() == null && !r.invalidated()).toList();
    if (own.isEmpty() || own.stream().anyMatch(r -> r.factGroup().equals(target.factGroup()))) return false;
    String originId = jdbc.sql("SELECT origin_source_id FROM memories WHERE id = ?")
      .param(memory).query(String.class).optional().orElse(null);
    // No item is being completed here, so nothing would ask the person: both statements stand.
    if (originId != null && isCorrection(target.assertionId())) return false;
    Set<String> groups = new LinkedHashSet<>();
    for (RevisionResponse revision : own) groups.add(revision.factGroup());
    if (hasOtherOrigin(profile, target.factGroup(), originId)
      || groups.stream().anyMatch(group -> hasOtherOrigin(profile, group, originId))) return false;
    boolean correction = "correction".equals(decision.relationship());
    if (correction && own.stream().anyMatch(r -> r.validTo() != null && !target.validFrom().isBefore(r.validTo())))
      return false;
    Transaction tx = transaction();
    String evidence = new ObjectMapper().writeValueAsString(decision);
    for (RevisionResponse o : own) {
      jdbc.sql("UPDATE assertion_revisions SET recorded_to = ?, to_sequence = ? WHERE id = ? AND to_sequence IS NULL")
        .params(timestamp(tx.at()), tx.sequence(), o.revisionId()).update();
      String id = o.revisionId() + "@sleep:" + tx.sequence();
      insertRevision(id, o.assertionId(), memory, correction ? target.validFrom() : o.validFrom(), o.validTo(),
        o.statedAt(), tx, target.revisionId(), false);
      jdbc.sql("UPDATE assertion_revisions SET source_payload = ?, conflict_evidence = ? WHERE id = ?")
        .params(o.sourcePayload(), evidence, id).update();
    }
    if (correction) {
      jdbc.sql("UPDATE assertion_revisions SET recorded_to = ?, to_sequence = ? WHERE id = ? AND to_sequence IS NULL")
        .params(timestamp(tx.at()), tx.sequence(), target.revisionId()).update();
      insertRevision(target.revisionId() + "@corrected:" + tx.sequence(), target.assertionId(), target.memoryId(),
        target.validFrom(), target.validTo(), target.statedAt(), tx, target.revisionId(), true);
    }
    // The whole group moves, not just this memory's assertions: the decision makes both groups one
    // subject and property, and leaving the rest behind would re-resolve them without this memory,
    // restoring what it superseded or what superseded it.
    for (String group : groups) {
      jdbc.sql("""
        INSERT INTO assertion_group_moves(assertion_id, sequence, previous_group)
        SELECT id, ?, fact_group FROM memory_assertions WHERE profile_id = ? AND fact_group = ?
        """).params(tx.sequence(), profile, group).update();
      jdbc.sql("UPDATE memory_assertions SET fact_group = ? WHERE profile_id = ? AND fact_group = ?")
        .params(target.factGroup(), profile, group).update();
    }
    // Resolving the emptied groups closes their open segments; the merged group is resolved last.
    groups.add(target.factGroup());
    for (String group : groups) resolve(profile, group, tx);
    return true;
  }

  void insertRevision(String id, String assertion, String memory, Instant from, Instant to, Instant stated,
                      Transaction tx, String corrects, boolean invalidated) {
    jdbc.sql("""
      INSERT INTO assertion_revisions(id, assertion_id, memory_id, valid_from, valid_to, stated_at,
        recorded_from, from_sequence, corrects, invalidated) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
      """).params(id, assertion, memory, timestamp(from), timestamp(to), timestamp(stated), timestamp(tx.at()),
        tx.sequence(), corrects, invalidated ? 1 : 0).update();
  }

  /** Makes {@code assertions} a subject of their own, so that they no longer compete with the rest of {@code from}. */
  void move(String profile, List<String> assertions, String from, String to) {
    Transaction tx = transaction();
    for (String assertion : assertions) {
      jdbc.sql("INSERT INTO assertion_group_moves(assertion_id, sequence, previous_group) VALUES (?, ?, ?)")
        .params(assertion, tx.sequence(), from).update();
      jdbc.sql("UPDATE memory_assertions SET fact_group = ? WHERE id = ?").params(to, assertion).update();
    }
    resolve(profile, from, tx);
    resolve(profile, to, tx);
  }

  /** Invalidates the assertion's current revision, if it has one that still stands. */
  void end(String profile, String assertion) {
    record Open(String id, String memory, Instant from, Instant to, Instant stated, String payload, String group) {}
    Open open = jdbc.sql("SELECT r.*, a.fact_group FROM assertion_revisions r JOIN memory_assertions a ON a.id = r.assertion_id "
        + "WHERE a.id = ? AND a.profile_id = ? AND r.to_sequence IS NULL AND r.invalidated = 0")
      .params(assertion, profile).query((rs, _) -> new Open(rs.getString("id"), rs.getString("memory_id"), instant(rs.getString("valid_from")),
        instant(rs.getString("valid_to")), instant(rs.getString("stated_at")), rs.getString("source_payload"), rs.getString("fact_group")))
      .optional().orElse(null);
    if (open == null) return;
    Transaction tx = transaction();
    jdbc.sql("UPDATE assertion_revisions SET recorded_to = ?, to_sequence = ? WHERE id = ?")
      .params(timestamp(tx.at()), tx.sequence(), open.id()).update();
    String id = open.id() + "@ended:" + tx.sequence();
    insertRevision(id, assertion, open.memory(), open.from(), open.to(), open.stated(), tx, open.id(), true);
    jdbc.sql("UPDATE assertion_revisions SET source_payload = ? WHERE id = ?").params(open.payload(), id).update();
    resolve(profile, open.group(), tx);
  }

  /** Whether a person rewrote this outside statement. Then no later statement of a source may take it back. */
  private boolean isCorrection(String assertion) {
    return jdbc.sql("SELECT " + SqliteSourceChangeStore.edited("?")).param(assertion).query(Boolean.class).single();
  }

  void resolve(String profile, String group, Transaction tx) {
    List<ValidityResolver.Assertion> assertions = jdbc.sql("""
      SELECT r.*, a.source_occurrence FROM assertion_revisions r
      JOIN memory_assertions a ON a.id = r.assertion_id
      WHERE a.profile_id = ? AND a.fact_group = ? AND r.to_sequence IS NULL AND r.invalidated = 0
      """).params(profile, group).query((rs, _) -> new ValidityResolver.Assertion(rs.getString("id"),
        Instant.parse(rs.getString("valid_from")), instant(rs.getString("valid_to")), instant(rs.getString("stated_at")),
        rs.getString("source_occurrence"), rs.getLong("from_sequence"))).list();
    // Forgotten assertions still participate in resolution: forgetting hides evidence, never restores competitors.
    Set<ValidityResolver.Segment> pending = new LinkedHashSet<>(ValidityResolver.resolve(assertions));
    record OpenSegment(long rowId, ValidityResolver.Segment segment) {}
    List<OpenSegment> existing = jdbc.sql("""
      SELECT rowid, revision_id, valid_from, valid_to FROM validity_segments
      WHERE profile_id = ? AND fact_group = ? AND to_sequence IS NULL
      """).params(profile, group).query((rs, _) -> new OpenSegment(rs.getLong("rowid"),
        new ValidityResolver.Segment(rs.getString("revision_id"), instant(rs.getString("valid_from")),
          instant(rs.getString("valid_to"))))).list();
    for (OpenSegment row : existing) {
      if (!pending.remove(row.segment())) {
        jdbc.sql("UPDATE validity_segments SET recorded_to = ?, to_sequence = ? WHERE rowid = ?")
          .params(timestamp(tx.at()), tx.sequence(), row.rowId()).update();
      }
    }
    for (ValidityResolver.Segment segment : pending) {
      jdbc.sql("""
        INSERT INTO validity_segments(revision_id, profile_id, fact_group, valid_from, valid_to, recorded_from, from_sequence)
        VALUES (?, ?, ?, ?, ?, ?, ?)
        """).params(segment.revisionId(), profile, group, timestamp(segment.from()), timestamp(segment.to()), timestamp(tx.at()), tx.sequence()).update();
    }
  }

  static Instant instant(String value) { return value == null ? null : Instant.parse(value); }

  /** Values originate only from parsed instants and a database integer, never caller SQL text. */
  static String visible(String memoryAlias, TemporalSnapshot snapshot) {
    return visibility(memoryAlias, snapshot, true);
  }

  /**
   * {@link #visible} with its bound on when validity starts widened: a memory that is visible at the
   * snapshot, or whose validity begins after it but that was already stated (else recorded) by then.
   * A past snapshot keeps knowledge time at now, so without the stated bound every memory stored
   * after that instant would read as upcoming. Superseded and ended memories stay out.
   */
  static String visibleOrUpcoming(String memoryAlias, TemporalSnapshot snapshot) {
    return visibility(memoryAlias, snapshot, false);
  }

  private static String visibility(String memoryAlias, TemporalSnapshot snapshot, boolean started) {
    String m = memoryAlias.isEmpty() ? "memories" : memoryAlias;
    String world = "'" + timestamp(snapshot.asOf()) + "'";
    String start = started
      ? " AND vs.valid_from <= " + world
      : " AND (vs.valid_from <= " + world + " OR COALESCE(ar.stated_at, vs.recorded_from) <= " + world + ")";
    return m + ".forgotten = 0 AND EXISTS (SELECT 1 FROM assertion_revisions ar INDEXED BY idx_revision_memory CROSS JOIN validity_segments vs INDEXED BY idx_segment_revision ON ar.id = vs.revision_id "
      + "WHERE ar.memory_id = " + m + ".id AND vs.profile_id = " + m + ".profile_id"
      + start
      + " AND (vs.valid_to IS NULL OR " + world + " < vs.valid_to) AND " + known("vs", snapshot) + ")";
  }

  /** A row's recorded interval holds the snapshot's knowledge cutoff and transaction watermark. */
  static String known(String row, TemporalSnapshot snapshot) {
    String known = "'" + timestamp(snapshot.knownAsOf()) + "'";
    return row + ".recorded_from <= " + known
      + " AND " + row + ".from_sequence <= " + snapshot.sequence()
      + " AND (" + row + ".recorded_to IS NULL OR " + known + " < " + row + ".recorded_to OR "
      + row + ".to_sequence > " + snapshot.sequence() + ")";
  }

  /** A validity segment holds at the snapshot: {@link #visible} for one revision instead of a whole memory. */
  static String segment(String row, TemporalSnapshot snapshot) {
    String world = "'" + timestamp(snapshot.asOf()) + "'";
    return row + ".valid_from <= " + world + " AND (" + row + ".valid_to IS NULL OR " + world + " < " + row + ".valid_to)"
      + " AND " + known(row, snapshot);
  }

  List<TemporalValidity> selected(String memory, TemporalSnapshot snapshot) {
    String world = timestamp(snapshot.asOf());
    return knownSegments(memory, snapshot, "s.valid_from <= ? AND (s.valid_to IS NULL OR ? < s.valid_to)", world, world);
  }

  /** The memory's segments known at the snapshot whose validity ended at or before its world time. */
  List<TemporalValidity> ended(String memory, TemporalSnapshot snapshot) {
    return knownSegments(memory, snapshot, "s.valid_to IS NOT NULL AND s.valid_to <= ?", timestamp(snapshot.asOf()));
  }

  private List<TemporalValidity> knownSegments(String memory, TemporalSnapshot snapshot, String validity, Object... validityParams) {
    return jdbc.sql("""
      SELECT a.id AS assertion_id, r.id AS revision_id, s.*, r.stated_at, a.source_occurrence, r.source_payload FROM validity_segments s
      JOIN assertion_revisions r ON r.id = s.revision_id JOIN memory_assertions a ON a.id = r.assertion_id
      JOIN memories m ON m.id = r.memory_id WHERE m.id = ? AND m.forgotten = 0
      AND %s
      AND s.recorded_from <= ? AND s.from_sequence <= ?
      AND (s.recorded_to IS NULL OR ? < s.recorded_to OR s.to_sequence > ?)
      ORDER BY s.valid_from
      """.formatted(validity)).param(memory).params(validityParams).params(timestamp(snapshot.knownAsOf()), snapshot.sequence(),
        timestamp(snapshot.knownAsOf()), snapshot.sequence()).query((rs, _) -> new TemporalValidity(rs.getString("assertion_id"),
          rs.getString("revision_id"), instant(rs.getString("valid_from")), instant(rs.getString("valid_to")),
          instant(rs.getString("recorded_from")), null,
          instant(rs.getString("stated_at")), rs.getString("source_occurrence"), rs.getString("fact_group"), rs.getString("source_payload"))).list();
  }

  List<TemporalValidity> segments(String profile, String memory) {
    return jdbc.sql("""
      SELECT a.id AS assertion_id, r.id AS revision_id, s.*, r.stated_at,
        a.source_occurrence, r.source_payload
      FROM assertion_revisions r JOIN validity_segments s ON s.revision_id = r.id
      JOIN memory_assertions a ON a.id = r.assertion_id JOIN memories m ON m.id = r.memory_id
      WHERE a.profile_id = ? AND m.id = ? AND m.forgotten = 0 ORDER BY s.from_sequence, s.valid_from
      """).params(profile, memory).query((rs, _) -> new TemporalValidity(rs.getString("assertion_id"),
        rs.getString("revision_id"), instant(rs.getString("valid_from")), instant(rs.getString("valid_to")),
        instant(rs.getString("recorded_from")), instant(rs.getString("recorded_to")),
        instant(rs.getString("stated_at")), rs.getString("source_occurrence"), rs.getString("fact_group"), rs.getString("source_payload"))).list();
  }

  // Historical segments also recover a winning assertion's group for merges made before move history existed.
  private static final String GROUPS_AT_CUTOFF = """
    WITH membership AS (
      SELECT a.id, a.source_occurrence, COALESCE(
        (SELECT s.fact_group FROM validity_segments s JOIN assertion_revisions r ON r.id = s.revision_id
         WHERE r.assertion_id = a.id AND s.from_sequence <= ? AND (s.to_sequence IS NULL OR s.to_sequence > ?)
         ORDER BY s.from_sequence DESC LIMIT 1),
        (SELECT move.previous_group FROM assertion_group_moves move
         WHERE move.assertion_id = a.id AND move.sequence > ? ORDER BY move.sequence LIMIT 1),
        a.fact_group) AS fact_group
      FROM memory_assertions a WHERE a.profile_id = ?
    )
    """;

  Optional<MemoryStore.FactHistory> factHistory(String profile, String memory,
                                                TemporalSnapshot snapshot) {
    long cutoff = jdbc.sql("SELECT COALESCE(MAX(sequence), 0) FROM temporal_transactions WHERE sequence <= ? AND recorded_at <= ?")
      .params(snapshot.sequence(), timestamp(snapshot.knownAsOf())).query(Long.class).single();
    String group = jdbc.sql(GROUPS_AT_CUTOFF + """
      SELECT a.fact_group FROM membership a
      JOIN assertion_revisions r ON r.assertion_id = a.id
      JOIN memories m ON m.id = r.memory_id
      WHERE r.memory_id = ? AND m.forgotten = 0
      ORDER BY r.from_sequence LIMIT 1
      """).params(cutoff, cutoff, cutoff, profile, memory).query(String.class).optional().orElse(null);
    if (group == null) return Optional.empty();

    List<RevisionResponse> revisions = jdbc.sql(GROUPS_AT_CUTOFF + """
      SELECT r.*, a.source_occurrence, a.fact_group, m.content
      FROM assertion_revisions r
      JOIN membership a ON a.id = r.assertion_id
      JOIN memories m ON m.id = r.memory_id
      WHERE a.fact_group = ? AND m.forgotten = 0
      ORDER BY r.from_sequence, r.id
      """).params(cutoff, cutoff, cutoff, profile, group).query((rs, _) -> new RevisionResponse(rs.getString("assertion_id"), rs.getString("id"),
        rs.getString("memory_id"), rs.getString("content"), instant(rs.getString("valid_from")), instant(rs.getString("valid_to")),
        instant(rs.getString("stated_at")), instant(rs.getString("recorded_from")), instant(rs.getString("recorded_to")),
        rs.getString("corrects"), rs.getString("source_occurrence"), rs.getInt("invalidated") != 0,
        rs.getString("fact_group"), rs.getString("source_payload"),
        rs.getString("conflict_evidence"))).list();

    List<TemporalValidity> segments = groupSegments(profile, group, cutoff, null);
    List<TemporalValidity> selected = groupSegments(profile, group, cutoff, snapshot);
    return Optional.of(new MemoryStore.FactHistory(group, revisions, segments, selected));
  }

  private List<TemporalValidity> groupSegments(String profile, String group, long cutoff,
                                               TemporalSnapshot snapshot) {
    String filter = snapshot == null ? "" : """
      AND s.fact_group = ? AND s.valid_from <= ? AND (s.valid_to IS NULL OR ? < s.valid_to)
      AND s.from_sequence <= ? AND (s.to_sequence IS NULL OR s.to_sequence > ?)
      """;
    var query = jdbc.sql(GROUPS_AT_CUTOFF + """
      SELECT a.id AS assertion_id, r.id AS revision_id, s.*, r.stated_at,
        a.source_occurrence, r.source_payload
      FROM validity_segments s
      JOIN assertion_revisions r ON r.id = s.revision_id
      JOIN membership a ON a.id = r.assertion_id
      JOIN memories m ON m.id = r.memory_id
      WHERE s.profile_id = ? AND a.fact_group = ? AND m.forgotten = 0
      """ + filter + " ORDER BY s.from_sequence, s.valid_from, r.id");
    if (snapshot == null) {
      query = query.params(cutoff, cutoff, cutoff, profile, profile, group);
    } else {
      query = query.params(cutoff, cutoff, cutoff, profile, profile, group, group,
        timestamp(snapshot.asOf()), timestamp(snapshot.asOf()), cutoff, cutoff);
    }
    return query.query((rs, _) -> new TemporalValidity(rs.getString("assertion_id"),
      rs.getString("revision_id"), instant(rs.getString("valid_from")), instant(rs.getString("valid_to")),
      instant(rs.getString("recorded_from")), instant(rs.getString("recorded_to")),
      instant(rs.getString("stated_at")),
      rs.getString("source_occurrence"), rs.getString("fact_group"), rs.getString("source_payload"))).list();
  }

  List<RevisionResponse> history(String profile, String memory) {
    return jdbc.sql("""
      SELECT r.*, a.source_occurrence, a.fact_group, m.content FROM assertion_revisions r
      JOIN memory_assertions a ON a.id = r.assertion_id JOIN memories m ON m.id = r.memory_id
      WHERE m.forgotten = 0 AND a.profile_id = ? AND a.id IN (SELECT assertion_id FROM assertion_revisions WHERE memory_id = ?)
      ORDER BY r.from_sequence, r.id
      """).params(profile, memory).query((rs, _) -> new RevisionResponse(rs.getString("assertion_id"), rs.getString("id"),
        rs.getString("memory_id"), rs.getString("content"), instant(rs.getString("valid_from")), instant(rs.getString("valid_to")),
        instant(rs.getString("stated_at")), instant(rs.getString("recorded_from")), instant(rs.getString("recorded_to")),
        rs.getString("corrects"), rs.getString("source_occurrence"), rs.getInt("invalidated") != 0, rs.getString("fact_group"), rs.getString("source_payload"), rs.getString("conflict_evidence"))).list();
  }
}
