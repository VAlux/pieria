package dev.alvo.pieria.documents;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.domain.error.ConflictException;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import dev.alvo.pieria.task.TaskCancelledException;
import dev.alvo.pieria.task.TaskProgress;
import dev.alvo.pieria.task.TaskRegistry;
import dev.alvo.pieria.task.TaskStatus;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The background worker and its scheduler, with an ingestor that only records and waits. */
class DocumentWorkerTests {

  /** Records each run; a run waits on {@code gate} and ends the document ready. */
  private final class GatedIngestor extends DocumentIngestor {
    final BlockingQueue<String> started = new LinkedBlockingQueue<>();
    final BlockingQueue<String> finished = new LinkedBlockingQueue<>();
    volatile CountDownLatch gate = new CountDownLatch(0);
    volatile boolean ignoreCancel;

    GatedIngestor() {
      super(null, null, null, null, null, null, null, null);
    }

    @Override
    public JsonNode run(String documentId, TaskProgress progress) {
      started.add(documentId);
      boolean open = false;
      while (!open) {
        try {
          open = gate.await(10, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
          if (!ignoreCancel) {
            throw new TaskCancelledException();
          }
        }
        if (!ignoreCancel) {
          progress.checkCancelled();
        }
      }
      documents.update(documents.findById(documentId).orElseThrow().withStatus(DocumentStatus.READY, null));
      finished.add(documentId);
      return JsonNodeFactory.instance.objectNode();
    }
  }

  private Path dbFile;
  private HikariDataSource dataSource;
  private SqliteDocumentStore documents;
  private GatedIngestor ingestor;
  private TaskRegistry tasks;
  private DocumentWorker worker;
  private String profileId;

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-document-worker-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    JdbcClient jdbc = JdbcClient.create(dataSource);
    documents = new SqliteDocumentStore(jdbc, new DataSourceTransactionManager(dataSource));
    profileId = new SqliteMemoryStore(jdbc).getOrCreateProfile("p").id();
    ingestor = new GatedIngestor();
    tasks = new TaskRegistry();
    worker = new DocumentWorker(documents, ingestor, tasks);
  }

  @AfterEach
  void tearDown() throws Exception {
    ingestor.gate.countDown();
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

  private String queue(String name, Instant addedAt, DocumentStatus status) {
    String id = DocumentIdentity.documentId(profileId, name);
    documents.insertIfAbsent(new Document(id, profileId, DocumentSource.TEXT, "md", name, null, null, "text/markdown",
      1L, null, DocumentTrust.OWN, DocumentIdentity.sessionId(id), addedAt, status, null, 0, 0, null, addedAt, null));
    return id;
  }

  private static String next(BlockingQueue<String> queue) throws InterruptedException {
    return queue.poll(10, TimeUnit.SECONDS);
  }

  @Test
  void workerRunsOneAtATime() throws Exception {
    String first = queue("first", Instant.parse("2026-12-01T00:00:00Z"), DocumentStatus.QUEUED);
    String second = queue("second", Instant.parse("2026-12-02T00:00:00Z"), DocumentStatus.QUEUED);
    CountDownLatch gate = new CountDownLatch(1);
    ingestor.gate = gate;

    assertThat(worker.drainOnce()).isTrue();
    assertThat(next(ingestor.started)).isEqualTo(first);
    Document running = documents.findById(first).orElseThrow();
    assertThat(running.taskId()).isNotNull();
    assertThat(running.status()).isEqualTo(DocumentStatus.READING);

    assertThat(worker.drainOnce()).as("one is in flight").isFalse();
    worker.wake();
    assertThat(ingestor.started.poll(300, TimeUnit.MILLISECONDS)).as("the second waits").isNull();

    gate.countDown();
    assertThat(next(ingestor.finished)).isEqualTo(first);
    assertThat(next(ingestor.started)).as("the first's end starts the next").isEqualTo(second);
    assertThat(next(ingestor.finished)).isEqualTo(second);
  }

  @Test
  void drainWithNothingQueuedStartsNothing() {
    queue("done", Instant.parse("2026-12-01T00:00:00Z"), DocumentStatus.READY);

    assertThat(worker.drainOnce()).isFalse();
  }

  @Test
  void requeueOnStartupResumesInterrupted() throws Exception {
    String reading = queue("reading", Instant.parse("2026-12-01T00:00:00Z"), DocumentStatus.READING);
    String ingesting = queue("ingesting", Instant.parse("2026-12-02T00:00:00Z"), DocumentStatus.INGESTING);
    queue("failed", Instant.parse("2026-12-03T00:00:00Z"), DocumentStatus.FAILED);
    DocumentScheduler scheduler = new DocumentScheduler(worker, documents);

    scheduler.requeue();

    assertThat(next(ingestor.started)).isEqualTo(reading);
    assertThat(next(ingestor.started)).isEqualTo(ingesting);
    assertThat(next(ingestor.finished)).isEqualTo(reading);
    assertThat(next(ingestor.finished)).isEqualTo(ingesting);
    assertThat(ingestor.started.poll(300, TimeUnit.MILLISECONDS)).as("a failed document stays failed").isNull();
  }

  @Test
  void stoppingCancelsTheRunningDocumentAndHoldsItWhileTheActionRuns() throws Exception {
    String id = queue("doc", Instant.parse("2026-12-01T00:00:00Z"), DocumentStatus.QUEUED);
    ingestor.gate = new CountDownLatch(1);
    worker.drainOnce();
    assertThat(next(ingestor.started)).isEqualTo(id);
    AtomicBoolean ran = new AtomicBoolean();

    worker.whileStopped(id, Duration.ofSeconds(10), () -> {
      assertThat(worker.drainOnce()).as("held").isFalse();
      ran.set(true);
    });

    assertThat(ran).isTrue();
    assertThat(ingestor.finished).as("cancelled, not finished").isEmpty();
  }

  @Test
  void stoppingADocumentThatWillNotStopIsAConflict() throws Exception {
    String id = queue("stuck", Instant.parse("2026-12-01T00:00:00Z"), DocumentStatus.QUEUED);
    ingestor.ignoreCancel = true;
    ingestor.gate = new CountDownLatch(1);
    worker.drainOnce();
    assertThat(next(ingestor.started)).isEqualTo(id);

    assertThatThrownBy(() -> worker.whileStopped(id, Duration.ofMillis(200), () -> {
    })).isInstanceOf(ConflictException.class);

    // A cancelled task reads as ended at once; let this one really end before the database closes.
    ingestor.gate.countDown();
    assertThat(next(ingestor.finished)).isEqualTo(id);
  }
}
