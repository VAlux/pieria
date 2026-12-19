package dev.alvo.pieria.documents;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.api.request.RevisionRequest;
import dev.alvo.pieria.api.response.RevisionResponse;
import dev.alvo.pieria.config.AppDataPathResolver;
import dev.alvo.pieria.config.AppDataProperties;
import dev.alvo.pieria.config.DocumentProperties;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.HarvestProperties;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.VerifyMode;
import dev.alvo.pieria.documents.DocumentService.Added;
import dev.alvo.pieria.documents.DocumentService.Upload;
import dev.alvo.pieria.documents.read.DocumentReaders;
import dev.alvo.pieria.documents.read.UnsupportedFormatException;
import dev.alvo.pieria.domain.error.ConflictException;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.error.PayloadTooLargeException;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.harvest.HarvestSourceService;
import dev.alvo.pieria.ingestion.Chunker;
import dev.alvo.pieria.ingestion.IngestionService;
import dev.alvo.pieria.ingestion.TranscriptNormalizer;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.profile.ProfileService;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import dev.alvo.pieria.provenance.RecordingSwitchListener;
import dev.alvo.pieria.task.TaskProgress;
import dev.alvo.pieria.task.TaskRegistry;
import dev.alvo.pieria.task.TaskStatus;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Adding, listing, retrying and forgetting documents against real SQLite stores and real readers. */
class DocumentServiceTests {

  private static final int MAX_BYTES = 4096;
  private static final byte[] NOTES = "# Notes\nAna leads the zanzibar team.\n".getBytes(StandardCharsets.UTF_8);

  /** Stands in for the ingestor in the worker, so the service tests decide when a document is ingested. */
  private static final class RecordingIngestor extends DocumentIngestor {
    final BlockingQueue<String> started = new LinkedBlockingQueue<>();

    RecordingIngestor() {
      super(null, null, null, null, null, null, null, null);
    }

    @Override
    public JsonNode run(String documentId, TaskProgress progress) {
      started.add(documentId);
      return JsonNodeFactory.instance.objectNode();
    }
  }

  @TempDir
  Path dataRoot;

  private Path dbFile;
  private HikariDataSource dataSource;
  private JdbcClient jdbc;
  private SqliteMemoryStore memories;
  private SqliteDocumentStore documents;
  private DocumentFiles files;
  private DocumentIngestor ingestor;
  private RecordingIngestor recording;
  private TaskRegistry tasks;
  private DocumentWorker worker;
  private DocumentService service;
  private final RecordingSwitchListener listener = new RecordingSwitchListener();
  private String profileId;

  private static PieriaProperties props() {
    return new PieriaProperties(null, null,
      new PieriaProperties.Model(null, null, null),
      new PieriaProperties.Ingestion(4000, 0, 4, VerifyMode.ALWAYS,
        1, 0, 0, false, 3, 3, 32, 5, false, 5000, true, 0.70),
      null,
      null);
  }

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-document-service-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    jdbc = JdbcClient.create(dataSource);
    memories = new SqliteMemoryStore(jdbc);
    documents = new SqliteDocumentStore(jdbc, new DataSourceTransactionManager(dataSource));
    String dir = dataRoot.toString();
    files = new DocumentFiles(new AppDataPathResolver(new AppDataProperties(dir, dir, dir, dir, dir),
      new PieriaProperties(null, null, null, null, null, null)));
    TranscriptNormalizer normalizer = new TranscriptNormalizer();
    IngestionService ingestion = new IngestionService(memories, new FakeModelGateway(), normalizer,
      new Chunker(normalizer), EffectiveConfigResolver.withoutOverrides(props()));
    // Mode ANY: a link is checked without resolving its host, and the recording ingestor never fetches it.
    DocumentProperties properties = new DocumentProperties(MAX_BYTES, 50, Duration.ofSeconds(10), 2000, false, true);
    HarvestProperties harvest = new HarvestProperties(true, 30_000, 1, 1, Duration.ofHours(6), 0.2, 2,
      Duration.ofHours(24), "", "");
    LinkFetcher fetcher = new LinkFetcher(properties);
    ingestor = new DocumentIngestor(documents, files, DocumentReaders.standard(), fetcher, ingestion, memories,
      harvest, properties);
    recording = new RecordingIngestor();
    tasks = new TaskRegistry();
    worker = new DocumentWorker(documents, recording, tasks);
    service = new DocumentService(memories, documents, files, DocumentReaders.standard(), fetcher, worker, properties, listener);
    profileId = memories.getOrCreateProfile("p").id();
  }

  @AfterEach
  void tearDown() throws Exception {
    quiesce();
    tasks.shutdown();
    dataSource.close();
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-wal"));
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-shm"));
  }

  /** Lets the worker and every task it started finish before the database closes. */
  private void quiesce() throws InterruptedException {
    worker.shutdown();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (tasks.all().stream().anyMatch(task -> task.snapshot().status() == TaskStatus.RUNNING) && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
  }

  private static Upload upload(String name, byte[] bytes) {
    return new Upload(name, bytes, null);
  }

  /** Waits until the worker has handed the document to the ingestor, so its own row update is done. */
  private void awaitStarted(String documentId) throws InterruptedException {
    List<String> seen = new ArrayList<>();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      String id = recording.started.poll(100, TimeUnit.MILLISECONDS);
      if (documentId.equals(id)) {
        recording.started.addAll(seen);
        return;
      }
      if (id != null) {
        seen.add(id);
      }
    }
    throw new AssertionError("the worker never started " + documentId);
  }

  /** Runs the real ingestor inside a task, as the worker would, and waits for it. */
  private void ingest(String documentId) throws Exception {
    CompletableFuture<JsonNode> done = new CompletableFuture<>();
    tasks.submit("document", "p", progress -> {
      try {
        JsonNode result = ingestor.run(documentId, progress);
        done.complete(result);
        return result;
      } catch (RuntimeException e) {
        done.completeExceptionally(e);
        throw e;
      }
    });
    done.get(30, TimeUnit.SECONDS);
  }

  private Document stored(String id) {
    return documents.findById(id).orElseThrow();
  }

  private List<Path> storedFiles() throws Exception {
    Path folder = dataRoot.resolve("documents").resolve(profileId);
    if (!Files.exists(folder)) {
      return List.of();
    }
    try (Stream<Path> list = Files.list(folder)) {
      return list.toList();
    }
  }

  @Test
  void sameBytesTwiceIsADuplicate() throws Exception {
    Instant modified = Instant.parse("2026-10-01T08:00:00Z");
    Added first = service.addFiles("p", List.of(new Upload("notes.md", NOTES, modified.toEpochMilli())), true).getFirst();
    Added second = service.addFiles("p", List.of(upload("copy.md", NOTES)), false).getFirst();

    assertThat(first.duplicate()).isFalse();
    assertThat(second.duplicate()).isTrue();
    assertThat(second.documentId()).isEqualTo(first.documentId());
    assertThat(second.addedAt()).isEqualTo(first.addedAt());
    assertThat(documents.count(profileId)).isEqualTo(1);
    assertThat(storedFiles()).hasSize(1);
    assertThat(files.read(profileId, first.documentId())).isEqualTo(NOTES);

    Document document = stored(first.documentId());
    assertThat(document.source()).isEqualTo(DocumentSource.FILE);
    assertThat(document.format()).isEqualTo("md");
    assertThat(document.fileName()).isEqualTo("notes.md");
    assertThat(document.title()).isEqualTo("notes.md");
    assertThat(document.trust()).isEqualTo(DocumentTrust.OWN);
    assertThat(document.byteSize()).isEqualTo(NOTES.length);
    assertThat(document.sha256()).hasSize(64);
    assertThat(document.sessionId()).isEqualTo(DocumentIdentity.sessionId(first.documentId()));
    assertThat(document.documentDate()).isEqualTo(modified);
    assertThat(first.documentId()).isEqualTo(
      DocumentIdentity.documentId(profileId, DocumentIdentity.forBytes(NOTES)));
    awaitStarted(first.documentId());
  }

  @Test
  void sameFileTwiceInOneUpload() throws Exception {
    List<Added> added = service.addFiles("p", List.of(upload("a.md", NOTES), upload("a.md", NOTES)), false);

    assertThat(added).extracting(Added::duplicate).containsExactly(false, true);
    assertThat(added.get(1).documentId()).isEqualTo(added.get(0).documentId());
    assertThat(documents.count(profileId)).isEqualTo(1);
    assertThat(stored(added.getFirst().documentId()).trust()).isEqualTo(DocumentTrust.OUTSIDE);
    assertThat(storedFiles()).hasSize(1);
  }

  @Test
  void concurrentDropsMakeOneDocument() throws Exception {
    int threads = 8;
    CountDownLatch go = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<Added>> results = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        results.add(pool.submit(() -> {
          go.await();
          return service.addFiles("p", List.of(upload("notes.md", NOTES)), true).getFirst();
        }));
      }
      go.countDown();
      List<Added> added = new ArrayList<>();
      for (Future<Added> result : results) {
        added.add(result.get(30, TimeUnit.SECONDS));
      }

      assertThat(added).filteredOn(entry -> !entry.duplicate()).hasSize(1);
      assertThat(added).extracting(Added::documentId).containsOnly(added.getFirst().documentId());
      assertThat(documents.count(profileId)).isEqualTo(1);
      assertThat(storedFiles()).extracting(path -> path.getFileName().toString())
        .containsExactly(added.getFirst().documentId());
      assertThat(files.read(profileId, added.getFirst().documentId())).isEqualTo(NOTES);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void sameUrlNormalizedIsADuplicate() {
    Added first = service.addLink("p", "https://X.com/a#x");
    Added second = service.addLink("p", "https://x.com/a");

    assertThat(first.duplicate()).isFalse();
    assertThat(second.duplicate()).isTrue();
    assertThat(second.documentId()).isEqualTo(first.documentId());
    Document document = stored(first.documentId());
    assertThat(document.source()).isEqualTo(DocumentSource.LINK);
    assertThat(document.format()).isNull();
    assertThat(document.url()).isEqualTo("https://x.com/a");
    assertThat(document.title()).isEqualTo("https://x.com/a");
    assertThat(document.trust()).isEqualTo(DocumentTrust.OUTSIDE);
    assertThat(files.exists(profileId, first.documentId())).isFalse();
  }

  @Test
  void linkThatIsNotHttpIsRefused() {
    assertThatThrownBy(() -> service.addLink("p", "file:///etc/passwd")).isInstanceOf(IllegalArgumentException.class);
    assertThat(documents.count(profileId)).isZero();
  }

  @Test
  void oversizedFileRejected() throws Exception {
    byte[] big = new byte[MAX_BYTES + 1];
    java.util.Arrays.fill(big, (byte) 'a');

    assertThatThrownBy(() -> service.addFiles("p", List.of(upload("ok.md", NOTES), upload("big.txt", big)), true))
      .isInstanceOf(PayloadTooLargeException.class)
      .hasMessageContaining("big.txt");
    assertThat(documents.count(profileId)).as("a refused request adds nothing").isZero();
    assertThat(storedFiles()).isEmpty();
  }

  @Test
  void unsupportedFileRejected() throws Exception {
    assertThatThrownBy(() -> service.addFiles("p", List.of(upload("blob.bin", new byte[] {0, 1, 2, 3, 4})), true))
      .isInstanceOf(UnsupportedFormatException.class);
    assertThat(documents.count(profileId)).isZero();
    assertThat(storedFiles()).isEmpty();
  }

  @Test
  void unknownProfileIsNotFound() {
    assertThatThrownBy(() -> service.addText("nobody", "hello", null, true)).isInstanceOf(NotFoundException.class);
    assertThatThrownBy(() -> service.list("nobody", 10, 0)).isInstanceOf(NotFoundException.class);
    assertThatThrownBy(() -> service.get("p", "no-such-document")).isInstanceOf(NotFoundException.class);
  }

  @Test
  void pastedTextTitleIsFirstLine() throws Exception {
    String text = "\n   \n  First line of the note  \nSecond line.\n";
    Added added = service.addText("p", text, null, true);

    Document document = stored(added.documentId());
    assertThat(document.title()).isEqualTo("First line of the note");
    assertThat(document.source()).isEqualTo(DocumentSource.TEXT);
    assertThat(document.format()).isEqualTo("md");
    assertThat(document.mediaType()).isEqualTo("text/markdown");
    assertThat(document.fileName()).isNull();
    assertThat(document.trust()).isEqualTo(DocumentTrust.OWN);
    assertThat(document.documentDate()).isNotNull();
    assertThat(files.read(profileId, added.documentId())).isEqualTo(text.getBytes(StandardCharsets.UTF_8));

    String longLine = "x".repeat(120);
    assertThat(stored(service.addText("p", longLine, null, false).documentId()).title()).isEqualTo("x".repeat(80));
    assertThat(stored(service.addText("p", "body", "  Given title ", false).documentId()).title())
      .isEqualTo("Given title");
    assertThatThrownBy(() -> service.addText("p", "  \n ", null, true)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void listGetAndOriginal() throws Exception {
    Added older = service.addText("p", "older note", null, true);
    Thread.sleep(5);
    Added newer = service.addFiles("p", List.of(upload("notes.md", NOTES)), true).getFirst();
    awaitStarted(newer.documentId());

    DocumentService.Page page = service.list("p", 10, 0);
    assertThat(page.total()).isEqualTo(2);
    assertThat(page.items()).extracting(Document::id).containsExactly(newer.documentId(), older.documentId());
    assertThat(service.list("p", 1, 1).items()).extracting(Document::id).containsExactly(older.documentId());

    DocumentService.Detail detail = service.get("p", newer.documentId());
    assertThat(detail.document().id()).isEqualTo(newer.documentId());
    assertThat(detail.parts()).isEmpty();

    DocumentService.Original original = service.original("p", newer.documentId());
    assertThat(original.bytes()).isEqualTo(NOTES);
    assertThat(original.fileName()).isEqualTo("notes.md");
    assertThat(original.mediaType()).isNotBlank();
    assertThat(original.inline()).isFalse();

    DocumentService.Original pasted = service.original("p", older.documentId());
    assertThat(pasted.fileName()).isEqualTo("older note.md");
    assertThat(pasted.mediaType()).isEqualTo("text/markdown");

    Added link = service.addLink("p", "https://x.com/page");
    assertThatThrownBy(() -> service.original("p", link.documentId())).isInstanceOf(NotFoundException.class);
  }

  @Test
  void switchListenerHearsOnlyRealFlips() throws Exception {
    Added added = service.addText("p", "a note", null, false);
    awaitStarted(added.documentId());
    String source = DocumentIdentity.sourceId(added.documentId());
    assertThat(stored(added.documentId()).synthesis()).isTrue();

    assertThat(service.update("p", added.documentId(), true).synthesis()).isTrue();
    assertThat(service.update("p", added.documentId(), null).synthesis()).isTrue();
    assertThat(listener.flips).isEmpty();

    assertThat(service.update("p", added.documentId(), false).synthesis()).isFalse();
    assertThat(stored(added.documentId()).synthesis()).isFalse();
    assertThat(service.update("p", added.documentId(), false).synthesis()).isFalse();
    assertThat(listener.flips).containsExactly(profileId + "/" + source + "/false");
    assertThatThrownBy(() -> service.update("p", "nope", true)).isInstanceOf(NotFoundException.class);
  }

  @Test
  void retryOnlyFromFailed() throws Exception {
    Added added = service.addText("p", "a note", null, true);
    awaitStarted(added.documentId());
    documents.update(stored(added.documentId()).withStatus(DocumentStatus.READY, null));

    assertThatThrownBy(() -> service.retry("p", added.documentId())).isInstanceOf(ConflictException.class);

    documents.update(stored(added.documentId()).withStatus(DocumentStatus.FAILED, "the file could not be read"));
    Document retried = service.retry("p", added.documentId());

    assertThat(retried.status()).isEqualTo(DocumentStatus.QUEUED);
    assertThat(retried.error()).isNull();
    awaitStarted(added.documentId());
  }

  @Test
  void forgetRemovesMemoriesMessagesPartsAndFileButKeepsCorrections() throws Exception {
    Added added = service.addText("p", "# Plan\n\nAna leads the zanzibar team.\n", null, true);
    String id = added.documentId();
    String session = DocumentIdentity.sessionId(id);
    awaitStarted(id);
    ingest(id);
    assertThat(stored(id).status()).isEqualTo(DocumentStatus.READY);
    Memory extracted = memories.listMemories(profileId, null, session).getFirst();
    RevisionResponse current = memories.revisions(profileId, extracted.id()).getLast();
    memories.revise(profileId, extracted.id(), new RevisionRequest(current.assertionId(), current.revisionId(),
      "Bea leads the zanzibar team now.", null, null, null));
    String correction = memories.listMemories(profileId, null, session).stream()
      .filter(memory -> memory.content().equals("Bea leads the zanzibar team now."))
      .findFirst().orElseThrow().id();
    assertThat(documents.parts(id)).isNotEmpty();
    assertThat(messageCount(session)).isPositive();

    service.forget("p", id);

    assertThat(memories.activeMemoryIdsInSession(profileId, session)).containsExactly(correction);
    assertThat(memories.findMemory(profileId, extracted.id())).isEmpty();
    assertThat(messageCount(session)).isZero();
    assertThat(documents.parts(id)).isEmpty();
    assertThat(documents.findById(id)).isEmpty();
    assertThat(files.exists(profileId, id)).isFalse();
    assertThatThrownBy(() -> service.forget("p", id)).isInstanceOf(NotFoundException.class);
  }

  @Test
  void forgettingAnOutsideDocumentTellsTheSwitchListenerItsSourceIsGone() throws Exception {
    Added added = service.addText("p", "a note from elsewhere", null, false);
    awaitStarted(added.documentId());
    ingest(added.documentId());

    service.forget("p", added.documentId());

    assertThat(listener.flips).containsExactly(profileId + "/" + DocumentIdentity.sourceId(added.documentId()) + "/false");
  }

  @Test
  void forgettingAnOwnDocumentTellsTheSwitchListenerNothing() throws Exception {
    Added added = service.addText("p", "my own note", null, true);
    awaitStarted(added.documentId());
    ingest(added.documentId());

    service.forget("p", added.documentId());

    assertThat(listener.flips).isEmpty();
  }

  @Test
  void profileDeletionRemovesFiles() throws Exception {
    Added added = service.addFiles("p", List.of(upload("notes.md", NOTES)), true).getFirst();
    awaitStarted(added.documentId());
    assertThat(files.exists(profileId, added.documentId())).isTrue();
    ProfileService profiles = new ProfileService(memories,
      new StaticListableBeanFactory().getBeanProvider(HarvestSourceService.class), worker, files);

    profiles.delete("p");

    assertThat(files.exists(profileId, added.documentId())).isFalse();
    assertThat(dataRoot.resolve("documents").resolve(profileId)).doesNotExist();
    assertThat(documents.findById(added.documentId())).isEmpty();
  }

  @Test
  void aTypedTitleSurvivesIngestAndAnUntitledTextTakesTheReadersTitle() throws Exception {
    Added titled = service.addText("p", "# Heading\n\nAna leads the zanzibar team.\n", "My typed title", true);
    awaitStarted(titled.documentId());
    Added untitled = service.addText("p", "# Other heading\n\nThe launch moves to autumn.\n", null, true);
    awaitStarted(untitled.documentId());
    assertThat(stored(untitled.documentId()).title()).isEqualTo("# Other heading");

    ingest(titled.documentId());
    ingest(untitled.documentId());

    assertThat(stored(titled.documentId()).status()).isEqualTo(DocumentStatus.READY);
    assertThat(stored(titled.documentId()).title()).isEqualTo("My typed title");
    assertThat(stored(untitled.documentId()).title()).isEqualTo("Other heading");
  }

  private long messageCount(String session) {
    return jdbc.sql("SELECT COUNT(*) FROM messages WHERE session_id = ?").param(session).query(Long.class).single();
  }
}
