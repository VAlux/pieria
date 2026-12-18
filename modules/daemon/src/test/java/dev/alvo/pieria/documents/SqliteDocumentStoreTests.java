package dev.alvo.pieria.documents;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SqliteDocumentStoreTests {

  private static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");

  private Path dbFile;
  private HikariDataSource dataSource;
  private SqliteMemoryStore memories;
  private SqliteDocumentStore store;
  private String profileId;

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-documents-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    JdbcClient jdbc = JdbcClient.create(dataSource);
    memories = new SqliteMemoryStore(jdbc);
    store = new SqliteDocumentStore(jdbc, new DataSourceTransactionManager(dataSource));
    profileId = memories.getOrCreateProfile("p").id();
  }

  @AfterEach
  void tearDown() throws Exception {
    dataSource.close();
    Files.deleteIfExists(dbFile);
  }

  private Document document(String id, Instant addedAt, DocumentStatus status) {
    return new Document(id, profileId, DocumentSource.FILE, "pdf", "Report", "report.pdf", null, "application/pdf",
      10L, "abc", DocumentTrust.OWN, "doc:" + id, null, status, null, 0, 0, null, addedAt, null, true);
  }

  @Test
  void insertIfAbsentIsIdempotent() {
    Document d = document("d1", T0, DocumentStatus.QUEUED);

    assertThat(store.insertIfAbsent(d)).isTrue();
    assertThat(store.insertIfAbsent(d.withStatus(DocumentStatus.FAILED, "x"))).isFalse();

    assertThat(store.count(profileId)).isEqualTo(1);
    assertThat(store.find(profileId, "d1")).contains(d);
    assertThat(store.find("other", "d1")).isEmpty();
    assertThat(store.findById("d1")).contains(d);
  }

  @Test
  void updatePersistsTheWithers() {
    Document d = document("d1", T0, DocumentStatus.QUEUED);
    store.insertIfAbsent(d);
    Document next = d.withStatus(DocumentStatus.READY, null).withTask("t1")
      .withOriginal("docx", "application/vnd.x", 99L, "def").withRead("Title", T0.plusSeconds(5), 3).withResult(7, T0.plusSeconds(9));

    store.update(next);

    assertThat(store.findById("d1")).contains(next);
    assertThat(store.list(profileId, 10, 0)).containsExactly(next);
  }

  @Test
  void nextQueuedIsOldestFirst() {
    store.insertIfAbsent(document("b", T0.plusSeconds(10), DocumentStatus.QUEUED));
    store.insertIfAbsent(document("a", T0.plusSeconds(10), DocumentStatus.QUEUED));
    store.insertIfAbsent(document("c", T0, DocumentStatus.READY));
    store.insertIfAbsent(document("d", T0.plusSeconds(5), DocumentStatus.QUEUED));

    assertThat(store.nextQueued()).map(Document::id).contains("d");
    store.update(store.findById("d").orElseThrow().withStatus(DocumentStatus.READY, null));
    assertThat(store.nextQueued()).map(Document::id).contains("a");
  }

  @Test
  void requeueInterruptedMovesReadingAndIngesting() {
    store.insertIfAbsent(document("r", T0, DocumentStatus.READING));
    store.insertIfAbsent(document("i", T0, DocumentStatus.INGESTING));
    store.insertIfAbsent(document("f", T0, DocumentStatus.FAILED));

    assertThat(store.requeueInterrupted()).isEqualTo(2);

    assertThat(store.findById("r").orElseThrow().status()).isEqualTo(DocumentStatus.QUEUED);
    assertThat(store.findById("i").orElseThrow().status()).isEqualTo(DocumentStatus.QUEUED);
    assertThat(store.findById("f").orElseThrow().status()).isEqualTo(DocumentStatus.FAILED);
  }

  @Test
  void partsRoundTripWithLocatorJson() {
    store.insertIfAbsent(document("d1", T0, DocumentStatus.QUEUED));
    Map<String, Object> locator = Map.of("sheet", "Q3", "firstRow", 14, "lastRow", 63);

    store.replaceParts("d1", List.of(new DocumentPart("d1", 0, locator, "Q3, rows 14-63", "text")));
    store.replaceParts("d1", List.of(new DocumentPart("d1", 0, locator, "Q3, rows 14-63", "text"),
      new DocumentPart("d1", 1, Map.of(), "next", "more")));

    List<DocumentPart> parts = store.parts("d1");
    assertThat(parts).hasSize(2);
    assertThat(parts.get(0).locator()).isEqualTo(locator);
    assertThat(parts.get(0).label()).isEqualTo("Q3, rows 14-63");
    assertThat(parts.get(1).text()).isEqualTo("more");
  }

  @Test
  void deleteRemovesParts() {
    store.insertIfAbsent(document("d1", T0, DocumentStatus.QUEUED));
    store.replaceParts("d1", List.of(new DocumentPart("d1", 0, Map.of(), "p", "t")));

    store.delete("d1");

    assertThat(store.findById("d1")).isEmpty();
    assertThat(store.parts("d1")).isEmpty();
  }

  @Test
  void profileDeletionRemovesDocuments() {
    store.insertIfAbsent(document("d1", T0, DocumentStatus.QUEUED));
    store.replaceParts("d1", List.of(new DocumentPart("d1", 0, Map.of(), "p", "t")));
    assertThat(store.idsFor(profileId)).containsExactly("d1");
    assertThat(store.profileName(profileId)).isEqualTo("p");

    memories.deleteProfile(profileId);

    assertThat(store.findById("d1")).isEmpty();
    assertThat(store.parts("d1")).isEmpty();
  }

  @Test
  void replacePartsFailingMidwayKeepsTheOldParts() {
    store.insertIfAbsent(document("d1", T0, DocumentStatus.QUEUED));
    store.replaceParts("d1", List.of(new DocumentPart("d1", 0, Map.of(), "a", "one"),
      new DocumentPart("d1", 1, Map.of(), "b", "two")));

    assertThatThrownBy(() -> store.replaceParts("d1", List.of(new DocumentPart("d1", 0, Map.of(), "x", "new"),
      new DocumentPart("d1", 0, Map.of(), "y", "dup"))))
      .isInstanceOf(RuntimeException.class);

    assertThat(store.parts("d1")).extracting(DocumentPart::text).containsExactly("one", "two");
  }
}
