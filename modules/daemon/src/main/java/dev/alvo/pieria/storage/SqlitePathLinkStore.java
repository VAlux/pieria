package dev.alvo.pieria.storage;

import dev.alvo.pieria.domain.error.ConflictException;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.freshness.FolderLink;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.tools.RepoPath;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static dev.alvo.pieria.domain.temporal.TemporalSnapshot.timestamp;

/**
 * SQL for what a person tied to places in the code: the folder links it owns, and the file and symbol dependencies of
 * {@link SqliteDependencyStore}, which it only reads. A path is matched as text and nothing is opened.
 */
final class SqlitePathLinkStore {

  private static final ObjectMapper JSON = new ObjectMapper();
  /** The row {@code f}'s revision {@code r} holds, and its memory {@code m} may be read. */
  private static final String LINKS = " FROM folder_links f JOIN assertion_revisions r ON r.id = f.revision_id"
    + " JOIN memories m ON m.id = r.memory_id AND m.forgotten = 0 AND %s WHERE %s"
    + " AND EXISTS (SELECT 1 FROM validity_segments s WHERE s.revision_id = r.id AND %s) AND ";

  private final JdbcClient jdbc;

  SqlitePathLinkStore(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  private static FolderLink link(ResultSet rs, int row) throws SQLException {
    return new FolderLink(rs.getString("id"), rs.getString("memory_id"), rs.getString("revision_id"), rs.getString("repository"),
      rs.getString("path"), SqliteTemporalStore.instant(rs.getString("recorded_from")));
  }

  private static String links(TemporalSnapshot at, UnaryOperator<String> reader) {
    return LINKS.formatted(reader.apply("m"), SqliteTemporalStore.known("f", at), SqliteTemporalStore.segment("s", at));
  }

  /**
   * The memories of {@code profile} tied to {@code paths}, each once and at its nearest place: a file or a symbol in it
   * first, then the deepest folder. The newest link wins a tie. {@code repository} null reads every checkout, and matches in
   * more than one are refused, because the same path in two of them is two files.
   */
  List<MemoryStore.PathMatch> matching(String profile, String repository, Collection<String> paths, TemporalSnapshot at,
                                       UnaryOperator<String> reader, int limit) {
    record Row(String memory, String repository, int depth) {
    }
    TreeSet<String> folders = new TreeSet<>();
    paths.forEach(path -> folders.addAll(RepoPath.folders(path)));
    // A folder named by the caller counts as its own place: people ask about folders too.
    folders.addAll(paths);
    // The index on targets starts with the checkout, so the lookup names it rather than testing for null inside the query.
    String in = repository == null ? "IS NOT NULL" : "= ?4";
    List<Object> params = new ArrayList<>(List.of(profile, JSON.writeValueAsString(paths), JSON.writeValueAsString(folders)));
    if (repository != null) params.add(repository);
    List<Row> rows = jdbc.sql("""
        SELECT memory_id, repository, depth FROM (
          SELECT m.id AS memory_id, t.container AS repository, %d AS depth, v.from_sequence AS linked
          FROM dependency_targets t
          CROSS JOIN dependency_versions v ON v.target_id = t.id AND v.action <> 'detach' AND %s
          CROSS JOIN dependencies d ON d.id = v.dependency_id
          CROSS JOIN assertion_revisions r ON r.id = d.revision_id
          CROSS JOIN memories m ON m.id = r.memory_id AND m.forgotten = 0 AND %s
          WHERE t.profile_id = ?1 AND t.kind IN ('code_file','code_symbol') AND t.item IN (SELECT value FROM json_each(?2))
            AND t.container %s AND EXISTS (SELECT 1 FROM validity_segments s WHERE s.revision_id = r.id AND %s)
          UNION ALL
          SELECT m.id, f.repository, LENGTH(f.path) - LENGTH(REPLACE(f.path, '/', '')) + 1, f.from_sequence %s
            f.profile_id = ?1 AND f.path IN (SELECT value FROM json_each(?3)) AND f.repository %s
        ) ORDER BY depth DESC, linked DESC, memory_id
        """.formatted(MemoryStore.PathMatch.FILE, SqliteTemporalStore.known("v", at), reader.apply("m"),
          in, SqliteTemporalStore.segment("s", at), links(at, reader), in))
      .params(params)
      .query((rs, _) -> new Row(rs.getString(1), rs.getString(2), rs.getInt(3))).list();
    List<String> repositories = rows.stream().map(Row::repository).distinct().sorted().toList();
    if (repositories.size() > 1) {
      throw new IllegalArgumentException("These paths exist in several checkouts. Name one with repositoryId: "
        + String.join(", ", repositories));
    }
    var seen = new TreeSet<String>();
    return rows.stream().filter(row -> seen.add(row.memory)).limit(limit)
      .map(row -> new MemoryStore.PathMatch(row.memory, row.depth)).toList();
  }

  List<FolderLink> ofMemory(String profile, String memory, TemporalSnapshot at, UnaryOperator<String> reader) {
    return jdbc.sql("SELECT f.*, m.id AS memory_id" + links(at, reader) + "f.profile_id = ? AND m.id = ? ORDER BY f.path, f.repository")
      .params(profile, memory).query(SqlitePathLinkStore::link).list();
  }

  /** Must run inside a write transaction that already holds the writer lock. */
  FolderLink.Attached attach(String profile, String memory, String revision, String repository, String path) {
    new SqliteDependencyStore(jdbc).requireCurrent(profile, memory, revision);
    String place = repository(profile, repository, path);
    var find = jdbc.sql("SELECT f.*, r.memory_id FROM folder_links f JOIN assertion_revisions r ON r.id = f.revision_id"
      + " WHERE f.revision_id = ? AND f.repository = ? AND f.path = ? AND f.to_sequence IS NULL").params(revision, place, path);
    FolderLink linked = find.query(SqlitePathLinkStore::link).optional().orElse(null);
    if (linked != null) {
      return new FolderLink.Attached(linked, false);
    }
    var tx = new SqliteTemporalStore(jdbc).transaction();
    String id = UUID.randomUUID().toString();
    jdbc.sql("INSERT INTO folder_links(id, profile_id, revision_id, repository, path, recorded_from, from_sequence) VALUES (?, ?, ?, ?, ?, ?, ?)")
      .params(id, profile, revision, place, path, timestamp(tx.at()), tx.sequence()).update();
    return new FolderLink.Attached(new FolderLink(id, memory, revision, place, path, tx.at()), true);
  }

  /** The checkout that holds the folder. An indexed file must lie under it, so a typo is not stored as a link that never matches. */
  private String repository(String profile, String wanted, String path) {
    List<String> found = jdbc.sql("SELECT DISTINCT repository FROM code_files WHERE profile_id = ?1 AND repository IS NOT NULL"
        + " AND SUBSTR(repo_rel_path, 1, LENGTH(?2) + 1) = ?2 || '/' ORDER BY repository")
      .params(profile, path).query(String.class).list();
    if (found.isEmpty()) {
      throw new NotFoundException("No indexed file lies under that folder");
    }
    if (wanted == null) {
      if (found.size() > 1) {
        throw new ConflictException("Several checkouts hold that folder. Name one with repositoryId: " + String.join(", ", found));
      }
      return found.getFirst();
    }
    // One row stands for a path in the index, so a folder shared by two checkouts may be listed under the other one.
    if (!found.contains(wanted) && !jdbc.sql("SELECT EXISTS (SELECT 1 FROM code_checkouts WHERE profile_id = ? AND repository = ?)")
      .params(profile, wanted).query(Boolean.class).single()) {
      throw new NotFoundException("Unknown repository " + wanted);
    }
    return wanted;
  }

  /** Must run inside a write transaction that already holds the writer lock. */
  void detach(String profile, String id) {
    if (jdbc.sql("SELECT COUNT(*) FROM folder_links WHERE id = ? AND profile_id = ? AND to_sequence IS NULL").params(id, profile)
      .query(Integer.class).single() == 0) {
      throw new NotFoundException("Unknown folder link " + id);
    }
    var tx = new SqliteTemporalStore(jdbc).transaction();
    jdbc.sql("UPDATE folder_links SET recorded_to = ?, to_sequence = ? WHERE id = ?").params(timestamp(tx.at()), tx.sequence(), id).update();
  }

  void forget(String memory) {
    jdbc.sql("DELETE FROM folder_links WHERE revision_id IN (SELECT id FROM assertion_revisions WHERE memory_id = ?)").param(memory).update();
  }

  void deleteProfile(String profile) {
    jdbc.sql("DELETE FROM folder_links WHERE profile_id = ?").param(profile).update();
  }
}
