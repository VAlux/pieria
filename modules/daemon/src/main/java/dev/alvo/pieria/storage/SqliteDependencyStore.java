package dev.alvo.pieria.storage;

import dev.alvo.pieria.documents.DocumentIdentity;
import dev.alvo.pieria.domain.error.ConflictException;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.freshness.Dependency;
import dev.alvo.pieria.domain.freshness.Dependency.Action;
import dev.alvo.pieria.domain.freshness.Dependency.Claim;
import dev.alvo.pieria.domain.freshness.Dependency.Kind;
import dev.alvo.pieria.domain.freshness.Dependency.Reason;
import dev.alvo.pieria.domain.freshness.Dependency.Target;
import dev.alvo.pieria.domain.memory.MemoryCitations;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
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
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import static dev.alvo.pieria.domain.temporal.TemporalSnapshot.timestamp;

/**
 * SQL for dependencies, invoked inside the transaction that owns the change: a store that replaces a file, an item or a
 * document records what became of its tracked targets in the same transaction. No state is stored. A read compares the
 * accepted fingerprint with the last observation, so it can never show a result older than what it was made from.
 */
public final class SqliteDependencyStore {

  private static final ObjectMapper JSON = new ObjectMapper();
  /** The console is the only writer: no agent tool can link a claim or accept a change. */
  private static final String AUTHOR = "person";
  private static final int LABEL = 200;
  /** An ordinal added to tell equally named symbols of one file apart. It depends on their order, so it is no identity. */
  private static final Pattern ORDINAL = Pattern.compile("~\\d+$");
  private static final Pattern PARAMETER_COUNT = Pattern.compile("\\(\\d+\\)$");
  private static final Pattern PATH_MENTION = Pattern.compile("[\\w./@-]*\\w\\.\\w+");

  /**
   * What the asking surface may read: {@code memory} is ANDed over a memory alias, {@code source} takes an outside source
   * id, or null for the person's own material.
   */
  record Reader(UnaryOperator<String> memory, Predicate<String> source) {
    static final Reader ALL = new Reader(_ -> "1", _ -> true);
  }

  private enum Status {
    PRESENT, MOVED, NOT_FOUND, AMBIGUOUS, MISSING, UNREADABLE;

    private String wire() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  private record Seen(Status status, String fingerprint, String movedTo) {
    private static Seen of(Status status) {
      return new Seen(status, null, null);
    }
  }

  private record Tracked(String id, String profileId, Target target) {
  }

  /** The assertion revision selected at a snapshot and its bounds, compared as one string. */
  private record Selected(String fingerprint, String content, boolean readable) {
  }

  /** One transaction stamp for everything a call records, made only if something changed. */
  private final class Stamp {
    private SqliteTemporalStore.Transaction tx;

    private SqliteTemporalStore.Transaction get() {
      return tx == null ? tx = new SqliteTemporalStore(jdbc).transaction() : tx;
    }
  }

  private final JdbcClient jdbc;

  public SqliteDependencyStore(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  private static TemporalSnapshot latest(Instant at) {
    return new TemporalSnapshot(at, at, Long.MAX_VALUE, false);
  }

  private static Target target(ResultSet rs) throws SQLException {
    return new Target(Kind.fromWire(rs.getString("kind")), rs.getString("container"), rs.getString("item"),
      rs.getString("detail"), null);
  }

  // ---- reading ----

  /** Links of {@code memoryIds}, whatever profile each lives in, oldest first. */
  List<Dependency> of(Collection<String> memoryIds, TemporalSnapshot snapshot, Reader reader) {
    if (memoryIds.isEmpty() || jdbc.sql("SELECT NOT EXISTS (SELECT 1 FROM dependencies)").query(Boolean.class).single()) {
      return List.of();
    }
    return read("m.id IN (SELECT value FROM json_each(?))", JSON.writeValueAsString(Set.copyOf(memoryIds)), snapshot, reader);
  }

  /** Every link in one profile, oldest first. Only a person makes them, so there are few enough to read at once. */
  List<Dependency> all(String profile, TemporalSnapshot snapshot, Reader reader) {
    return read("d.profile_id = ?", profile, snapshot, reader);
  }

  private List<Dependency> read(String where, String param, TemporalSnapshot snapshot, Reader reader) {
    TemporalSnapshot at = snapshot == null ? latest(Instant.now()) : snapshot;
    return jdbc.sql("""
        SELECT d.id, d.profile_id, d.revision_id, d.opened_sequence, m.id AS memory_id, m.type, m.content,
          v.id AS version_id, v.accepted, v.recorded_from AS linked_at, t.kind, t.container, t.item, t.detail,
          o.id AS observation_id, o.status, o.fingerprint, o.moved_to, o.checked_at, o.recorded_from AS observed_from
        FROM dependencies d
        CROSS JOIN dependency_versions v ON v.dependency_id = d.id AND v.action <> 'detach' AND %s
        CROSS JOIN dependency_targets t ON t.id = v.target_id
        CROSS JOIN assertion_revisions r ON r.id = d.revision_id
        CROSS JOIN memories m ON m.id = r.memory_id AND m.forgotten = 0 AND %s
        LEFT JOIN dependency_observations o ON o.target_id = t.id AND %s
        WHERE %s AND EXISTS (SELECT 1 FROM validity_segments s WHERE s.revision_id = r.id AND %s)
        ORDER BY d.opened_sequence
        """.formatted(SqliteTemporalStore.known("v", at), reader.memory.apply("m"), SqliteTemporalStore.known("o", at), where,
          SqliteTemporalStore.segment("s", at)))
      .param(param).query((rs, _) -> dependency(rs, at, reader)).list().stream().flatMap(Optional::stream).toList();
  }

  /** Empty when the target may not be read: then the link does not exist for this reader. */
  private Optional<Dependency> dependency(ResultSet rs, TemporalSnapshot at, Reader reader) throws SQLException {
    Target target = target(rs);
    String accepted = rs.getString("accepted");
    if (!admits(reader, target)) {
      return Optional.empty();
    }
    Reason reason;
    String observation;
    Instant checked;
    String label;
    Target movedTo = null;
    if (target.kind() == Kind.ASSERTION) {
      Selected now = selected(target.container(), accepted, at, reader);
      if (!now.readable) {
        return Optional.empty();
      }
      reason = compare(accepted, now.fingerprint);
      observation = now.fingerprint == null ? "none" : Hash.hash128(now.fingerprint);
      checked = at.knownAsOf();
      label = excerpt(now.content);
    } else {
      String status = rs.getString("status");
      Instant observedFrom = SqliteTemporalStore.instant(rs.getString("observed_from"));
      reason = status == null ? Reason.NOT_OBSERVED
        // An observation says what was there when it was made, and nothing about the time before.
        : at.asOf().isBefore(observedFrom) ? Reason.HISTORY
        : status.equals("present") ? (accepted.equals(rs.getString("fingerprint")) ? Reason.UNCHANGED : Reason.CHANGED)
        : Reason.valueOf(status.toUpperCase(Locale.ROOT));
      observation = status == null ? "none" : rs.getString("observation_id");
      // A later check is not known to a reader who fixed an earlier cutoff.
      checked = SqliteTemporalStore.instant(rs.getString("checked_at"));
      if (checked != null && checked.isAfter(at.knownAsOf())) {
        checked = observedFrom;
      }
      label = label(target);
      if (reason == Reason.MOVED && rs.getString("moved_to") != null) {
        Target moved = new Target(target.kind(), target.container(), rs.getString("moved_to"), target.detail(), null);
        movedTo = moved.labelled(label(moved));
      }
    }
    return Optional.of(new Dependency(rs.getString("id"), rs.getString("profile_id"),
      new Claim(rs.getString("memory_id"), rs.getString("revision_id"), rs.getString("type"), rs.getString("content")),
      target.labelled(label), reason.state(), reason, granularity(target, accepted), movedTo, rs.getString("version_id"),
      observation, SqliteTemporalStore.instant(rs.getString("linked_at")), checked, rs.getLong("opened_sequence")));
  }

  private static String granularity(Target target, String accepted) {
    return switch (target.kind()) {
      case CODE_FILE -> "file";
      case CODE_SYMBOL -> accepted.startsWith("file:") ? "file" : "symbol";
      case HARVEST_ITEM -> "item";
      case DOCUMENT_PART -> "part";
      case ASSERTION -> "assertion";
    };
  }

  private static Reason compare(String accepted, String now) {
    if (now == null) {
      return Reason.NO_LONGER_HOLDS;
    }
    if (now.equals(accepted)) {
      return Reason.UNCHANGED;
    }
    return revision(now).equals(revision(accepted)) ? Reason.VALIDITY_CHANGED : Reason.REVISED;
  }

  private static String revision(String fingerprint) {
    return fingerprint.substring(0, fingerprint.indexOf('|'));
  }

  /**
   * The assertion's revision that holds at the snapshot. When none does, the accepted one still names it. Not readable when
   * the memory behind either is forgotten or filtered out.
   */
  private Selected selected(String assertion, String accepted, TemporalSnapshot at, Reader reader) {
    String readable = "(m.forgotten = 0 AND " + reader.memory.apply("m") + ") AS readable";
    return jdbc.sql("SELECT r.id || '|' || s.valid_from || '|' || COALESCE(s.valid_to, '') AS fingerprint, m.content, " + readable
        + " FROM assertion_revisions r JOIN memories m ON m.id = r.memory_id JOIN validity_segments s ON s.revision_id = r.id AND "
        + SqliteTemporalStore.segment("s", at) + " WHERE r.assertion_id = ? LIMIT 1")
      .param(assertion).query((rs, _) -> new Selected(rs.getString(1), rs.getString(2), rs.getBoolean(3))).optional()
      .or(() -> accepted == null ? Optional.empty() : jdbc.sql("SELECT m.content, " + readable
          + " FROM assertion_revisions r JOIN memories m ON m.id = r.memory_id WHERE r.id = ?")
        .param(revision(accepted)).query((rs, _) -> new Selected(null, rs.getString(1), rs.getBoolean(2))).optional())
      .orElse(new Selected(null, "", false));
  }

  /** An assertion is judged by its memory instead, where it is read. */
  private boolean admits(Reader reader, Target target) {
    return target.kind() == Kind.ASSERTION || reader.source.test(sourceOf(target));
  }

  /** The outside source a target belongs to, or null for the person's own code and documents. */
  private String sourceOf(Target target) {
    return switch (target.kind()) {
      case HARVEST_ITEM -> target.container();
      case DOCUMENT_PART -> jdbc.sql("SELECT trust FROM documents WHERE id = ?").param(target.container()).query(String.class)
        .optional().filter("outside"::equals).map(_ -> DocumentIdentity.sourceId(target.container())).orElse(null);
      default -> null;
    };
  }

  private String label(Target target) {
    return switch (target.kind()) {
      case CODE_FILE -> target.item();
      case CODE_SYMBOL -> Symbol.of(target).name + " in " + target.item();
      case HARVEST_ITEM -> jdbc.sql("SELECT harvester_id FROM harvest_sources WHERE id = ?").param(target.container())
        .query(String.class).optional().orElse("source") + " " + target.item();
      case DOCUMENT_PART -> jdbc.sql("""
          SELECT d.title || COALESCE(' · ' || (SELECT p.label FROM document_parts p
            WHERE p.document_id = d.id AND p.locator = ? ORDER BY p.idx LIMIT 1), '') FROM documents d WHERE d.id = ?""")
        .params(target.item(), target.container()).query(String.class).optional().orElse("document");
      case ASSERTION -> target.label();
    };
  }

  private static String excerpt(String content) {
    String line = content.strip().replaceAll("\\s+", " ");
    return line.length() <= LABEL ? line : line.substring(0, LABEL - 1) + "…";
  }

  // ---- finding targets ----

  /** Targets of {@code profile} whose name contains {@code text}, up to {@code limit} of each kind. */
  List<Target> search(String profile, String text, int limit, TemporalSnapshot snapshot, Reader reader) {
    String like = "%" + text.strip().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    List<Target> found = new ArrayList<>();
    found.addAll(jdbc.sql("SELECT m.content, a.id FROM memories m JOIN assertion_revisions r ON r.memory_id = m.id"
        + " JOIN memory_assertions a ON a.id = r.assertion_id JOIN validity_segments s ON s.revision_id = r.id AND "
        + SqliteTemporalStore.segment("s", snapshot) + " WHERE m.profile_id = ? AND m.forgotten = 0 AND m.type <> 'cluster' AND "
        + reader.memory.apply("m") + " AND m.content LIKE ? ESCAPE '\\' ORDER BY m.created_at DESC, m.id LIMIT ?")
      .params(profile, like, limit)
      .query((rs, _) -> new Target(Kind.ASSERTION, rs.getString(2), "", "", excerpt(rs.getString(1)))).list());
    found.addAll(files(profile, "f.repo_rel_path LIKE ?2 ESCAPE '\\'", like, limit));
    found.addAll(jdbc.sql("""
        SELECT f.repository, f.repo_rel_path, s.kind, s.qualified_name, s.signature FROM code_symbols s
        JOIN code_files f ON f.id = s.file_id WHERE s.profile_id = ? AND f.repository IS NOT NULL AND s.kind <> 'module'
          AND s.qualified_name LIKE ? ESCAPE '\\' ORDER BY LENGTH(s.qualified_name), s.qualified_name, f.repo_rel_path LIMIT ?""")
      .params(profile, like, limit).query((rs, _) -> new Target(Kind.CODE_SYMBOL, rs.getString(1), rs.getString(2),
        new Symbol(rs.getString(3), base(rs.getString(4)), Objects.toString(rs.getString(5), "")).json(), null)).list());
    found.addAll(jdbc.sql("""
        SELECT DISTINCT d.id, p.locator FROM documents d JOIN document_parts p ON p.document_id = d.id
        WHERE d.profile_id = ? AND (d.title || ' · ' || p.label) LIKE ? ESCAPE '\\' ORDER BY d.added_at DESC, p.idx LIMIT ?""")
      .params(profile, like, limit).query((rs, _) -> new Target(Kind.DOCUMENT_PART, rs.getString(1), rs.getString(2), "", null)).list());
    found.addAll(jdbc.sql("""
        SELECT i.source_id, i.external_id FROM harvest_items i JOIN harvest_sources s ON s.id = i.source_id
        WHERE s.profile_id = ? AND i.version_hash <> 'pending' AND i.external_id LIKE ? ESCAPE '\\' ORDER BY i.external_id LIMIT ?""")
      .params(profile, like, limit).query((rs, _) -> new Target(Kind.HARVEST_ITEM, rs.getString(1), rs.getString(2), "", null)).list());
    return readable(found, reader);
  }

  /**
   * What {@code memory} itself points at: the document part it cites, the item it was harvested from and indexed files its
   * text names. The first two were written by Java; a name in the text is only a guess, and nothing here links by itself.
   */
  List<Target> suggest(String profile, String memory, int limit, Reader reader) {
    record Source(String content, String payload) {
    }
    Source source = jdbc.sql("SELECT content, payload FROM memories WHERE id = ? AND profile_id = ? AND forgotten = 0 AND "
        + reader.memory.apply("memories"))
      .params(memory, profile).query((rs, _) -> new Source(rs.getString(1), rs.getString(2))).optional()
      .orElseThrow(() -> NotFoundException.memory(memory));
    List<Target> found = new ArrayList<>();
    MemoryCitations.parse(source.payload).filter(citation -> citation.label() != null).ifPresent(citation -> found.addAll(jdbc.sql(
        "SELECT p.locator FROM document_parts p JOIN documents d ON d.id = p.document_id WHERE d.id = ? AND d.profile_id = ? AND p.label = ? LIMIT 1")
      .params(citation.documentId(), profile, citation.label())
      .query((rs, _) -> new Target(Kind.DOCUMENT_PART, citation.documentId(), rs.getString(1), "", null)).list()));
    MemoryOrigins.parse(source.payload).ifPresent(origin -> found.addAll(jdbc.sql("""
        SELECT i.source_id, i.external_id FROM harvest_items i JOIN harvest_sources s ON s.id = i.source_id
        WHERE s.profile_id = ? AND i.version_hash <> 'pending' AND i.source_id = ? AND i.external_id = ?""")
      .params(profile, origin.sourceId(), origin.externalId())
      .query((rs, _) -> new Target(Kind.HARVEST_ITEM, rs.getString(1), rs.getString(2), "", null)).list()));
    PATH_MENTION.matcher(source.content).results().map(match -> match.group()).distinct().limit(20).forEach(path -> found.addAll(
      files(profile, "(f.repo_rel_path = ?2 OR SUBSTR(f.repo_rel_path, -LENGTH(?2) - 1) = '/' || ?2)", path, limit)));
    return readable(found, reader).stream().distinct().limit(limit).toList();
  }

  private List<Target> files(String profile, String matching, String value, int limit) {
    return jdbc.sql("SELECT f.repository, f.repo_rel_path FROM code_files f WHERE f.profile_id = ?1 AND f.repository IS NOT NULL AND "
        + matching + " ORDER BY LENGTH(f.repo_rel_path), f.repo_rel_path LIMIT ?3")
      .params(profile, value, limit).query((rs, _) -> new Target(Kind.CODE_FILE, rs.getString(1), rs.getString(2), "", null)).list();
  }

  private List<Target> readable(List<Target> targets, Reader reader) {
    return targets.stream().filter(target -> admits(reader, target)).map(target -> target.labelled(label(target))).toList();
  }

  // ---- suggesting links across a space ----

  List<MemoryStore.DependencyCandidate> candidates(String profile, long before, int limit) {
    // One revision per memory: a fact stated twice has two that hold.
    return jdbc.sql("""
        SELECT m.id, r.id, m.content, MAX(r.rowid) AS position
        FROM memories m CROSS JOIN assertion_revisions r ON r.memory_id = m.id
        CROSS JOIN validity_segments s ON s.revision_id = r.id AND %s
        WHERE m.profile_id = ? AND m.forgotten = 0 AND m.type IN ('fact','instruction','event') AND m.origin_source_id IS NULL
          AND COALESCE(m.topic_key, '') NOT LIKE 'code:%%' AND COALESCE(m.topic_key, '') NOT LIKE 'trace:%%'
          AND COALESCE(json_extract(m.payload, '$.source'), '') NOT IN ('trace', 'code')
        GROUP BY m.id HAVING position < ? ORDER BY position DESC LIMIT ?
        """.formatted(SqliteTemporalStore.segment("s", latest(Instant.now()))))
      .params(profile, before, limit).query((rs, _) -> new MemoryStore.DependencyCandidate(rs.getString(1), rs.getString(2),
        rs.getString(3), rs.getLong(4))).list();
  }

  /** Leaves out files that the last complete scan of their checkout did not read; their rows stay behind. */
  MemoryStore.DependencyIndex index(String profile) {
    String read = " FROM code_files f LEFT JOIN code_checkouts c ON c.profile_id = f.profile_id AND c.repository = f.repository %s"
      + " WHERE f.profile_id = ? AND f.repository IS NOT NULL AND (c.scanned_at IS NULL OR f.checked_at >= c.scanned_at)";
    return new MemoryStore.DependencyIndex(
      jdbc.sql("SELECT f.repository, f.repo_rel_path" + read.formatted("")).param(profile)
        .query((rs, _) -> new Target(Kind.CODE_FILE, rs.getString(1), rs.getString(2), "", null)).list(),
      jdbc.sql("SELECT f.repository, f.repo_rel_path, s.kind, s.qualified_name, s.signature"
          + read.formatted("JOIN code_symbols s ON s.file_id = f.id AND s.kind <> 'module'")).param(profile)
        .query((rs, _) -> {
          String name = base(rs.getString(4));
          return new Target(Kind.CODE_SYMBOL, rs.getString(1), rs.getString(2),
            new Symbol(rs.getString(3), name, Objects.toString(rs.getString(5), "")).json(), withoutParameters(name));
        }).list());
  }

  /** A decision holds for the memory: restating it adds a revision, while correcting it makes another memory. */
  List<Dependency.Suggestion> undecided(String profile, MemoryStore.DependencyCandidate memory, List<Target> targets) {
    if (targets.isEmpty()) {
      return List.of();
    }
    Set<String> decided = Set.copyOf(jdbc.sql("""
        SELECT x.target_id FROM assertion_revisions r JOIN dependency_dismissals x ON x.revision_id = r.id WHERE r.memory_id = ?1
        UNION SELECT v.target_id FROM assertion_revisions r JOIN dependencies d ON d.revision_id = r.id
          JOIN dependency_versions v ON v.dependency_id = d.id WHERE r.memory_id = ?1""")
      .param(memory.memoryId()).query(String.class).list());
    return targets.stream().filter(target -> !decided.contains(targetId(profile, target)))
      .flatMap(target -> fingerprint(profile, target).map(fingerprint -> new Dependency.Suggestion(memory.memoryId(),
        memory.revisionId(), memory.content(), target.labelled(label(target)), fingerprint)).stream()).toList();
  }

  /** Empty when there is nothing a person could accept. */
  private Optional<String> fingerprint(String profile, Target target) {
    return Optional.ofNullable(now(profile, target)).filter(seen -> seen.status == Status.PRESENT).map(Seen::fingerprint);
  }

  // ---- a person's actions; each must run inside a write transaction that already holds the writer lock ----

  Dependency.Attached attach(String profile, String memory, String revision, Target target) {
    requireCurrent(profile, memory, revision);
    refuseSelf(revision, target);
    String targetId = targetId(profile, target);
    Optional<Dependency> linked = all(profile, latest(Instant.now()), Reader.ALL).stream()
      .filter(d -> d.claim().revisionId().equals(revision) && targetId(profile, d.target()).equals(targetId)).findFirst();
    if (linked.isPresent()) {
      return new Dependency.Attached(linked.get(), false);
    }
    Stamp stamp = new Stamp();
    String accepted = accept(profile, target, stamp);
    String id = UUID.randomUUID().toString();
    jdbc.sql("INSERT INTO dependencies(id, profile_id, revision_id, opened_sequence) VALUES (?, ?, ?, ?)")
      .params(id, profile, revision, stamp.get().sequence()).update();
    version(id, Action.ATTACH, targetId, accepted, stamp);
    return new Dependency.Attached(find(profile, id, stamp).orElseThrow(), true);
  }

  List<Dependency.Outcome> attachAll(String profile, List<Dependency.Request> requests) {
    return requests.stream().map(request -> attach(profile, request)).toList();
  }

  private Dependency.Outcome attach(String profile, Dependency.Request request) {
    Optional<String> memory = memoryOf(profile, request.revisionId());
    if (memory.isEmpty() || !fingerprint(profile, request.target()).equals(Optional.of(request.fingerprint()))) {
      return Dependency.Outcome.STALE;
    }
    try {
      return attach(profile, memory.get(), request.revisionId(), request.target()).created() ? Dependency.Outcome.LINKED
        : Dependency.Outcome.EXISTS;
    } catch (ConflictException e) {
      // Refused before anything was written: the revision no longer holds.
      return Dependency.Outcome.STALE;
    }
  }

  void dismiss(String profile, List<Dependency.Request> requests) {
    requests.stream().filter(request -> memoryOf(profile, request.revisionId()).isPresent()).forEach(request ->
      jdbc.sql("INSERT OR IGNORE INTO dependency_dismissals(revision_id, target_id, profile_id) VALUES (?, ?, ?)")
        .params(request.revisionId(), targetId(profile, request.target()), profile).update());
  }

  private Optional<String> memoryOf(String profile, String revision) {
    return jdbc.sql("SELECT m.id FROM assertion_revisions r JOIN memories m ON m.id = r.memory_id WHERE r.id = ? AND m.profile_id = ?"
      + " AND m.forgotten = 0").params(revision, profile).query(String.class).optional();
  }

  /** Empty after a detach. */
  Optional<Dependency> review(String profile, String id, Action action, String expectedVersion, String expectedObservation,
                              Target replacement) {
    if (jdbc.sql("SELECT COUNT(*) FROM dependencies WHERE id = ? AND profile_id = ?").params(id, profile).query(Integer.class).single() == 0) {
      throw NotFoundException.dependency(id);
    }
    Dependency current = all(profile, latest(Instant.now()), Reader.ALL).stream().filter(d -> d.id().equals(id)).findFirst()
      .filter(d -> d.versionId().equals(expectedVersion) && d.observationId().equals(expectedObservation))
      .orElseThrow(() -> new ConflictException("The dependency or what it points to changed; read it again before retrying"));
    Stamp stamp = new Stamp();
    Target target = action == Action.RELINK ? replacement : current.target();
    String accepted;
    if (action == Action.DETACH) {
      accepted = "";
    } else {
      refuseSelf(current.claim().revisionId(), target);
      String wanted = targetId(profile, target);
      if (all(profile, latest(Instant.now()), Reader.ALL).stream().anyMatch(d -> !d.id().equals(id)
        && d.claim().revisionId().equals(current.claim().revisionId()) && targetId(profile, d.target()).equals(wanted))) {
        throw new ConflictException("The memory already depends on that");
      }
      accepted = accept(profile, target, stamp);
    }
    jdbc.sql("UPDATE dependency_versions SET recorded_to = ?, to_sequence = ? WHERE dependency_id = ? AND to_sequence IS NULL")
      .params(timestamp(stamp.get().at()), stamp.get().sequence(), id).update();
    version(id, action, targetId(profile, target), accepted, stamp);
    return find(profile, id, stamp);
  }

  private void version(String dependency, Action action, String target, String accepted, Stamp stamp) {
    jdbc.sql("INSERT INTO dependency_versions(id, dependency_id, action, target_id, accepted, author, recorded_from, from_sequence)"
        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)")
      .params(UUID.randomUUID().toString(), dependency, action.wire(), target, accepted, AUTHOR, timestamp(stamp.get().at()),
        stamp.get().sequence()).update();
  }

  private Optional<Dependency> find(String profile, String id, Stamp stamp) {
    // The clock may trail a transaction stamp by a tick, so read back no earlier than the write.
    Instant now = Instant.now();
    return all(profile, latest(now.isBefore(stamp.get().at()) ? stamp.get().at() : now), Reader.ALL).stream()
      .filter(d -> d.id().equals(id)).findFirst();
  }

  private void requireCurrent(String profile, String memory, String revision) {
    String type = jdbc.sql("SELECT type FROM memories WHERE id = ? AND profile_id = ? AND forgotten = 0").params(memory, profile)
      .query(String.class).optional().orElseThrow(() -> NotFoundException.memory(memory));
    if (type.equals("cluster")) {
      throw new IllegalArgumentException("A generated synthesis cannot have dependencies; use the memories behind it");
    }
    if (!jdbc.sql("SELECT EXISTS (SELECT 1 FROM assertion_revisions r JOIN validity_segments s ON s.revision_id = r.id AND "
        + SqliteTemporalStore.segment("s", latest(Instant.now())) + " WHERE r.id = ? AND r.memory_id = ?)")
      .params(revision, memory).query(Boolean.class).single()) {
      throw new ConflictException("The memory changed; read it again before linking it");
    }
  }

  private void refuseSelf(String revision, Target target) {
    if (target.kind() == Kind.ASSERTION && jdbc.sql("SELECT EXISTS (SELECT 1 FROM assertion_revisions WHERE id = ? AND assertion_id = ?)")
      .params(revision, target.container()).query(Boolean.class).single()) {
      throw new IllegalArgumentException("A memory cannot depend on itself");
    }
  }

  private static String targetId(String profile, Target target) {
    return Hash.hash128(String.join("\0", profile, "dependency", target.kind().wire(), target.container(), target.item(), target.detail()));
  }

  /** The fingerprint a person accepts by acting now. The target must exist in this profile and be readable as it stands. */
  private String accept(String profile, Target target, Stamp stamp) {
    if (target.kind() == Kind.ASSERTION) {
      if (!jdbc.sql("SELECT EXISTS (SELECT 1 FROM memory_assertions a JOIN assertion_revisions r ON r.assertion_id = a.id"
          + " JOIN memories m ON m.id = r.memory_id WHERE a.id = ? AND a.profile_id = ? AND m.forgotten = 0 AND m.type <> 'cluster')")
        .params(target.container(), profile).query(Boolean.class).single()) {
        throw unknownTarget();
      }
      String fingerprint = selected(target.container(), null, latest(Instant.now()), Reader.ALL).fingerprint;
      if (fingerprint == null) {
        throw new ConflictException("That memory does not hold now, so it cannot be accepted");
      }
      save(profile, target);
      return fingerprint;
    }
    String id = targetId(profile, target);
    Seen seen = now(profile, target);
    if (seen == null) {
      throw unknownTarget();
    }
    if (seen.status != Status.PRESENT) {
      throw new ConflictException("There is nothing to accept: its content is gone or could not be read. Relink or detach it instead");
    }
    save(profile, target);
    if (tracked("t.id = ?", id).isEmpty()) {
      observe(id, seen, stamp, confirmedAt(target));
    }
    return seen.fingerprint;
  }

  /**
   * What a target holds now, or null when nothing is there. While it is tracked, its last observation is newer than the
   * index: a scan leaves a deleted file's rows behind.
   */
  private Seen now(String profile, Target target) {
    String id = targetId(profile, target);
    return tracked("t.id = ?", id).isEmpty() ? look(profile, target) : observed(id).orElseGet(() -> look(profile, target));
  }

  /** When the content the daemon holds was last known to be the current one. Linking to it does not look again. */
  private Instant confirmedAt(Target target) {
    String sql = switch (target.kind()) {
      case CODE_FILE, CODE_SYMBOL -> "SELECT checked_at FROM code_files WHERE repository = ? AND repo_rel_path = ?";
      case HARVEST_ITEM -> "SELECT COALESCE(i.checked_at, s.created_at) FROM harvest_items i JOIN harvest_sources s ON s.id = i.source_id"
        + " WHERE i.source_id = ? AND i.external_id = ?";
      case DOCUMENT_PART -> "SELECT COALESCE(finished_at, added_at) FROM documents WHERE id = ? AND ? <> ''";
      case ASSERTION -> throw new IllegalStateException("an assertion is read, not observed");
    };
    return SqliteTemporalStore.instant(jdbc.sql(sql).params(target.container(), target.item()).query(String.class).list().getFirst());
  }

  private static NotFoundException unknownTarget() {
    return new NotFoundException("Nothing to depend on was found there");
  }

  private void save(String profile, Target target) {
    jdbc.sql("INSERT INTO dependency_targets(id, profile_id, kind, container, item, detail) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(id) DO NOTHING")
      .params(targetId(profile, target), profile, target.kind().wire(), target.container(), target.item(), target.detail()).update();
  }

  // ---- observing ----

  private List<Tracked> tracked(String where, Object... params) {
    return jdbc.sql("SELECT t.* FROM dependency_targets t WHERE " + where + " AND EXISTS (SELECT 1 FROM dependency_versions v"
        + " WHERE v.target_id = t.id AND v.to_sequence IS NULL AND v.action <> 'detach')")
      .params(List.of(params)).query((rs, _) -> new Tracked(rs.getString("id"), rs.getString("profile_id"), target(rs))).list();
  }

  private Optional<Seen> observed(String target) {
    return jdbc.sql("SELECT status, fingerprint, moved_to FROM dependency_observations WHERE target_id = ? AND to_sequence IS NULL")
      .param(target).query((rs, _) -> new Seen(Status.valueOf(rs.getString(1).toUpperCase(Locale.ROOT)), rs.getString(2),
        rs.getString(3))).optional();
  }

  private void observe(String target, Seen seen, Stamp stamp) {
    observe(target, seen, stamp, null);
  }

  /** {@code confirmed} is when the target was looked at, or null for now. */
  private void observe(String target, Seen seen, Stamp stamp, Instant confirmed) {
    if (observed(target).filter(seen::equals).isPresent()) {
      jdbc.sql("UPDATE dependency_observations SET checked_at = ? WHERE target_id = ? AND to_sequence IS NULL")
        .params(timestamp(confirmed == null ? Instant.now() : confirmed), target).update();
      return;
    }
    String at = timestamp(stamp.get().at());
    jdbc.sql("UPDATE dependency_observations SET recorded_to = ?, to_sequence = ? WHERE target_id = ? AND to_sequence IS NULL")
      .params(at, stamp.get().sequence(), target).update();
    jdbc.sql("INSERT INTO dependency_observations(id, target_id, status, fingerprint, moved_to, checked_at, recorded_from, from_sequence)"
        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)")
      .params(UUID.randomUUID().toString(), target, seen.status.wire(), seen.fingerprint, seen.movedTo, confirmed == null ? at : timestamp(confirmed), at,
        stamp.get().sequence()).update();
  }

  /** What the daemon's own rows say about a target now, or null when they hold nothing there. */
  private Seen look(String profile, Target target) {
    return switch (target.kind()) {
      case CODE_FILE, CODE_SYMBOL -> lookAtCode(profile, target);
      case HARVEST_ITEM -> jdbc.sql("SELECT i.version_hash FROM harvest_items i JOIN harvest_sources s ON s.id = i.source_id"
          + " WHERE i.source_id = ? AND i.external_id = ? AND s.profile_id = ? AND i.version_hash <> 'pending'")
        .params(target.container(), target.item(), profile).query(String.class).optional()
        .map(hash -> new Seen(Status.PRESENT, hash, null)).orElse(null);
      case DOCUMENT_PART -> {
        List<String> texts = jdbc.sql("SELECT p.text FROM document_parts p JOIN documents d ON d.id = p.document_id"
            + " WHERE d.id = ? AND d.profile_id = ? AND p.locator = ? ORDER BY p.idx")
          .params(target.container(), profile, target.item()).query(String.class).list();
        yield texts.isEmpty() ? null : new Seen(Status.PRESENT, Hash.hash128(String.join("\0", texts)), null);
      }
      case ASSERTION -> null;
    };
  }

  /** A symbol's identity inside its file: an overload is told apart by its signature, never by its place. */
  private record Symbol(String kind, String name, String signature) {
    private static Symbol of(Target target) {
      try {
        String[] parts = JSON.readValue(target.detail(), String[].class);
        return new Symbol(parts[0], parts[1], parts[2]);
      } catch (RuntimeException e) {
        throw new IllegalArgumentException("invalid dependency target");
      }
    }

    private String json() {
      return JSON.writeValueAsString(List.of(kind, name, signature));
    }
  }

  private static String base(String qualifiedName) {
    return ORDINAL.matcher(qualifiedName).replaceFirst("");
  }

  private static String withoutParameters(String name) {
    return PARAMETER_COUNT.matcher(name).replaceFirst("");
  }

  private Seen lookAtCode(String profile, Target target) {
    record Row(String id, String hash, boolean complete) {
    }
    Row file = jdbc.sql("SELECT id, content_hash, symbols_complete FROM code_files WHERE profile_id = ? AND repository = ? AND repo_rel_path = ?")
      .params(profile, target.container(), target.item())
      .query((rs, _) -> new Row(rs.getString(1), rs.getString(2), rs.getBoolean(3))).optional()
      .orElse(null);
    if (file == null) {
      return null;
    }
    if (target.kind() == Kind.CODE_FILE) {
      return new Seen(Status.PRESENT, "file:" + file.hash, null);
    }
    record Found(String name, String signature, String body) {
    }
    Symbol wanted = Symbol.of(target);
    List<Found> symbols = jdbc.sql("SELECT kind, qualified_name, signature, body_hash FROM code_symbols WHERE profile_id = ? AND file_id = ?")
      .params(profile, file.id).query((rs, _) -> Map.entry(rs.getString(1),
        new Found(base(rs.getString(2)), Objects.toString(rs.getString(3), ""), rs.getString(4)))).list().stream()
      .filter(symbol -> symbol.getKey().equals(wanted.kind)).map(Map.Entry::getValue).toList();
    List<Found> matches = symbols.stream().filter(s -> s.name.equals(wanted.name) && s.signature.equals(wanted.signature)).toList();
    if (matches.isEmpty() && !file.complete) {
      // A syntax error may have hidden it, so neither its absence nor an overload of the same name says anything.
      return Seen.of(Status.UNREADABLE);
    }
    if (matches.isEmpty()) {
      // The same name with another signature: changed when there is one, unclear when an overload could be any of them.
      String name = withoutParameters(wanted.name);
      matches = symbols.stream().filter(s -> withoutParameters(s.name).equals(name)).toList();
    }
    if (matches.isEmpty()) {
      boolean parsed = jdbc.sql("SELECT EXISTS (SELECT 1 FROM code_symbols WHERE profile_id = ? AND file_id = ?)")
        .params(profile, file.id).query(Boolean.class).single();
      return Seen.of(parsed ? Status.NOT_FOUND : Status.UNREADABLE);
    }
    if (matches.size() > 1) {
      return Seen.of(Status.AMBIGUOUS);
    }
    Found match = matches.getFirst();
    return new Seen(Status.PRESENT, match.body == null ? "file:" + file.hash
      : "symbol:" + Hash.hash128(String.join("\0", match.name, match.signature, match.body)), null);
  }

  /** The file at {@code path} was just read, whether or not it changed. */
  void fileRead(String profile, String repository, String path) {
    Stamp stamp = new Stamp();
    for (Tracked tracked : tracked("t.container = ? AND t.item = ? AND t.profile_id = ? AND t.kind IN ('code_file','code_symbol')",
      repository, path, profile)) {
      observe(tracked.id, Objects.requireNonNullElseGet(look(profile, tracked.target), () -> Seen.of(Status.UNREADABLE)), stamp);
    }
  }

  /**
   * A whole checkout was scanned. {@code read} holds the paths it indexed; {@code gone} confirms that a path does not exist.
   * Anything else that was not read is only unknown: skipped, ignored, too large or failed.
   */
  void repositoryScanned(String profile, String repository, Set<String> read, Predicate<String> gone) {
    Stamp stamp = new Stamp();
    for (Tracked tracked : tracked("t.container = ? AND t.profile_id = ? AND t.kind IN ('code_file','code_symbol')", repository, profile)) {
      if (!read.contains(tracked.target.item())) {
        observe(tracked.id, gone.test(tracked.target.item()) ? movedOrMissing(profile, tracked.target, read)
          : Seen.of(Status.UNREADABLE), stamp);
      }
    }
  }

  /** A file with the very same content elsewhere in the scan is a likely new place. Several make it ambiguous. */
  private Seen movedOrMissing(String profile, Target target, Set<String> read) {
    List<String> same = jdbc.sql("""
        SELECT other.repo_rel_path FROM code_files old JOIN code_files other ON other.profile_id = old.profile_id
          AND other.repository = old.repository AND other.content_hash = old.content_hash AND other.id <> old.id
        WHERE old.profile_id = ? AND old.repository = ? AND old.repo_rel_path = ?""")
      .params(profile, target.container(), target.item()).query(String.class).list().stream().filter(read::contains).toList();
    if (same.size() != 1) {
      return Seen.of(same.isEmpty() ? Status.MISSING : Status.AMBIGUOUS);
    }
    Seen there = look(profile, new Target(target.kind(), target.container(), same.getFirst(), target.detail(), null));
    return new Seen(Status.MOVED, null, there != null && there.status == Status.PRESENT ? same.getFirst() : null);
  }

  /** The item's accepted content is {@code fingerprint}, or the source confirmed that it is gone (null). */
  public void itemSeen(String source, String externalId, String fingerprint) {
    observeAll("t.container = ? AND t.item = ? AND t.kind = 'harvest_item'", _ -> fingerprint == null ? Seen.of(Status.MISSING)
      : new Seen(Status.PRESENT, fingerprint, null), source, externalId);
  }

  /** The document was read to its end, so a part that is not there now is gone. */
  public void documentRead(String document) {
    observeAll("t.container = ? AND t.kind = 'document_part'", tracked ->
      Objects.requireNonNullElseGet(look(tracked.profileId, tracked.target), () -> Seen.of(Status.MISSING)), document);
  }

  private void observeAll(String where, Function<Tracked, Seen> seen, Object... params) {
    Stamp stamp = new Stamp();
    tracked(where, params).forEach(tracked -> observe(tracked.id, seen.apply(tracked), stamp));
  }

  // ---- removing ----

  /** A removed source or document takes its locators and every observation with it, from past views too. */
  public void purge(String container) {
    purgeTargets(jdbc.sql("SELECT id FROM dependency_targets WHERE container = ? AND kind IN ('harvest_item','document_part')")
      .param(container).query(String.class).list());
  }

  /** Forgetting a memory removes the links it had and those that rested on any wording of its assertions. */
  void forget(String memory) {
    jdbc.sql("DELETE FROM dependency_dismissals WHERE revision_id IN (SELECT id FROM assertion_revisions WHERE memory_id = ?)")
      .param(memory).update();
    delete(jdbc.sql("SELECT d.id FROM dependencies d JOIN assertion_revisions r ON r.id = d.revision_id WHERE r.memory_id = ?")
      .param(memory).query(String.class).list());
    purgeTargets(jdbc.sql("SELECT t.id FROM dependency_targets t WHERE t.kind = 'assertion' AND t.container IN"
      + " (SELECT assertion_id FROM assertion_revisions WHERE memory_id = ?)").param(memory).query(String.class).list());
  }

  void deleteProfile(String profile) {
    jdbc.sql("DELETE FROM dependency_dismissals WHERE profile_id = ?").param(profile).update();
    delete(jdbc.sql("SELECT id FROM dependencies WHERE profile_id = ?").param(profile).query(String.class).list());
  }

  private void purgeTargets(List<String> targets) {
    if (targets.isEmpty()) {
      return;
    }
    String ids = JSON.writeValueAsString(targets);
    jdbc.sql("DELETE FROM dependency_versions WHERE target_id IN (SELECT value FROM json_each(?))").param(ids).update();
    // A link relinked elsewhere before keeps its current version; one without any has nothing left to say.
    delete(jdbc.sql("SELECT d.id FROM dependencies d WHERE NOT EXISTS (SELECT 1 FROM dependency_versions v"
      + " WHERE v.dependency_id = d.id AND v.to_sequence IS NULL)").query(String.class).list());
    dropUnusedTargets();
  }

  private void delete(List<String> dependencies) {
    if (dependencies.isEmpty()) {
      return;
    }
    String ids = JSON.writeValueAsString(dependencies);
    jdbc.sql("DELETE FROM dependency_versions WHERE dependency_id IN (SELECT value FROM json_each(?))").param(ids).update();
    jdbc.sql("DELETE FROM dependencies WHERE id IN (SELECT value FROM json_each(?))").param(ids).update();
    dropUnusedTargets();
  }

  private void dropUnusedTargets() {
    String orphans = "(SELECT t.id FROM dependency_targets t WHERE NOT EXISTS (SELECT 1 FROM dependency_versions v WHERE v.target_id = t.id))";
    jdbc.sql("DELETE FROM dependency_observations WHERE target_id IN " + orphans).update();
    jdbc.sql("DELETE FROM dependency_targets WHERE id IN " + orphans).update();
  }
}
