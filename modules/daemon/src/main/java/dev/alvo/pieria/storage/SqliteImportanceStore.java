package dev.alvo.pieria.storage;

import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.domain.importance.Anchor;
import dev.alvo.pieria.domain.importance.AnchorKind;
import dev.alvo.pieria.domain.importance.AnchorPrecision;
import dev.alvo.pieria.domain.importance.AnchorStatus;
import dev.alvo.pieria.domain.importance.Assessment;
import dev.alvo.pieria.domain.importance.AssessmentCounts;
import dev.alvo.pieria.domain.importance.AssessmentQueueEntry;
import dev.alvo.pieria.domain.importance.Attention;
import dev.alvo.pieria.domain.importance.Importance;
import dev.alvo.pieria.domain.importance.NowRow;
import dev.alvo.pieria.domain.importance.RuleAssessments;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static dev.alvo.pieria.domain.temporal.TemporalSnapshot.timestamp;
import static dev.alvo.pieria.storage.SqliteSleepStore.chunks;
import static dev.alvo.pieria.storage.SqliteSleepStore.placeholders;

/**
 * SQL for the assessment queue, the model's assessments and the person's corrections, invoked from
 * {@link SqliteMemoryStore}. Times are written in the store's fixed-width instant format, so they
 * order the same as text and as instants.
 */
final class SqliteImportanceStore {
  private static final int MAX_PROFILE_DEPTH = 64;
  private static final String ASSESSMENT_COLUMNS = "memory_id, profile_id, importance, anchor_kind, anchor_status,"
    + " anchor_phrase, anchor_value, anchor_precision, reason, classifier, model, generated_role, generated_provider,"
    + " priorities_hash, assessed_at";
  private static final String ATTENTION_COLUMNS = "memory_id, profile_id, importance, anchor_kind, anchor_value,"
    + " anchor_precision, pinned, dismissed_at, updated_at";
  private static final String NOW_COLUMNS = """
    m.id AS id, m.session_id AS session_id, m.type AS type, m.content AS content, m.topic_key AS topic_key,
    m.supersedes AS supersedes, m.superseded AS superseded, m.payload AS payload, NULL AS embed_text,
    m.created_at AS created_at, m.profile_id AS owner_id, p.name AS owner_name,
    a.memory_id AS a_memory_id, a.profile_id AS a_profile_id, a.importance AS a_importance,
    a.anchor_kind AS a_anchor_kind, a.anchor_status AS a_anchor_status, a.anchor_phrase AS a_anchor_phrase,
    a.anchor_value AS a_anchor_value, a.anchor_precision AS a_anchor_precision, a.reason AS a_reason,
    a.classifier AS a_classifier, a.model AS a_model, a.generated_role AS a_generated_role,
    a.generated_provider AS a_generated_provider, a.priorities_hash AS a_priorities_hash,
    a.assessed_at AS a_assessed_at,
    t.memory_id AS t_memory_id, t.profile_id AS t_profile_id, t.importance AS t_importance,
    t.anchor_kind AS t_anchor_kind, t.anchor_value AS t_anchor_value, t.anchor_precision AS t_anchor_precision,
    t.pinned AS t_pinned, t.dismissed_at AS t_dismissed_at, t.updated_at AS t_updated_at""";

  /** Queue priority of a memory just stored or revised. */
  private static final int PRIORITY_FRESH = 0;
  /** Queue priority of the startup backfill and of a re-assess, drained after fresh rows. */
  private static final int PRIORITY_BULK = 1;

  private final JdbcClient jdbc;

  SqliteImportanceStore(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  // Queue

  /**
   * What a just-stored or just-revised memory needs: a rule-only memory gets its rule row now and
   * never waits in the queue; any other memory is queued ahead of bulk work.
   */
  void assessOrEnqueue(Memory memory, String profileId, Instant at) {
    if (RuleAssessments.ruleOnly(memory)) {
      saveRuleAssessmentIfAbsent(RuleAssessments.ruleAssessment(memory, profileId, at));
    } else {
      enqueueUnassessed(memory.id(), at);
    }
  }

  /**
   * Queues a memory ahead of bulk work unless it already has an assessment. A bulk row already
   * waiting for the same memory is raised to the front instead.
   */
  void enqueueUnassessed(String memoryId, Instant at) {
    jdbc.sql("INSERT INTO assessment_queue (memory_id, enqueued_at, attempts, priority)"
        + " SELECT ?, ?, 0, " + PRIORITY_FRESH
        + " WHERE NOT EXISTS (SELECT 1 FROM memory_assessments WHERE memory_id = ?)"
        + " ON CONFLICT (memory_id) DO UPDATE SET priority = " + PRIORITY_FRESH)
      .params(memoryId, timestamp(at), memoryId)
      .update();
  }

  /** A rule row for a live memory that has no assessment yet; the memory leaves the queue either way. */
  private void saveRuleAssessmentIfAbsent(Assessment a) {
    jdbc.sql("INSERT OR IGNORE INTO memory_assessments (" + ASSESSMENT_COLUMNS + ")"
        + " SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?"
        + " WHERE EXISTS (SELECT 1 FROM memories WHERE id = ? AND forgotten = 0)")
      .params(assessmentParams(a, a.memoryId()))
      .update();
    dropAssessmentQueueRow(a.memoryId());
  }

  /** Fresh rows first, then bulk rows; each in the order they were queued. */
  List<AssessmentQueueEntry> drainAssessmentQueue(int limit) {
    if (limit <= 0) {
      return List.of();
    }
    return jdbc.sql("SELECT memory_id, attempts, use_role FROM assessment_queue"
        + " ORDER BY priority, enqueued_at, rowid LIMIT ?")
      .param(limit)
      .query((rs, _) -> new AssessmentQueueEntry(rs.getString("memory_id"), rs.getInt("attempts"),
        rs.getString("use_role") == null ? null : SlotRole.fromWire(rs.getString("use_role"))))
      .list();
  }

  void recordAssessmentFailure(String memoryId) {
    jdbc.sql("UPDATE assessment_queue SET attempts = attempts + 1 WHERE memory_id = ?").param(memoryId).update();
  }

  void dropAssessmentQueueRow(String memoryId) {
    jdbc.sql("DELETE FROM assessment_queue WHERE memory_id = ?").param(memoryId).update();
  }

  /**
   * Queues, as bulk work, every non-forgotten memory with neither an assessment nor a queue row:
   * memories visible at {@code at} first, then historical ones; each part by space, newest first,
   * so consecutive rows belong to one space and a batch is one model call.
   */
  int backfillAssessmentQueue(Instant at) {
    String visible = SqliteTemporalStore.visible("m", new TemporalSnapshot(at, at, Long.MAX_VALUE, false));
    String insert = "INSERT OR IGNORE INTO assessment_queue (memory_id, enqueued_at, attempts, priority)"
      + " SELECT m.id, ?, 0, " + PRIORITY_BULK + " FROM memories m WHERE m.forgotten = 0"
      + " AND NOT EXISTS (SELECT 1 FROM memory_assessments a WHERE a.memory_id = m.id)"
      + " AND NOT EXISTS (SELECT 1 FROM assessment_queue q WHERE q.memory_id = m.id)";
    String order = " ORDER BY m.profile_id, m.created_at DESC, m.id";
    int added = jdbc.sql(insert + " AND " + visible + order).param(timestamp(at)).update();
    return added + jdbc.sql(insert + order).param(timestamp(at)).update();
  }

  /**
   * Queues, as bulk work, every non-forgotten memory of the profiles, by space, newest first. A
   * memory judged by a rule is skipped: its row cannot change on a re-assess.
   */
  int requeueAssessments(Collection<String> profileIds, Instant at, SlotRole use) {
    int added = 0;
    for (List<String> chunk : chunks(profileIds)) {
      List<Object> params = new ArrayList<>();
      params.add(timestamp(at));
      params.add(use == null ? null : use.wire());
      params.addAll(chunk);
      params.add(RuleAssessments.CLASSIFIER);
      added += jdbc.sql("INSERT INTO assessment_queue (memory_id, enqueued_at, attempts, priority, use_role)"
          + " SELECT m.id, ?, 0, " + PRIORITY_BULK + ", ? FROM memories m WHERE m.forgotten = 0"
          + " AND m.profile_id IN (" + placeholders(chunk) + ")"
          + " AND NOT EXISTS (SELECT 1 FROM memory_assessments a WHERE a.memory_id = m.id AND a.classifier = ?)"
          + " ORDER BY m.profile_id, m.created_at DESC, m.id"
          // A row already waiting as bulk work takes this re-assess's stamp and starts its attempts
          // again, since the failures it counted were another model's; fresh rows are left alone.
          + " ON CONFLICT (memory_id) DO UPDATE SET use_role = excluded.use_role, attempts = 0"
          + " WHERE assessment_queue.priority = " + PRIORITY_BULK
          + " AND assessment_queue.use_role IS NOT excluded.use_role")
        .params(params)
        .update();
    }
    return added;
  }

  int unqueueAssessed(Collection<String> profileIds) {
    int removed = 0;
    for (List<String> chunk : chunks(profileIds)) {
      removed += jdbc.sql("DELETE FROM assessment_queue WHERE memory_id IN (SELECT m.id FROM memories m"
          + " JOIN memory_assessments a ON a.memory_id = m.id WHERE m.profile_id IN (" + placeholders(chunk) + "))")
        .params(new ArrayList<Object>(chunk))
        .update();
    }
    return removed;
  }

  AssessmentCounts assessmentCounts(Collection<String> profileIds) {
    long queued = 0;
    long failed = 0;
    long assessable = 0;
    Instant last = null;
    for (List<String> chunk : chunks(profileIds)) {
      String in = " m.profile_id IN (" + placeholders(chunk) + ")";
      List<Object> params = new ArrayList<>(chunk);
      assessable += count("SELECT COUNT(*) FROM memories m WHERE m.forgotten = 0 AND" + in, params);
      queued += count("SELECT COUNT(*) FROM memories m JOIN assessment_queue q ON q.memory_id = m.id"
        + " WHERE m.forgotten = 0 AND" + in, params);
      failed += count("SELECT COUNT(*) FROM memories m WHERE m.forgotten = 0 AND" + in
        + " AND NOT EXISTS (SELECT 1 FROM memory_assessments a WHERE a.memory_id = m.id)"
        + " AND NOT EXISTS (SELECT 1 FROM assessment_queue q WHERE q.memory_id = m.id)", params);
      Instant chunkLast = jdbc.sql("SELECT MAX(a.assessed_at) FROM memories m JOIN memory_assessments a"
          + " ON a.memory_id = m.id WHERE" + in)
        .params(params)
        .query(String.class)
        .optional()
        .map(Instant::parse)
        .orElse(null);
      if (chunkLast != null && (last == null || chunkLast.isAfter(last))) {
        last = chunkLast;
      }
    }
    return new AssessmentCounts(queued, failed, assessable, last);
  }

  // Assessments

  void saveAssessment(Assessment a) {
    // Written only for a memory that still exists: the worker drains an id, a concurrent forget can
    // delete the memory's rows, and the late save must not leave an orphan assessment behind.
    jdbc.sql("INSERT INTO memory_assessments (" + ASSESSMENT_COLUMNS + ")"
        + " SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?"
        + " WHERE EXISTS (SELECT 1 FROM memories WHERE id = ? AND forgotten = 0)"
        + " ON CONFLICT (memory_id) DO UPDATE SET profile_id = excluded.profile_id,"
        + " importance = excluded.importance, anchor_kind = excluded.anchor_kind,"
        + " anchor_status = excluded.anchor_status, anchor_phrase = excluded.anchor_phrase,"
        + " anchor_value = excluded.anchor_value, anchor_precision = excluded.anchor_precision,"
        + " reason = excluded.reason, classifier = excluded.classifier, model = excluded.model,"
        + " generated_role = excluded.generated_role, generated_provider = excluded.generated_provider,"
        + " priorities_hash = excluded.priorities_hash, assessed_at = excluded.assessed_at")
      .params(assessmentParams(a, a.memoryId()))
      .update();
    dropAssessmentQueueRow(a.memoryId());
  }

  /** The assessment's columns in {@link #ASSESSMENT_COLUMNS} order, then {@code extra}. */
  private static List<Object> assessmentParams(Assessment a, Object... extra) {
    Anchor anchor = a.anchor() == null ? Anchor.NONE : a.anchor();
    List<Object> params = new ArrayList<>(Arrays.asList(a.memoryId(), a.profileId(), a.importance().wire(),
      anchor.kind().wire(), anchor.status().wire(), anchor.phrase(), anchor.value(),
      anchor.precision() == null ? null : anchor.precision().wire(), a.reason(), a.classifier(), a.model(),
      a.generatedRole(), a.generatedProvider(), a.prioritiesHash(), timestamp(a.assessedAt())));
    params.addAll(Arrays.asList(extra));
    return params;
  }

  Map<String, Assessment> assessments(Collection<String> memoryIds) {
    Map<String, Assessment> found = new LinkedHashMap<>();
    for (List<String> chunk : chunks(memoryIds)) {
      jdbc.sql("SELECT " + ASSESSMENT_COLUMNS + " FROM memory_assessments WHERE memory_id IN ("
          + placeholders(chunk) + ")")
        .params(new ArrayList<Object>(chunk))
        .query((rs, _) -> mapAssessment(rs, ""))
        .list()
        .forEach(a -> found.put(a.memoryId(), a));
    }
    return found;
  }

  // Corrections

  Optional<Attention> findAttention(String memoryId) {
    return jdbc.sql("SELECT " + ATTENTION_COLUMNS + " FROM memory_attention WHERE memory_id = ?")
      .param(memoryId)
      .query((rs, _) -> mapAttention(rs, ""))
      .optional();
  }

  /**
   * Saves the person's corrections, only for a memory that exists and is not forgotten: a correction
   * that lands after a forget must not leave an orphan row behind. A correction with nothing set
   * deletes the row.
   *
   * @return whether the correction was saved
   */
  boolean saveAttention(Attention a) {
    boolean empty = a.importance() == null && a.anchorKind() == null && !a.pinned() && a.dismissedAt() == null;
    if (empty) {
      jdbc.sql("DELETE FROM memory_attention WHERE memory_id = ?").param(a.memoryId()).update();
      return jdbc.sql("SELECT EXISTS (SELECT 1 FROM memories WHERE id = ? AND forgotten = 0)")
        .param(a.memoryId())
        .query(Integer.class)
        .single() == 1;
    }
    return jdbc.sql("INSERT INTO memory_attention (" + ATTENTION_COLUMNS + ") SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?"
        + " WHERE EXISTS (SELECT 1 FROM memories WHERE id = ? AND forgotten = 0)"
        + " ON CONFLICT (memory_id) DO UPDATE SET profile_id = excluded.profile_id,"
        + " importance = excluded.importance, anchor_kind = excluded.anchor_kind,"
        + " anchor_value = excluded.anchor_value, anchor_precision = excluded.anchor_precision,"
        + " pinned = excluded.pinned, dismissed_at = excluded.dismissed_at, updated_at = excluded.updated_at")
      .params(a.memoryId(), a.profileId(), a.importance() == null ? null : a.importance().wire(),
        a.anchorKind() == null ? null : a.anchorKind().wire(), a.anchorValue(),
        a.anchorPrecision() == null ? null : a.anchorPrecision().wire(), a.pinned() ? 1 : 0,
        timestamp(a.dismissedAt()), timestamp(a.updatedAt()), a.memoryId())
      .update() > 0;
  }

  Map<String, Attention> attentions(Collection<String> memoryIds) {
    Map<String, Attention> found = new LinkedHashMap<>();
    for (List<String> chunk : chunks(memoryIds)) {
      jdbc.sql("SELECT " + ATTENTION_COLUMNS + " FROM memory_attention WHERE memory_id IN ("
          + placeholders(chunk) + ")")
        .params(new ArrayList<Object>(chunk))
        .query((rs, _) -> mapAttention(rs, ""))
        .list()
        .forEach(a -> found.put(a.memoryId(), a));
    }
    return found;
  }

  /** Copies the person's whole correction row to a revised record; an existing row there is kept. */
  void copyAttention(String fromMemoryId, String toMemoryId) {
    jdbc.sql("INSERT OR IGNORE INTO memory_attention (" + ATTENTION_COLUMNS + ") SELECT ?, profile_id, importance,"
        + " anchor_kind, anchor_value, anchor_precision, pinned, dismissed_at, updated_at FROM memory_attention"
        + " WHERE memory_id = ?")
      .params(toMemoryId, fromMemoryId)
      .update();
  }

  /**
   * Carries what the person said about a subject to the memory that supersedes it: the importance
   * override and the pin, not the date or the dismissal. Nothing is written when there is neither.
   */
  void carryAttentionToSuccessor(String fromMemoryId, String toMemoryId, Instant at) {
    jdbc.sql("INSERT OR IGNORE INTO memory_attention (memory_id, profile_id, importance, pinned, updated_at)"
        + " SELECT ?, profile_id, importance, pinned, ? FROM memory_attention"
        + " WHERE memory_id = ? AND (importance IS NOT NULL OR pinned = 1)")
      .params(toMemoryId, timestamp(at), fromMemoryId)
      .update();
  }

  // Cleanup

  void deleteForMemory(String memoryId) {
    jdbc.sql("DELETE FROM assessment_queue WHERE memory_id = ?").param(memoryId).update();
    jdbc.sql("DELETE FROM memory_assessments WHERE memory_id = ?").param(memoryId).update();
    jdbc.sql("DELETE FROM memory_attention WHERE memory_id = ?").param(memoryId).update();
  }

  void deleteProfile(String profileId) {
    jdbc.sql("DELETE FROM assessment_queue WHERE memory_id IN (SELECT id FROM memories WHERE profile_id = ?)")
      .param(profileId).update();
    jdbc.sql("DELETE FROM memory_assessments WHERE profile_id = ?").param(profileId).update();
    jdbc.sql("DELETE FROM memory_attention WHERE profile_id = ?").param(profileId).update();
  }

  // Profiles and the Now screen

  /** The profile's parent, then its grandparent, up to the root; the profile itself is not included. */
  List<String> profileAncestors(String profileId) {
    return jdbc.sql("""
        WITH RECURSIVE up(id, depth) AS (
          SELECT parent_id, 1 FROM profiles WHERE id = ? AND parent_id IS NOT NULL
          UNION ALL
          SELECT p.parent_id, u.depth + 1 FROM profiles p JOIN up u ON p.id = u.id
          WHERE p.parent_id IS NOT NULL AND u.depth < ?
        )
        SELECT id FROM up ORDER BY depth
        """)
      .params(profileId, MAX_PROFILE_DEPTH)
      .query(String.class)
      .list();
  }

  /**
   * The non-cluster memories of {@code profileId} (widened by a bound profile scope) that are visible
   * at the snapshot or have not started yet, newest first. The embedding text is not read: the Now
   * screen never shows it, so each memory's {@code embedText} is null.
   */
  List<NowRow> nowRows(String profileId, TemporalSnapshot snapshot) {
    return jdbc.sql("SELECT " + NOW_COLUMNS + " FROM memories m JOIN profiles p ON p.id = m.profile_id"
        + " LEFT JOIN memory_assessments a ON a.memory_id = m.id"
        + " LEFT JOIN memory_attention t ON t.memory_id = m.id"
        + " WHERE " + ProfileScopeSql.matches("m.profile_id", profileId)
        + " AND m.type != 'cluster' AND " + SqliteTemporalStore.visibleOrUpcoming("m", snapshot)
        + " ORDER BY m.created_at DESC, m.id")
      .param(profileId)
      .query((rs, _) -> new NowRow(SqliteMemoryStore.mapMemory(rs), rs.getString("owner_id"),
        rs.getString("owner_name"),
        rs.getString("a_memory_id") == null ? null : mapAssessment(rs, "a_"),
        rs.getString("t_memory_id") == null ? null : mapAttention(rs, "t_")))
      .list();
  }

  // Mapping

  private static Assessment mapAssessment(ResultSet rs, String prefix) throws SQLException {
    String precision = rs.getString(prefix + "anchor_precision");
    Anchor anchor = new Anchor(AnchorKind.fromWire(rs.getString(prefix + "anchor_kind")),
      AnchorStatus.fromWire(rs.getString(prefix + "anchor_status")), rs.getString(prefix + "anchor_value"),
      precision == null ? null : AnchorPrecision.fromWire(precision), rs.getString(prefix + "anchor_phrase"));
    return new Assessment(rs.getString(prefix + "memory_id"), rs.getString(prefix + "profile_id"),
      Importance.fromWire(rs.getString(prefix + "importance")), anchor, rs.getString(prefix + "reason"),
      rs.getString(prefix + "classifier"), rs.getString(prefix + "model"), rs.getString(prefix + "generated_role"),
      rs.getString(prefix + "generated_provider"), rs.getString(prefix + "priorities_hash"),
      Instant.parse(rs.getString(prefix + "assessed_at")));
  }

  private static Attention mapAttention(ResultSet rs, String prefix) throws SQLException {
    String importance = rs.getString(prefix + "importance");
    String kind = rs.getString(prefix + "anchor_kind");
    String precision = rs.getString(prefix + "anchor_precision");
    String dismissed = rs.getString(prefix + "dismissed_at");
    return new Attention(rs.getString(prefix + "memory_id"), rs.getString(prefix + "profile_id"),
      importance == null ? null : Importance.fromWire(importance), kind == null ? null : AnchorKind.fromWire(kind),
      rs.getString(prefix + "anchor_value"), precision == null ? null : AnchorPrecision.fromWire(precision),
      rs.getInt(prefix + "pinned") != 0, dismissed == null ? null : Instant.parse(dismissed),
      Instant.parse(rs.getString(prefix + "updated_at")));
  }

  // Helpers

  private long count(String sql, List<Object> params) {
    Long n = jdbc.sql(sql).params(params).query(Long.class).single();
    return n == null ? 0L : n;
  }
}
