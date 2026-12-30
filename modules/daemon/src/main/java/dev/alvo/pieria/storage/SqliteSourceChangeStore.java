package dev.alvo.pieria.storage;

import dev.alvo.pieria.api.request.SourceChangeRequest;
import dev.alvo.pieria.api.response.ConflictResponse;
import dev.alvo.pieria.api.response.SourceChangeResponse;
import dev.alvo.pieria.api.response.SourceChangeResponse.Applied;
import dev.alvo.pieria.api.response.SourceChangeResponse.Comparison;
import dev.alvo.pieria.api.response.SourceChangeResponse.Counts;
import dev.alvo.pieria.api.response.SourceChangeResponse.Statement;
import dev.alvo.pieria.domain.error.ConflictException;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.memory.MemoryCitations;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.source.SourceObservation;
import dev.alvo.pieria.tools.Hash;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static dev.alvo.pieria.domain.temporal.TemporalSnapshot.timestamp;

/**
 * SQL for changes at outside sources, invoked inside the transaction that completes an item's version, so a version and
 * what changed with it are stored together or not at all. A change never touches a person's correction. A source statement
 * that would replace one is moved beside it instead, and both hold until the person decides.
 */
public final class SqliteSourceChangeStore {

  static final Duration KEPT = Duration.ofDays(90);
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final TypeReference<List<String>> IDS = new TypeReference<>() {
  };
  /** An item that is not split into named parts, or a part that can't be told apart. */
  private static final String WHOLE = "";

  /** A person's own words over what a source said: the assertion's revision in force. */
  private record Correction(String assertionId, String group, String lifetime, String revisionId, String memoryId,
                            String originalId, String content, String part, long sequence) {
  }

  /** A source's statement that shares its subject with a correction. */
  private record Rival(String assertionId, String group, String memoryId, String part) {
  }

  private record Stored(String digest, boolean raw, int version, long sequence) {
  }

  private record Baseline(List<String> known, List<String> shown, boolean endsRivals) {
  }

  /** One row, with what the API does not show. */
  private record Row(SourceChangeResponse change, String lifetime, String accepted, String digest, List<String> previous,
                     List<String> latest, String assertionId, int revision, String appliedToken, String result) {
  }

  private record Difference(String state, String part, String before, String after) {
  }

  private final JdbcClient jdbc;
  private final SqliteTemporalStore temporal;

  public SqliteSourceChangeStore(JdbcClient jdbc) {
    this.jdbc = jdbc;
    this.temporal = new SqliteTemporalStore(jdbc);
  }

  /**
   * Whether a person rewrote assertion {@code id} or changed its dates. Ending what a source stopped saying is recorded
   * as a revision too, but changes neither.
   */
  static String edited(String id) {
    return "EXISTS (SELECT 1 FROM assertion_revisions e WHERE e.assertion_id = " + id
      + " AND json_extract(e.conflict_evidence, '$.expectedRevisionId') IS NOT NULL"
      + " AND COALESCE(json_extract(e.conflict_evidence, '$.content'), json_extract(e.conflict_evidence, '$.validFrom'),"
      + " json_extract(e.conflict_evidence, '$.validTo'), NULLIF(json_extract(e.conflict_evidence, '$.openEnded'), 0)) IS NOT NULL)";
  }

  // ---- observing ----

  public void observe(SourceObservation seen) {
    Stored stored = jdbc.sql("SELECT digest, raw, version, sequence FROM source_items WHERE lifetime = ?").param(seen.lifetime())
      .query((rs, _) -> new Stored(rs.getString(1), rs.getBoolean(2), rs.getInt(3), rs.getLong(4))).optional().orElse(null);
    Map<String, String> before = new TreeMap<>();
    jdbc.sql("SELECT locator, digest FROM source_fragments WHERE lifetime = ?").param(seen.lifetime())
      .query((rs, _) -> before.put(rs.getString(1), rs.getString(2))).list();
    int version = stored == null ? 1 : stored.version + 1;
    long since = stored == null ? 0 : stored.sequence;
    List<Difference> differences = differences(seen, stored, before);

    Set<String> decided = seen.raw() ? Set.of() : corrections(seen, since, version, before, differences);
    for (Difference d : differences) {
      if (!decided.contains(d.part)) {
        insert(seen, d, version, null,
          seen.raw() || stored == null ? List.of() : ended(seen.lifetime(), d.part, since),
          seen.raw() || stored == null ? List.of() : added(seen, d.part, since), false, null);
      }
    }
    save(seen, version);
    expire(seen.profileId());
  }

  private static List<Difference> differences(SourceObservation seen, Stored stored, Map<String, String> before) {
    if (stored == null) {
      return List.of(new Difference("new", WHOLE, null, seen.digest()));
    }
    List<Difference> found = new ArrayList<>();
    // Parts compare only with parts: a source switched between modes says nothing about any one of them.
    if (!before.isEmpty() && !seen.fragments().isEmpty()) {
      seen.fragments().forEach((part, digest) -> {
        String old = before.get(part);
        if (old == null) {
          found.add(new Difference("new", part, null, digest));
        } else if (!old.equals(digest)) {
          found.add(new Difference("changed", part, old, digest));
        }
      });
      before.forEach((part, digest) -> {
        if (!seen.fragments().containsKey(part)) {
          found.add(new Difference("gone", part, digest, null));
        }
      });
    }
    if (found.isEmpty()) {
      found.add(new Difference(stored.digest.equals(seen.digest()) ? "reprocessed" : "changed", WHOLE, stored.digest, seen.digest()));
    }
    return found;
  }

  /** Compares the version with every correction it touches, and returns the parts that need no entry of their own. */
  private Set<String> corrections(SourceObservation seen, long since, int version, Map<String, String> before,
                                  List<Difference> differences) {
    Set<String> decided = new HashSet<>();
    String wholeBefore = differences.getFirst().part.equals(WHOLE) ? differences.getFirst().before : null;
    for (Correction c : touched(seen, since)) {
      boolean here = c.lifetime.equals(seen.lifetime());
      String part = before.containsKey(c.part) || seen.fragments().containsKey(c.part) ? c.part : WHOLE;
      Difference own = !here ? null : differences.stream().filter(d -> d.part.equals(part) && !d.state.equals("reprocessed"))
        .findFirst().orElseGet(() -> part.equals(WHOLE) && !differences.getFirst().state.equals("reprocessed")
          ? new Difference("changed", WHOLE, wholeBefore, seen.digest()) : null);
      Baseline baseline = baseline(c.assertionId);
      List<Rival> rivals = separate(seen, c, since);
      if (baseline != null) {
        List<Rival> judged = rivals.stream().filter(r -> baseline.known.contains(r.memoryId)).toList();
        if (baseline.endsRivals) {
          judged.forEach(r -> end(seen.profileId(), r.assertionId));
        }
        rivals = rivals.stream().filter(r -> !judged.contains(r)).toList();
      }
      Row pending = pending(c.assertionId);
      if (own == null && rivals.isEmpty()) {
        continue;
      }
      if (own != null && own.state.equals("gone") && rivals.isEmpty()) {
        if (pending != null) {
          close(pending, "source_removed", null, null);
        }
        continue;
      }
      Difference cause = own != null && !own.state.equals("gone") ? own : elsewhere(differences, rivals.getFirst().part, seen);
      boolean agrees = rivals.isEmpty() && (seen.produced().contains(c.memoryId) || produces(seen, c.content));
      Set<String> latest = new LinkedHashSet<>();
      if (rivals.isEmpty()) {
        latest.addAll(added(seen, cause.part, since));
        latest.remove(c.memoryId);
        latest.remove(c.originalId);
        if (baseline != null) {
          baseline.known.forEach(latest::remove);
        }
      } else {
        rivals.forEach(r -> latest.add(r.memoryId));
      }
      if (pending != null) {
        step(pending, cause);
        if (rivals.isEmpty() && Objects.equals(cause.after, pending.accepted) && seen.produced().contains(c.originalId)) {
          close(pending, "withdrawn", null, null);
        } else if (agrees) {
          close(pending, "converged", null, null);
          remember(c, seen.profileId(), cause.after, List.copyOf(latest), false);
        } else {
          latest.addAll(pending.latest);
          update(pending, cause, latest);
        }
        decided.add(cause.part);
        continue;
      }
      if (own != null && own.state.equals("new")) {
        // The first version of an item, or a part that was away: there is nothing accepted to compare with.
        if (rivals.isEmpty()) {
          continue;
        }
      }
      List<String> previous = baseline != null && !baseline.shown.isEmpty() ? baseline.shown : List.of(c.originalId);
      if (agrees) {
        insert(seen, new Difference("converged", cause.part, cause.before, cause.after), version, c, previous, List.of(c.memoryId), false,
          "converged");
        remember(c, seen.profileId(), cause.after, List.of(), false);
        decided.add(cause.part);
      } else if (!rivals.isEmpty() || (!seen.produced().contains(c.originalId)
        && (baseline == null || (!latest.isEmpty() && movedOn(baseline, part, seen))))) {
        insert(seen, new Difference("disputed", cause.part, cause.before, cause.after), version, c, previous, List.copyOf(latest), true, null);
        decided.add(cause.part);
      }
    }
    return decided;
  }

  /**
   * Whether the source no longer says what the person decided against. When it said nothing then, any edit of an undivided
   * item would look like an answer, so only a part with a name of its own can ask again.
   */
  private static boolean movedOn(Baseline baseline, String part, SourceObservation seen) {
    return baseline.shown.isEmpty() ? !part.equals(WHOLE) : baseline.shown.stream().noneMatch(seen.produced()::contains);
  }

  private static Difference elsewhere(List<Difference> differences, String part, SourceObservation seen) {
    return differences.stream().filter(d -> d.part.equals(part)).findFirst()
      .orElse(new Difference("changed", seen.fragments().containsKey(part) ? part : WHOLE, null,
        seen.fragments().getOrDefault(part, seen.digest())));
  }

  /** Corrections of this item, and those of other items that share a subject with something the item just said. */
  private List<Correction> touched(SourceObservation seen, long since) {
    return jdbc.sql("""
        WITH said AS (
          SELECT DISTINCT a.fact_group FROM memories m JOIN assertion_revisions r ON r.memory_id = m.id
          JOIN memory_assertions a ON a.id = r.assertion_id
          WHERE m.profile_id = ?1 AND m.session_id = ?2 AND r.from_sequence > ?3)
        """ + corrections("(m.session_id = ?2 OR a.fact_group IN (SELECT fact_group FROM said)"
        + " OR 'beside:' || a.id IN (SELECT fact_group FROM said)) AND a.profile_id = ?1"))
      .params(seen.profileId(), seen.lifetime(), since).query((rs, _) -> correction(rs)).list();
  }

  private static String corrections(String where) {
    return "SELECT a.id, a.fact_group, m.session_id, r.id AS revision_id, m.id AS memory_id, m.content, r.from_sequence,"
      + " COALESCE(r.source_payload, m.payload) AS payload, (SELECT f.memory_id FROM assertion_revisions f"
      + " WHERE f.assertion_id = a.id ORDER BY f.from_sequence LIMIT 1) AS original_id"
      + " FROM memory_assertions a JOIN assertion_revisions r ON r.assertion_id = a.id AND r.to_sequence IS NULL AND r.invalidated = 0"
      + " JOIN memories m ON m.id = r.memory_id AND m.forgotten = 0 AND m.origin_source_id IS NOT NULL"
      + " WHERE " + where + " AND " + edited("a.id") + " ORDER BY a.id";
  }

  private static Correction correction(ResultSet rs) throws SQLException {
    return new Correction(rs.getString("id"), rs.getString("fact_group"), rs.getString("session_id"), rs.getString("revision_id"),
      rs.getString("memory_id"), rs.getString("original_id"), rs.getString("content"), part(rs.getString("payload")),
      rs.getLong("from_sequence"));
  }

  private static String part(String payload) {
    return MemoryOrigins.fragment(payload).or(() -> MemoryCitations.parse(payload).map(citation -> citation.label())).orElse(WHOLE);
  }

  /**
   * What the item now says about the correction's own subject. It is moved to a subject beside the correction's, where a
   * later statement of the source replaces it and never the correction.
   */
  private List<Rival> separate(SourceObservation seen, Correction c, long since) {
    String beside = "beside:" + c.assertionId;
    List<Rival> rivals = jdbc.sql("""
        SELECT a.id, a.fact_group, m.id AS memory_id, COALESCE(r.source_payload, m.payload) AS payload
        FROM memory_assertions a JOIN assertion_revisions r ON r.assertion_id = a.id AND r.to_sequence IS NULL AND r.invalidated = 0
        JOIN memories m ON m.id = r.memory_id AND m.forgotten = 0 AND m.origin_source_id IS NOT NULL
        WHERE a.profile_id = ?1 AND m.session_id = ?2 AND a.id <> ?3 AND m.id <> ?4
          AND ((a.fact_group = ?5 AND r.from_sequence > ?6) OR (a.fact_group = ?7 AND r.from_sequence > ?8))
          AND r.valid_to IS NULL AND NOT\s""" + edited("a.id") + " ORDER BY r.from_sequence")
      .params(seen.profileId(), seen.lifetime(), c.assertionId, c.memoryId, c.group, c.sequence, beside, since)
      .query((rs, _) -> new Rival(rs.getString(1), rs.getString(2), rs.getString(3), part(rs.getString(4)))).list();
    List<String> moved = rivals.stream().filter(r -> !r.group.equals(beside)).map(Rival::assertionId).toList();
    if (!moved.isEmpty()) {
      temporal.move(seen.profileId(), moved, c.group, beside);
    }
    return rivals;
  }

  private void end(String profile, String assertionId) {
    temporal.end(profile, assertionId);
  }

  private boolean produces(SourceObservation seen, String content) {
    return !seen.produced().isEmpty() && jdbc.sql("SELECT content FROM memories WHERE id IN (SELECT value FROM json_each(?))")
      .param(json(seen.produced())).query(String.class).list().stream().anyMatch(text -> plain(text).equals(plain(content)));
  }

  private static String plain(String text) {
    return text.strip().replaceAll("\\s+", " ").replaceAll("[.!]+$", "").toLowerCase(java.util.Locale.ROOT);
  }

  /** Statements of {@code part} first made by this version. */
  private List<String> added(SourceObservation seen, String part, long since) {
    return statements(seen.lifetime(), part, "r.invalidated = 0 AND r.valid_to IS NULL AND NOT EXISTS (SELECT 1 FROM assertion_revisions p"
      + " WHERE p.memory_id = m.id AND p.from_sequence <= ?2) AND r.corrects IS NULL", since);
  }

  /** Statements of {@code part} this version stopped making. */
  private List<String> ended(String lifetime, String part, long since) {
    return statements(lifetime, part, "(r.invalidated = 1 OR r.valid_to IS NOT NULL) AND r.from_sequence > ?2"
      + " AND EXISTS (SELECT 1 FROM assertion_revisions p WHERE p.memory_id = m.id AND p.from_sequence <= ?2)", since);
  }

  private List<String> statements(String lifetime, String part, String where, long since) {
    record Found(String id, String payload) {
    }
    return jdbc.sql("SELECT DISTINCT m.id, COALESCE(r.source_payload, m.payload) FROM memories m"
        + " JOIN assertion_revisions r ON r.memory_id = m.id AND r.to_sequence IS NULL WHERE m.session_id = ?1 AND m.forgotten = 0 AND "
        + where + " AND NOT " + edited("r.assertion_id") + " ORDER BY r.from_sequence")
      .params(lifetime, since).query((rs, _) -> new Found(rs.getString(1), rs.getString(2))).list().stream()
      .filter(f -> part.equals(WHOLE) || part.equals(part(f.payload))).map(Found::id).distinct().toList();
  }

  private void insert(SourceObservation seen, Difference d, int version, Correction c, List<String> previous, List<String> latest,
                      boolean pending, String resolution) {
    String id = Hash.hash128(seen.lifetime(), d.part, d.state, Integer.toString(version), c == null ? "" : c.assertionId);
    String now = timestamp(Instant.now());
    jdbc.sql("""
        INSERT INTO source_changes(id, profile_id, source_id, lifetime, item, locator, state, accepted_digest, digest, previous,
          latest, recorded_at, updated_at, assertion_id, correction_lifetime, pending, resolution)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
      .params(id, seen.profileId(), seen.sourceId(), seen.lifetime(), seen.item(), d.part, d.state, d.before, d.after,
        json(previous), json(latest), now, now, c == null ? null : c.assertionId, c == null ? null : c.lifetime, pending ? 1 : 0, resolution)
      .update();
    if (pending) {
      insertStep(id, 1, d);
    }
  }

  private void insertStep(String change, int step, Difference d) {
    jdbc.sql("INSERT INTO source_change_steps(change_id, step, before_digest, after_digest, recorded_at) VALUES (?, ?, ?, ?, ?)")
      .params(change, step, d.before, d.after, timestamp(Instant.now())).update();
  }

  private void step(Row pending, Difference cause) {
    insertStep(pending.change.id(), pending.change.updates() + 1, cause);
  }

  private void update(Row pending, Difference cause, Collection<String> latest) {
    jdbc.sql("UPDATE source_changes SET digest = ?, latest = ?, updated_at = ?, revision = revision + 1 WHERE id = ?")
      .params(cause.after, json(latest), timestamp(Instant.now()), pending.change.id()).update();
  }

  private void close(Row pending, String resolution, String token, Applied result) {
    jdbc.sql("""
        UPDATE source_changes SET pending = 0, resolution = ?, applied_token = ?, result = ?, updated_at = ?, revision = revision + 1
        WHERE id = ?""")
      .params(resolution, token, result == null ? null : JSON.writeValueAsString(result), timestamp(Instant.now()), pending.change.id())
      .update();
  }

  private void remember(Correction c, String profile, String digest, List<String> shown, boolean endsRivals) {
    Set<String> known = new LinkedHashSet<>(shown);
    known.addAll(statements(c.lifetime, WHOLE, "r.invalidated = 0 AND ?2 = 0", 0));
    Baseline old = baseline(c.assertionId);
    if (old != null && old.endsRivals && endsRivals) {
      known.addAll(old.known);
    }
    jdbc.sql("""
        INSERT INTO source_baselines(assertion_id, profile_id, lifetime, digest, override_revision, known, shown, ends_rivals)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(assertion_id) DO UPDATE SET digest = excluded.digest,
          override_revision = excluded.override_revision, known = excluded.known, shown = excluded.shown, ends_rivals = excluded.ends_rivals""")
      .params(c.assertionId, profile, c.lifetime, digest, c.revisionId, json(known), json(shown), endsRivals ? 1 : 0).update();
  }

  private Baseline baseline(String assertionId) {
    return jdbc.sql("SELECT known, shown, ends_rivals FROM source_baselines WHERE assertion_id = ?").param(assertionId)
      .query((rs, _) -> new Baseline(ids(rs.getString(1)), ids(rs.getString(2)), rs.getBoolean(3))).optional().orElse(null);
  }

  private void save(SourceObservation seen, int version) {
    jdbc.sql("""
        INSERT INTO source_items(lifetime, profile_id, source_id, item, raw, digest, version, sequence)
        VALUES (?, ?, ?, ?, ?, ?, ?, (SELECT COALESCE(MAX(sequence), 0) FROM temporal_transactions))
        ON CONFLICT(lifetime) DO UPDATE SET raw = excluded.raw, digest = excluded.digest, version = excluded.version,
          sequence = excluded.sequence""")
      .params(seen.lifetime(), seen.profileId(), seen.sourceId(), seen.item(), seen.raw() ? 1 : 0, seen.digest(), version).update();
    jdbc.sql("DELETE FROM source_fragments WHERE lifetime = ?").param(seen.lifetime()).update();
    seen.fragments().forEach((part, digest) -> jdbc.sql("INSERT INTO source_fragments(lifetime, locator, digest) VALUES (?, ?, ?)")
      .params(seen.lifetime(), part, digest).update());
  }

  // ---- removal ----

  private void expire(String profile) {
    Instant cutoff = Instant.now().minus(KEPT);
    String closed = "profile_id = ? AND pending = 0 AND updated_at < ?";
    jdbc.sql("DELETE FROM source_change_steps WHERE change_id IN (SELECT id FROM source_changes WHERE " + closed + ")")
      .params(profile, timestamp(cutoff)).update();
    jdbc.sql("DELETE FROM source_changes WHERE " + closed).params(profile, timestamp(cutoff)).update();
    jdbc.sql("DELETE FROM source_deletions WHERE profile_id = ? AND day < ?").params(profile, day(cutoff)).update();
  }

  private static String day(Instant at) {
    return LocalDate.ofInstant(at, ZoneOffset.UTC).toString();
  }

  /** The item is gone from its source: only the number of such items stays. */
  public void deleted(String lifetime) {
    jdbc.sql("""
        INSERT INTO source_deletions(profile_id, source_id, day, items) SELECT profile_id, source_id, ?, 1 FROM source_items WHERE lifetime = ?
        ON CONFLICT(profile_id, source_id, day) DO UPDATE SET items = items + 1""").params(day(Instant.now()), lifetime).update();
    purge(lifetime);
  }

  public void purge(String lifetime) {
    deleteChanges("lifetime = ?1 OR correction_lifetime = ?1", lifetime);
    jdbc.sql("DELETE FROM source_baselines WHERE lifetime = ?").param(lifetime).update();
    jdbc.sql("DELETE FROM source_fragments WHERE lifetime = ?").param(lifetime).update();
    jdbc.sql("DELETE FROM source_items WHERE lifetime = ?").param(lifetime).update();
  }

  public void purgeSource(String sourceId) {
    jdbc.sql("SELECT lifetime FROM source_items WHERE source_id = ?").param(sourceId).query(String.class).list().forEach(this::purge);
    deleteChanges("source_id = ?1", sourceId);
    jdbc.sql("DELETE FROM source_deletions WHERE source_id = ?").param(sourceId).update();
  }

  /** Forgetting a correction takes its comparisons along. Any other forgotten statement is left out when it is read. */
  void forget(String memoryId) {
    String assertions = "SELECT assertion_id FROM assertion_revisions WHERE memory_id = ?1 AND to_sequence IS NULL";
    deleteChanges("assertion_id IN (" + assertions + ")", memoryId);
    jdbc.sql("DELETE FROM source_baselines WHERE assertion_id IN (" + assertions + ")").param(memoryId).update();
  }

  void deleteProfile(String profile) {
    deleteChanges("profile_id = ?1", profile);
    jdbc.sql("DELETE FROM source_fragments WHERE lifetime IN (SELECT lifetime FROM source_items WHERE profile_id = ?)").param(profile).update();
    for (String table : List.of("source_items", "source_baselines", "source_deletions")) {
      jdbc.sql("DELETE FROM " + table + " WHERE profile_id = ?").param(profile).update();
    }
  }

  private void deleteChanges(String where, String param) {
    jdbc.sql("DELETE FROM source_change_steps WHERE change_id IN (SELECT id FROM source_changes WHERE " + where + ")").param(param).update();
    jdbc.sql("DELETE FROM source_changes WHERE " + where).param(param).update();
  }

  // ---- reading ----

  /** A change whose correction was withdrawn or forgotten is no longer about anything. */
  private static final String ROWS = "SELECT c.*, (SELECT COUNT(*) FROM source_change_steps s WHERE s.change_id = c.id) AS steps, r.memory_id"
    + " FROM source_changes c LEFT JOIN assertion_revisions r ON r.assertion_id = c.assertion_id AND r.to_sequence IS NULL AND r.invalidated = 0"
    + " LEFT JOIN memories m ON m.id = r.memory_id AND m.forgotten = 0"
    + " WHERE (c.assertion_id IS NULL OR m.id IS NOT NULL) AND ";

  private static Row row(ResultSet rs) throws SQLException {
    return new Row(new SourceChangeResponse(rs.getString("id"), rs.getString("source_id"), rs.getString("item"), rs.getString("locator"),
      rs.getString("state"), rs.getBoolean("pending"), Math.max(1, rs.getInt("steps")), SqliteTemporalStore.instant(rs.getString("recorded_at")),
      SqliteTemporalStore.instant(rs.getString("updated_at")), rs.getString("resolution"), rs.getString("memory_id")),
      rs.getString("lifetime"), rs.getString("accepted_digest"), rs.getString("digest"), ids(rs.getString("previous")), ids(rs.getString("latest")),
      rs.getString("assertion_id"), rs.getInt("revision"), rs.getString("applied_token"), rs.getString("result"));
  }

  private Row pending(String assertionId) {
    return jdbc.sql(ROWS + "c.assertion_id = ? AND c.pending = 1").param(assertionId).query((rs, _) -> row(rs)).optional().orElse(null);
  }

  /** @param cursor {@code pending:position} of the last row read, or null */
  SourceChangeResponse.Page list(String profile, String source, Collection<String> states, Boolean pending, Instant from, Instant to,
                                 String cursor, int limit) {
    StringBuilder where = new StringBuilder("c.profile_id = ? AND (c.pending = 1 OR c.updated_at >= ?)");
    List<Object> params = new ArrayList<>(List.of(profile, timestamp(Instant.now().minus(KEPT))));
    if (source != null) {
      where.append(" AND c.source_id = ?");
      params.add(source);
    }
    if (!states.isEmpty()) {
      where.append(" AND c.state IN (SELECT value FROM json_each(?))");
      params.add(json(states));
    }
    if (pending != null) {
      where.append(" AND c.pending = ?");
      params.add(pending ? 1 : 0);
    }
    if (from != null) {
      where.append(" AND c.updated_at >= ?");
      params.add(timestamp(from));
    }
    if (to != null) {
      where.append(" AND c.updated_at < ?");
      params.add(timestamp(to));
    }
    if (cursor != null) {
      where.append(" AND (c.pending, c.position) < (?, ?)");
      String[] at = cursor.split(":");
      params.add(Integer.parseInt(at[0]));
      params.add(Long.parseLong(at[1]));
    }
    params.add(limit + 1);
    record Placed(SourceChangeResponse change, long position) {
    }
    List<Placed> rows = jdbc.sql(ROWS + where + " ORDER BY c.pending DESC, c.position DESC LIMIT ?").params(params)
      .query((rs, _) -> new Placed(row(rs).change, rs.getLong("position"))).list();
    boolean more = rows.size() > limit;
    List<Placed> page = more ? rows.subList(0, limit) : rows;
    return new SourceChangeResponse.Page(page.stream().map(Placed::change).toList(),
      more ? (page.getLast().change.pending() ? 1 : 0) + ":" + page.getLast().position : null);
  }

  List<Counts> counts(String profile, Instant since) {
    Map<String, int[]> found = new TreeMap<>();
    jdbc.sql(ROWS + "c.profile_id = ? AND (c.pending = 1 OR c.updated_at >= ?)").params(profile, timestamp(since)).query((rs, _) -> {
      int[] n = found.computeIfAbsent(rs.getString("source_id"), _ -> new int[6]);
      if (rs.getInt("pending") == 1) {
        n[5]++;
      }
      if (rs.getString("updated_at").compareTo(timestamp(since)) >= 0) {
        switch (rs.getString("state")) {
          case "new" -> n[0]++;
          case "changed", "converged" -> n[1]++;
          case "disputed" -> n[2]++;
          case "gone" -> n[3]++;
          default -> { }
        }
      }
      return n;
    }).list();
    jdbc.sql("SELECT source_id, SUM(items) FROM source_deletions WHERE profile_id = ? AND day >= ? GROUP BY source_id")
      .params(profile, day(since)).query((rs, _) -> found.computeIfAbsent(rs.getString(1), _ -> new int[6])[4] = rs.getInt(2)).list();
    return found.entrySet().stream().map(e -> {
      int[] n = e.getValue();
      return new Counts(e.getKey(), n[0], n[1], n[2], n[3], n[4], n[5]);
    }).sorted(java.util.Comparator.comparingInt((Counts c) -> -c.pending()).thenComparing(Counts::sourceId)).toList();
  }

  private Row require(String profile, String id) {
    return jdbc.sql(ROWS + "c.profile_id = ? AND c.id = ?").params(profile, id).query((rs, _) -> row(rs)).optional()
      .orElseThrow(() -> new NotFoundException("No source change with id '" + id + "'"));
  }

  Comparison compare(String profile, String id) {
    return compare(require(profile, id));
  }

  private Comparison compare(Row row) {
    List<Statement> previous = read(row.previous);
    List<Statement> latest = row.change.state().equals("disputed") && row.change.pending()
      ? read(row.latest).stream().filter(Statement::holds).toList() : read(row.latest);
    Statement current = row.assertionId == null ? null : jdbc.sql(STATEMENT + "r.assertion_id = ? AND r.to_sequence IS NULL")
      .param(row.assertionId).query((rs, _) -> statement(rs)).optional().orElse(null);
    String url = jdbc.sql("SELECT payload FROM memories WHERE session_id = ? AND forgotten = 0 AND origin_source_id = ? LIMIT 1")
      .params(row.lifetime, row.change.sourceId()).query(String.class).optional().flatMap(MemoryOrigins::parse)
      .map(origin -> origin.url()).filter(link -> link.startsWith("https://") || link.startsWith("http://")).orElse(null);
    String version = !row.change.pending() ? null : Hash.hash128(row.change.id(), Integer.toString(row.revision),
      current == null ? "" : current.revisionId(), latest.stream().map(Statement::revisionId).collect(Collectors.joining(",")));
    return new Comparison(row.change, previous, previous.size() == row.previous.size(), latest, current, url, version);
  }

  private static final String STATEMENT = "SELECT m.id, r.id AS revision_id, m.content, COALESCE(r.stated_at, r.valid_from) AS dated,"
    + " (r.to_sequence IS NULL AND r.invalidated = 0 AND r.valid_to IS NULL) AS holds"
    + " FROM assertion_revisions r JOIN memories m ON m.id = r.memory_id AND m.forgotten = 0 WHERE ";

  private static Statement statement(ResultSet rs) throws SQLException {
    return new Statement(rs.getString("id"), rs.getString("revision_id"), rs.getString("content"),
      SqliteTemporalStore.instant(rs.getString("dated")), rs.getBoolean("holds"));
  }

  /** The newest wording of each memory that still exists, in the given order. One that holds comes before one that ended. */
  private List<Statement> read(List<String> memories) {
    Map<String, Statement> found = new LinkedHashMap<>();
    jdbc.sql(STATEMENT + "m.id IN (SELECT value FROM json_each(?)) ORDER BY holds DESC, r.from_sequence DESC").param(json(memories))
      .query((rs, _) -> statement(rs)).list().forEach(s -> found.putIfAbsent(s.memoryId(), s));
    return memories.stream().map(found::get).filter(Objects::nonNull).toList();
  }

  // ---- deciding ----

  /** A decision checked against the comparison as it is now. */
  record Decision(Comparison comparison, String action, String text, Statement counterpart, List<String> ending, String token) {
  }

  Optional<Applied> alreadyApplied(String profile, String id, SourceChangeRequest request) {
    Row row = require(profile, id);
    if (row.change.pending()) {
      return Optional.empty();
    }
    if (request.previewToken() != null && request.previewToken().equals(row.appliedToken)) {
      return Optional.of(JSON.readValue(row.result, Applied.class));
    }
    throw new ConflictException("This change was already decided");
  }

  Decision decide(String profile, String id, SourceChangeRequest request) {
    Row row = require(profile, id);
    Comparison now = compare(row);
    if (now.version() == null || !now.version().equals(request.version())) {
      throw new ConflictException("The source or the correction changed; read the comparison again");
    }
    String text = request.text() == null || request.text().isBlank() ? null : request.text().strip();
    if (request.action().equals("keep") != (text == null)) {
      throw new IllegalArgumentException("text is required to revise or flag, and only allowed there");
    }
    if (request.action().equals("flag") && text.length() > ConflictResponse.MAX_TEXT) {
      throw new IllegalArgumentException("text must be at most " + ConflictResponse.MAX_TEXT + " characters to flag a conflict");
    }
    if (!request.action().equals("flag") && request.statementRevision() != null) {
      throw new IllegalArgumentException("statementRevision is only allowed with flag");
    }
    Statement counterpart = request.action().equals("flag") ? counterpart(now, request.statementRevision()) : null;
    List<String> ending = request.action().equals("flag") ? List.of() : beside(profile, row.assertionId);
    return new Decision(now, request.action(), text, counterpart, ending, Hash.hash128(now.version(), request.action(),
      text == null ? "" : text, counterpart == null ? "" : counterpart.revisionId(), String.join(",", ending)));
  }

  private static Statement counterpart(Comparison now, String revision) {
    List<Statement> fitting = now.latest().stream().filter(s -> revision == null || s.revisionId().equals(revision)).toList();
    if (!now.current().holds() || fitting.size() != 1) {
      throw new IllegalArgumentException(now.latest().size() > 1 && revision == null
        ? "Choose which of the source's statements the conflict is with"
        : "A conflict needs two statements that both hold. Keep or revise the correction instead");
    }
    return fitting.getFirst();
  }

  private List<String> beside(String profile, String assertionId) {
    return jdbc.sql("""
        SELECT a.id FROM memory_assertions a JOIN assertion_revisions r ON r.assertion_id = a.id AND r.to_sequence IS NULL AND r.invalidated = 0
        JOIN memories m ON m.id = r.memory_id AND m.forgotten = 0 WHERE a.profile_id = ? AND a.fact_group = ? AND r.valid_to IS NULL ORDER BY a.id""")
      .params(profile, "beside:" + assertionId).query(String.class).list();
  }

  /** Closes the comparison in the transaction that carried the decision out. */
  Applied finish(String profile, Decision decision, Applied result) {
    Row row = require(profile, decision.comparison.change().id());
    boolean ends = !decision.action.equals("flag");
    decision.ending.forEach(assertion -> end(profile, assertion));
    Correction c = jdbc.sql(corrections("a.id = ?")).param(row.assertionId).query((rs, _) -> correction(rs)).single();
    remember(c, profile, row.digest, decision.comparison.latest().stream().map(Statement::memoryId).toList(), ends);
    close(row, decision.action, decision.token, result);
    return result;
  }

  private static String json(Collection<String> ids) {
    return JSON.writeValueAsString(ids);
  }

  private static List<String> ids(String json) {
    return JSON.readValue(json, IDS);
  }
}
