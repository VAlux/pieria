package dev.alvo.pieria.documents;

import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.domain.source.SourceObservation;
import dev.alvo.pieria.storage.SqliteDependencyStore;
import dev.alvo.pieria.storage.SqliteSourceChangeStore;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** Embedded SQLite backend for {@link DocumentStore}, against the V13 schema. */
@Repository
public class SqliteDocumentStore implements DocumentStore {

  private static final TypeReference<Map<String, Object>> LOCATOR = new TypeReference<>() {
  };

  private final JdbcClient jdbc;
  private final ObjectMapper json = new ObjectMapper();
  private final TransactionTemplate tx;

  /** Multi-statement writes run in a programmatic transaction, so they do not depend on a Spring proxy. */
  public SqliteDocumentStore(JdbcClient jdbc, PlatformTransactionManager txManager) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txManager);
  }

  private static String time(Instant value) {
    return value == null ? null : TemporalSnapshot.timestamp(value);
  }

  private static Instant instant(String value) {
    return value == null ? null : Instant.parse(value);
  }

  private static String wire(Enum<?> value) {
    return value.name().toLowerCase(Locale.ROOT);
  }

  private static <E extends Enum<E>> E parse(Class<E> type, String value) {
    return Enum.valueOf(type, value.toUpperCase(Locale.ROOT));
  }

  private static Long nullableLong(ResultSet rs, String column) throws SQLException {
    long value = rs.getLong(column);
    return rs.wasNull() ? null : value;
  }

  private static Document map(ResultSet rs) throws SQLException {
    return new Document(rs.getString("id"), rs.getString("profile_id"), parse(DocumentSource.class, rs.getString("source")),
      rs.getString("format"), rs.getString("title"), rs.getString("file_name"), rs.getString("url"),
      rs.getString("media_type"), nullableLong(rs, "byte_size"), rs.getString("sha256"),
      parse(DocumentTrust.class, rs.getString("trust")), rs.getString("session_id"), instant(rs.getString("document_date")),
      parse(DocumentStatus.class, rs.getString("status")), rs.getString("error"), rs.getInt("part_count"),
      rs.getInt("memory_count"), rs.getString("task_id"), instant(rs.getString("added_at")),
      instant(rs.getString("finished_at")), rs.getInt("synthesis") != 0);
  }

  @Override
  public boolean insertIfAbsent(Document d) {
    return jdbc.sql("""
        INSERT INTO documents (id, profile_id, source, format, title, file_name, url, media_type, byte_size, sha256, trust,
        session_id, document_date, status, error, part_count, memory_count, task_id, added_at, finished_at, synthesis)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT (id) DO NOTHING""")
      .params(d.id(), d.profileId(), wire(d.source()), d.format(), d.title(), d.fileName(), d.url(), d.mediaType(),
        d.byteSize(), d.sha256(), wire(d.trust()), d.sessionId(), time(d.documentDate()), wire(d.status()), d.error(),
        d.partCount(), d.memoryCount(), d.taskId(), time(d.addedAt()), time(d.finishedAt()), d.synthesis() ? 1 : 0)
      .update() == 1;
  }

  @Override
  public void update(Document d) {
    jdbc.sql("""
        UPDATE documents SET format = ?, title = ?, media_type = ?, byte_size = ?, sha256 = ?, document_date = ?,
        status = ?, error = ?, part_count = ?, memory_count = ?, task_id = ?, finished_at = ?
        WHERE id = ?""")
      .params(d.format(), d.title(), d.mediaType(), d.byteSize(), d.sha256(), time(d.documentDate()), wire(d.status()),
        d.error(), d.partCount(), d.memoryCount(), d.taskId(), time(d.finishedAt()), d.id())
      .update();
  }

  @Override
  public void complete(Document d, SourceObservation observation) {
    tx.executeWithoutResult(_ -> {
      update(d);
      new SqliteSourceChangeStore(jdbc).observe(observation);
    });
  }

  @Override
  public void setSynthesis(String id, boolean synthesis) {
    jdbc.sql("UPDATE documents SET synthesis = ? WHERE id = ?").params(synthesis ? 1 : 0, id).update();
  }

  @Override
  public Optional<Document> find(String profileId, String id) {
    return jdbc.sql("SELECT * FROM documents WHERE profile_id = ? AND id = ?").params(profileId, id)
      .query((rs, n) -> map(rs)).optional();
  }

  @Override
  public Optional<Document> findById(String id) {
    return jdbc.sql("SELECT * FROM documents WHERE id = ?").param(id).query((rs, n) -> map(rs)).optional();
  }

  @Override
  public List<Document> list(String profileId, int limit, int offset) {
    return jdbc.sql("SELECT * FROM documents WHERE profile_id = ? ORDER BY added_at DESC, id LIMIT ? OFFSET ?")
      .params(profileId, limit, offset).query((rs, n) -> map(rs)).list();
  }

  @Override
  public long count(String profileId) {
    return jdbc.sql("SELECT COUNT(*) FROM documents WHERE profile_id = ?").param(profileId).query(Long.class).single();
  }

  @Override
  public Optional<Document> nextQueued() {
    return jdbc.sql("SELECT * FROM documents WHERE status = 'queued' ORDER BY added_at, id LIMIT 1")
      .query((rs, n) -> map(rs)).optional();
  }

  @Override
  public int requeueInterrupted() {
    return jdbc.sql("UPDATE documents SET status = 'queued' WHERE status IN ('reading', 'ingesting')").update();
  }

  @Override
  public void replaceParts(String documentId, List<DocumentPart> parts) {
    tx.executeWithoutResult(status -> {
      jdbc.sql("DELETE FROM document_parts WHERE document_id = ?").param(documentId).update();
      for (DocumentPart part : parts) {
        jdbc.sql("INSERT INTO document_parts (document_id, idx, locator, label, text, chars) VALUES (?, ?, ?, ?, ?, ?)")
          .params(documentId, part.idx(), json.writeValueAsString(part.locator()), part.label(), part.text(),
            part.text().length())
          .update();
      }
      // A run starts by clearing the parts, which says nothing about the document.
      if (!parts.isEmpty()) {
        new SqliteDependencyStore(jdbc).documentRead(documentId);
      }
    });
  }

  @Override
  public List<DocumentPart> parts(String documentId) {
    return jdbc.sql("SELECT idx, locator, label, text FROM document_parts WHERE document_id = ? ORDER BY idx")
      .param(documentId)
      .query((rs, n) -> new DocumentPart(documentId, rs.getInt("idx"),
        json.readValue(rs.getString("locator"), LOCATOR), rs.getString("label"), rs.getString("text")))
      .list();
  }

  @Override
  public void delete(String id) {
    tx.executeWithoutResult(status -> {
      findById(id).ifPresent(document -> new SqliteSourceChangeStore(jdbc).purge(document.sessionId()));
      jdbc.sql("DELETE FROM document_parts WHERE document_id = ?").param(id).update();
      jdbc.sql("DELETE FROM documents WHERE id = ?").param(id).update();
      new SqliteDependencyStore(jdbc).purge(id);
    });
  }

  @Override
  public void deleteProfile(String profileId) {
    tx.executeWithoutResult(status -> deleteProfileRows(jdbc, profileId));
  }

  /** The profile's rows only, for a caller that already owns the transaction (profile deletion). */
  public static void deleteProfileRows(JdbcClient jdbc, String profileId) {
    jdbc.sql("DELETE FROM document_parts WHERE document_id IN (SELECT id FROM documents WHERE profile_id = ?)")
      .param(profileId).update();
    jdbc.sql("DELETE FROM documents WHERE profile_id = ?").param(profileId).update();
  }

  @Override
  public List<String> idsFor(String profileId) {
    return jdbc.sql("SELECT id FROM documents WHERE profile_id = ? ORDER BY added_at, id").param(profileId)
      .query(String.class).list();
  }

  @Override
  public String profileName(String profileId) {
    return jdbc.sql("SELECT name FROM profiles WHERE id = ?").param(profileId).query(String.class).single();
  }
}
