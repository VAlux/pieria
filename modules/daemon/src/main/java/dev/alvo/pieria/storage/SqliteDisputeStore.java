package dev.alvo.pieria.storage;

import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.domain.dispute.Dispute.Action;
import dev.alvo.pieria.domain.dispute.Dispute.Side;
import dev.alvo.pieria.domain.dispute.Dispute.State;
import dev.alvo.pieria.domain.dispute.Dispute.Version;
import dev.alvo.pieria.domain.error.ConflictException;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.tools.Hash;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static dev.alvo.pieria.domain.temporal.TemporalSnapshot.timestamp;

/**
 * SQL for disputes, invoked inside the owning {@link MemoryStore} call. Every read joins both sides through the shared
 * temporal rule and one more predicate supplied by the surface asking (its source filter, or synthesis eligibility), so
 * a dispute whose counterpart that surface may not see does not exist for it.
 */
public final class SqliteDisputeStore {

  private static final ObjectMapper JSON = new ObjectMapper();
  /** The console is the only writer: no agent tool can open, explain or reopen a dispute. */
  private static final String AUTHOR = "person";

  private final JdbcClient jdbc;

  public SqliteDisputeStore(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  private static TemporalSnapshot latest(Instant at) {
    return new TemporalSnapshot(at, at, Long.MAX_VALUE, false);
  }

  /**
   * Disputes with both sides visible at {@code snapshot}. {@code sides} is ANDed for each side over its memory alias.
   * The joins start from {@code disputes}, which holds only what people reported, never from the memories.
   */
  private static String select(TemporalSnapshot snapshot, UnaryOperator<String> sides) {
    return """
      SELECT d.id, d.profile_id, d.opened_sequence,
        v.id AS version_id, v.action, v.author, v.reason, v.explanation, v.recorded_from, v.recorded_to, v.to_sequence,
        lr.id AS l_revision, lm.id AS l_memory, lm.type AS l_type, lm.content AS l_content, lm.session_id AS l_session,
        COALESCE(lr.source_payload, lm.payload) AS l_payload, ls.valid_from AS l_from, ls.valid_to AS l_to,
        rr.id AS r_revision, rm.id AS r_memory, rm.type AS r_type, rm.content AS r_content, rm.session_id AS r_session,
        COALESCE(rr.source_payload, rm.payload) AS r_payload, rs.valid_from AS r_from, rs.valid_to AS r_to
      FROM disputes d
      CROSS JOIN dispute_versions v ON v.dispute_id = d.id AND %s
      CROSS JOIN assertion_revisions lr ON lr.id = d.left_revision_id
      CROSS JOIN memories lm ON lm.id = lr.memory_id AND lm.forgotten = 0 AND %s
      CROSS JOIN validity_segments ls ON ls.revision_id = lr.id AND %s
      CROSS JOIN assertion_revisions rr ON rr.id = d.right_revision_id
      CROSS JOIN memories rm ON rm.id = rr.memory_id AND rm.forgotten = 0 AND %s
      CROSS JOIN validity_segments rs ON rs.revision_id = rr.id AND %s
      """.formatted(SqliteTemporalStore.known("v", snapshot),
        sides.apply("lm"), SqliteTemporalStore.segment("ls", snapshot),
        sides.apply("rm"), SqliteTemporalStore.segment("rs", snapshot));
  }

  private record Row(Dispute dispute, long opened) {
  }

  private static Row row(ResultSet rs, TemporalSnapshot snapshot) throws SQLException {
    return new Row(new Dispute(rs.getString("id"), rs.getString("profile_id"), side(rs, "l_"), side(rs, "r_"),
      version(rs, "version_id", snapshot)), rs.getLong("opened_sequence"));
  }

  private static Side side(ResultSet rs, String prefix) throws SQLException {
    return new Side(rs.getString(prefix + "memory"), rs.getString(prefix + "revision"), rs.getString(prefix + "type"),
      rs.getString(prefix + "content"), rs.getString(prefix + "session"), rs.getString(prefix + "payload"),
      SqliteTemporalStore.instant(rs.getString(prefix + "from")), SqliteTemporalStore.instant(rs.getString(prefix + "to")));
  }

  /** The version's end is left out when it was recorded after the snapshot: a reader there cannot know it ended. */
  private static Version version(ResultSet rs, String id, TemporalSnapshot snapshot) throws SQLException {
    Instant to = SqliteTemporalStore.instant(rs.getString("recorded_to"));
    boolean ended = to != null && !to.isAfter(snapshot.knownAsOf()) && rs.getLong("to_sequence") <= snapshot.sequence();
    return new Version(rs.getString(id), Action.fromWire(rs.getString("action")), rs.getString("author"),
      rs.getString("reason"), rs.getString("explanation"), SqliteTemporalStore.instant(rs.getString("recorded_from")),
      ended ? to : null);
  }

  /** Open disputes at {@code snapshot} touching any of {@code memoryIds}, oldest first. */
  public List<Dispute> open(Collection<String> memoryIds, TemporalSnapshot snapshot, UnaryOperator<String> sides) {
    if (memoryIds.isEmpty()) {
      return List.of();
    }
    TemporalSnapshot at = snapshot == null ? latest(Instant.now()) : snapshot;
    String ids = JSON.writeValueAsString(Set.copyOf(memoryIds));
    return jdbc.sql(select(at, sides) + " WHERE v.action <> 'explain' AND (lm.id IN (SELECT value FROM json_each(?))"
        + " OR rm.id IN (SELECT value FROM json_each(?))) ORDER BY d.opened_sequence")
      .params(ids, ids).query((rs, _) -> row(rs, at).dispute()).list();
  }

  /** Whether every one of {@code versionIds} is still the version of an open dispute at {@code snapshot}, both sides readable. */
  public boolean allOpen(Collection<String> versionIds, TemporalSnapshot snapshot, UnaryOperator<String> sides) {
    if (versionIds.isEmpty()) {
      return true;
    }
    TemporalSnapshot at = snapshot == null ? latest(Instant.now()) : snapshot;
    Set<String> wanted = Set.copyOf(versionIds);
    return wanted.size() == jdbc.sql(select(at, sides)
        + " WHERE v.action <> 'explain' AND v.id IN (SELECT value FROM json_each(?))")
      .param(JSON.writeValueAsString(wanted)).query((rs, _) -> rs.getString("version_id")).list().stream().distinct().count();
  }

  boolean none() {
    return jdbc.sql("SELECT NOT EXISTS (SELECT 1 FROM disputes)").query(Boolean.class).single();
  }

  Dispute.Page list(String profile, State state, String memoryId, Long before, int limit, TemporalSnapshot snapshot,
                    UnaryOperator<String> sides) {
    StringBuilder where = new StringBuilder(" WHERE d.profile_id = ?");
    List<Object> params = new ArrayList<>(List.of(profile));
    if (state != State.ALL) {
      where.append(state == State.OPEN ? " AND v.action <> 'explain'" : " AND v.action = 'explain'");
    }
    if (memoryId != null) {
      where.append(" AND (lm.id = ? OR rm.id = ?)");
      params.add(memoryId);
      params.add(memoryId);
    }
    if (before != null) {
      where.append(" AND d.opened_sequence < ?");
      params.add(before);
    }
    params.add(limit + 1);
    List<Row> rows = jdbc.sql(select(snapshot, sides) + where + " ORDER BY d.opened_sequence DESC LIMIT ?")
      .params(params).query((rs, _) -> row(rs, snapshot)).list();
    boolean more = rows.size() > limit;
    List<Row> page = more ? rows.subList(0, limit) : rows;
    return new Dispute.Page(page.stream().map(Row::dispute).toList(), more ? page.getLast().opened() : null);
  }

  Optional<Dispute> find(String profile, String id, TemporalSnapshot snapshot, UnaryOperator<String> sides) {
    return jdbc.sql(select(snapshot, sides) + " WHERE d.profile_id = ? AND d.id = ?").params(profile, id)
      .query((rs, _) -> row(rs, snapshot).dispute()).optional();
  }

  Optional<Dispute.History> history(String profile, String id, TemporalSnapshot snapshot, UnaryOperator<String> sides) {
    return find(profile, id, snapshot, sides).map(dispute -> new Dispute.History(dispute,
      jdbc.sql("SELECT * FROM dispute_versions WHERE dispute_id = ? AND recorded_from <= ? AND from_sequence <= ?"
          + " ORDER BY from_sequence")
        .params(id, timestamp(snapshot.knownAsOf()), snapshot.sequence())
        .query((rs, _) -> version(rs, "id", snapshot)).list()));
  }

  /** Must run inside a write transaction that already holds the writer lock. */
  Dispute.Opened open(String profile, String oneRevision, String otherRevision, String reason) {
    if (oneRevision.equals(otherRevision)) {
      throw new IllegalArgumentException("A conflict needs two different assertion revisions");
    }
    String left = oneRevision.compareTo(otherRevision) < 0 ? oneRevision : otherRevision;
    String right = left.equals(oneRevision) ? otherRevision : oneRevision;
    TemporalSnapshot now = latest(Instant.now());
    record Target(String memoryId, String type) {
    }
    List<Target> targets = new ArrayList<>();
    for (String revision : List.of(oneRevision, otherRevision)) {
      targets.add(jdbc.sql("SELECT m.id, m.type FROM assertion_revisions r JOIN memories m ON m.id = r.memory_id"
          + " WHERE r.id = ? AND m.profile_id = ? AND m.forgotten = 0 AND EXISTS (SELECT 1 FROM validity_segments vs"
          + " WHERE vs.revision_id = r.id AND " + SqliteTemporalStore.segment("vs", now) + ")")
        .params(revision, profile).query((rs, _) -> new Target(rs.getString(1), rs.getString(2))).optional()
        .orElseThrow(() -> new NotFoundException("No current assertion revision with id '" + revision + "'")));
    }
    if (targets.getFirst().memoryId().equals(targets.getLast().memoryId())) {
      throw new IllegalArgumentException("A conflict needs two different memories");
    }
    if (targets.stream().anyMatch(t -> t.type().equals("cluster"))) {
      throw new IllegalArgumentException("A generated synthesis cannot be a side of a conflict; use the memories behind it");
    }
    String id = Hash.hash128(profile, "dispute", left, right);
    Optional<Dispute> existing = find(profile, id, now, _ -> "1");
    if (existing.isPresent()) {
      return new Dispute.Opened(existing.get(), false);
    }
    var tx = new SqliteTemporalStore(jdbc).transaction();
    jdbc.sql("INSERT INTO disputes(id, profile_id, left_revision_id, right_revision_id, opened_sequence) VALUES (?, ?, ?, ?, ?)")
      .params(id, profile, left, right, tx.sequence()).update();
    return new Dispute.Opened(append(profile, id, Action.OPEN, reason, null, tx), true);
  }

  /** Must run inside a write transaction that already holds the writer lock. */
  Dispute explain(String profile, String id, String expectedVersion, String explanation) {
    Dispute current = current(profile, id, expectedVersion);
    if (!current.open()) {
      throw new ConflictException("The conflict is already explained; reopen it before explaining it again");
    }
    return append(profile, id, Action.EXPLAIN, current.version().reason(), explanation, close(current));
  }

  /** Must run inside a write transaction that already holds the writer lock. */
  Dispute reopen(String profile, String id, String expectedVersion, String reason) {
    Dispute current = current(profile, id, expectedVersion);
    if (current.open()) {
      throw new ConflictException("The conflict is already open");
    }
    return append(profile, id, Action.REOPEN, reason, null, close(current));
  }

  private Dispute current(String profile, String id, String expectedVersion) {
    if (jdbc.sql("SELECT COUNT(*) FROM disputes WHERE id = ? AND profile_id = ?").params(id, profile)
        .query(Integer.class).single() == 0) {
      throw NotFoundException.conflict(id);
    }
    return find(profile, id, latest(Instant.now()), _ -> "1").filter(d -> d.version().id().equals(expectedVersion))
      .orElseThrow(() -> new ConflictException("The conflict or one of its assertions changed; read it again before retrying"));
  }

  private SqliteTemporalStore.Transaction close(Dispute current) {
    var tx = new SqliteTemporalStore(jdbc).transaction();
    jdbc.sql("UPDATE dispute_versions SET recorded_to = ?, to_sequence = ? WHERE id = ? AND to_sequence IS NULL")
      .params(timestamp(tx.at()), tx.sequence(), current.version().id()).update();
    return tx;
  }

  private Dispute append(String profile, String id, Action action, String reason, String explanation,
                         SqliteTemporalStore.Transaction tx) {
    jdbc.sql("INSERT INTO dispute_versions(id, dispute_id, action, author, reason, explanation, recorded_from, from_sequence)"
        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)")
      .params(UUID.randomUUID().toString(), id, action.wire(), AUTHOR, reason, explanation, timestamp(tx.at()), tx.sequence())
      .update();
    // Clusters resting on either side are regenerated by the next run; the wiki compares versions when it is read.
    jdbc.sql("""
      INSERT INTO cluster_dirty(profile_id, cluster_id, reason, recorded_at)
      SELECT DISTINCT d.profile_id, d.ancestor_id, 'dispute', ? FROM cluster_dependencies d
      WHERE d.profile_id = ? AND d.descendant_kind = 'memory' AND d.descendant_id IN (
        SELECT r.memory_id FROM disputes x JOIN assertion_revisions r ON r.id IN (x.left_revision_id, x.right_revision_id)
        WHERE x.id = ?)
      ON CONFLICT(profile_id, cluster_id) DO UPDATE SET reason = excluded.reason, recorded_at = excluded.recorded_at
      """).params(timestamp(tx.at()), profile, id).update();
    // The clock may trail a transaction stamp by a tick, so read back no earlier than the write.
    Instant now = Instant.now();
    return find(profile, id, latest(now.isBefore(tx.at()) ? tx.at() : now), _ -> "1").orElseThrow();
  }

  /**
   * Removes every dispute on {@code memoryId} with its free text, at every cutoff. Text generated from one may quote its
   * reason, so those syntheses are emptied too and their memories returned to be forgotten. Wiki articles need nothing
   * here: an article is written with both sides among its citations, and forgetting either already empties it.
   */
  List<String> forget(String memoryId) {
    String disputes = "SELECT d.id FROM disputes d JOIN assertion_revisions r ON r.id IN (d.left_revision_id, d.right_revision_id)"
      + " WHERE r.memory_id = ?";
    List<String> ids = jdbc.sql(disputes).param(memoryId).query(String.class).list();
    if (ids.isEmpty()) {
      return List.of();
    }
    String json = JSON.writeValueAsString(ids);
    record Synthesis(String id, String memoryId) {
    }
    List<Synthesis> written = jdbc.sql("SELECT DISTINCT s.id, s.memory_id FROM cluster_syntheses s"
        + " JOIN cluster_synthesis_disputes x ON x.synthesis_id = s.id JOIN dispute_versions v ON v.id = x.version_id"
        + " WHERE v.dispute_id IN (SELECT value FROM json_each(?))")
      .param(json).query((rs, _) -> new Synthesis(rs.getString(1), rs.getString(2))).list();
    for (Synthesis synthesis : written) {
      jdbc.sql("UPDATE cluster_syntheses SET body = '' WHERE id = ?").param(synthesis.id()).update();
      jdbc.sql("DELETE FROM cluster_claim_evidence WHERE claim_id IN (SELECT id FROM cluster_claims WHERE synthesis_id = ?)")
        .param(synthesis.id()).update();
      jdbc.sql("DELETE FROM cluster_claims WHERE synthesis_id = ?").param(synthesis.id()).update();
      jdbc.sql("UPDATE memories SET content = '', embed_text = NULL WHERE id = ?").param(synthesis.memoryId()).update();
    }
    jdbc.sql("DELETE FROM dispute_versions WHERE dispute_id IN (SELECT value FROM json_each(?))").param(json).update();
    jdbc.sql("DELETE FROM disputes WHERE id IN (SELECT value FROM json_each(?))").param(json).update();
    return written.stream().map(Synthesis::memoryId).toList();
  }

  void deleteProfile(String profile) {
    jdbc.sql("DELETE FROM dispute_versions WHERE dispute_id IN (SELECT id FROM disputes WHERE profile_id = ?)").param(profile).update();
    jdbc.sql("DELETE FROM disputes WHERE profile_id = ?").param(profile).update();
  }
}
