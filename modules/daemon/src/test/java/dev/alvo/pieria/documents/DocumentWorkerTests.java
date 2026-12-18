package dev.alvo.pieria.documents;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.config.AppDataPathResolver;
import dev.alvo.pieria.config.AppDataProperties;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.domain.error.ConflictException;
import dev.alvo.pieria.harvest.HarvestSourceService;
import dev.alvo.pieria.profile.ProfileService;
import dev.alvo.pieria.provenance.RecordingSwitchListener;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import dev.alvo.pieria.task.TaskCancelledException;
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

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The background worker and its scheduler, with an ingestor that only records and waits. */
class DocumentWorkerTests {

  /** Records each run; a run waits on {@code gate} and ends the document ready. */
  private final class GatedIngestor extends DocumentIngestor {
    final BlockingQueue<String> started = new LinkedBlockingQueue<>();
    final BlockingQueue<String> finished = new LinkedBlockingQueue<>();
    final BlockingQueue<String> stopped = new LinkedBlockingQueue<>();
    volatile CountDownLatch gate = new CountDownLatch(0);
    volatile boolean ignoreCancel;
    /** Thrown by the next run once it starts; an {@link Error} or a {@link RuntimeException}. */
    volatile Throwable failure;
    /** Recorded on the document as its failure before {@link #failure} is thrown, as the real ingestor does. */
    volatile String recordedError;

    GatedIngestor() {
      super(null, null, null, null, null, null, null, null);
    }

    @Override
    public JsonNode run(String documentId, TaskProgress progress) {
      started.add(documentId);
      Throwable fail = failure;
      if (fail != null) {
        failure = null;
        if (recordedError != null) {
          documents.update(documents.findById(documentId).orElseThrow().withStatus(DocumentStatus.FAILED, recordedError));
        }
        switch (fail) {
          case Error error -> throw error;
          case RuntimeException exception -> throw exception;
          default -> throw new IllegalArgumentException("failure must be unchecked", fail);
        }
      }
      try {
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
      } catch (TaskCancelledException e) {
        stopped.add(documentId);
        throw e;
      }
      documents.update(documents.findById(documentId).orElseThrow().withStatus(DocumentStatus.READY, null));
      finished.add(documentId);
      return JsonNodeFactory.instance.objectNode();
    }
  }

  /** Holds each task before the work it was given, the way a busy executor may leave it unstarted. */
  private static final class DelayingTaskRegistry extends TaskRegistry {
    volatile CountDownLatch beforeWork = new CountDownLatch(0);

    @Override
    public UUID submitOnce(String kind, String profile, Function<TaskProgress, JsonNode> work) {
      CountDownLatch gate = beforeWork;
      return super.submitOnce(kind, profile, progress -> {
        try {
          gate.await();
        } catch (InterruptedException e) {
          throw new TaskCancelledException();
        }
        return work.apply(progress);
      });
    }
  }

  @TempDir
  Path dataRoot;

  private Path dbFile;
  private HikariDataSource dataSource;
  private SqliteMemoryStore memories;
  private SqliteDocumentStore documents;
  private DocumentFiles files;
  private GatedIngestor ingestor;
  private DelayingTaskRegistry tasks;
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
    memories = new SqliteMemoryStore(jdbc);
    profileId = memories.getOrCreateProfile("p").id();
    String dir = dataRoot.toString();
    files = new DocumentFiles(new AppDataPathResolver(new AppDataProperties(dir, dir, dir, dir, dir),
      new PieriaProperties(null, null, null, null, null, null)));
    ingestor = new GatedIngestor();
    tasks = new DelayingTaskRegistry();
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
      1L, null, DocumentTrust.OWN, DocumentIdentity.sessionId(id), addedAt, status, null, 0, 0, null, addedAt, null, true));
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

  private static final String CANCELLED = "cancelled — retry to read it again";

  private UUID taskOf(String documentId) {
    return UUID.fromString(documents.findById(documentId).orElseThrow().taskId());
  }

  private Document awaitStatus(String documentId, DocumentStatus status) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      Document document = documents.findById(documentId).orElseThrow();
      if (document.status() == status) {
        return document;
      }
      Thread.sleep(10);
    }
    throw new AssertionError(documentId + " never became " + status);
  }

  @Test
  void anEarlyCancelFromForgetReleasesTheWorker() throws Exception {
    String first = queue("first", Instant.parse("2026-12-01T00:00:00Z"), DocumentStatus.QUEUED);
    String second = queue("second", Instant.parse("2026-12-02T00:00:00Z"), DocumentStatus.QUEUED);
    tasks.beforeWork = new CountDownLatch(1);
    assertThat(worker.drainOnce()).isTrue();
    AtomicBoolean ran = new AtomicBoolean();

    worker.whileStopped(first, Duration.ofSeconds(2), () -> ran.set(true));

    assertThat(ran).isTrue();
    assertThat(ingestor.started).as("the body never ran").isEmpty();
    tasks.beforeWork = new CountDownLatch(0);
    assertThat(worker.drainOnce()).as("the worker is free again").isTrue();
    assertThat(next(ingestor.started)).isEqualTo(second);
  }

  @Test
  void anEarlyCancelFromTheTaskListReleasesTheWorkerAndFailsTheDocument() throws Exception {
    String first = queue("first", Instant.parse("2026-12-01T00:00:00Z"), DocumentStatus.QUEUED);
    tasks.beforeWork = new CountDownLatch(1);
    assertThat(worker.drainOnce()).isTrue();

    tasks.cancel(taskOf(first));
    tasks.beforeWork = new CountDownLatch(0);
    String second = queue("second", Instant.parse("2026-12-02T00:00:00Z"), DocumentStatus.QUEUED);

    assertThat(worker.drainOnce()).as("the next drain lets the unstarted run go").isTrue();
    assertThat(next(ingestor.started)).isEqualTo(second);
    Document cancelled = documents.findById(first).orElseThrow();
    assertThat(cancelled.status()).isEqualTo(DocumentStatus.FAILED);
    assertThat(cancelled.error()).isEqualTo(CANCELLED);
  }

  @Test
  void aCancelFromTheTaskListEndsTheDocumentFailedAndItCanBeRetried() throws Exception {
    String id = queue("doc", Instant.parse("2026-12-01T00:00:00Z"), DocumentStatus.QUEUED);
    ingestor.gate = new CountDownLatch(1);
    worker.drainOnce();
    assertThat(next(ingestor.started)).isEqualTo(id);

    tasks.cancel(taskOf(id));

    Document failed = awaitStatus(id, DocumentStatus.FAILED);
    assertThat(failed.error()).isEqualTo(CANCELLED);
    assertThat(ingestor.finished).isEmpty();
    DocumentService service = new DocumentService(memories, documents, files, null, null, worker, null, new RecordingSwitchListener());
    assertThat(service.retry("p", id).status()).isEqualTo(DocumentStatus.QUEUED);
    assertThat(next(ingestor.started)).as("read again").isEqualTo(id);
  }

  @Test
  void aProfileBeingDeletedIsNotStarted() {
    queue("doc", Instant.parse("2026-12-01T00:00:00Z"), DocumentStatus.QUEUED);
    AtomicBoolean ran = new AtomicBoolean();

    worker.whileStoppedProfile(profileId, Duration.ofSeconds(2), () -> {
      assertThat(worker.drainOnce()).isFalse();
      ran.set(true);
    });

    assertThat(ran).isTrue();
  }

  @Test
  void deletingAProfileStopsItsRunningIngestFirst() throws Exception {
    String running = queue("running", Instant.parse("2026-12-01T00:00:00Z"), DocumentStatus.QUEUED);
    String waiting = queue("waiting", Instant.parse("2026-12-02T00:00:00Z"), DocumentStatus.QUEUED);
    files.write(profileId, running, new byte[] {1});
    files.write(profileId, waiting, new byte[] {2});
    ingestor.gate = new CountDownLatch(1);
    worker.drainOnce();
    assertThat(next(ingestor.started)).isEqualTo(running);
    ProfileService profiles = new ProfileService(memories,
      new StaticListableBeanFactory().getBeanProvider(HarvestSourceService.class), worker, files);

    profiles.delete("p");

    assertThat(ingestor.stopped).as("the run had ended when the profile went").containsExactly(running);
    assertThat(ingestor.finished).isEmpty();
    assertThat(documents.findById(running)).isEmpty();
    assertThat(documents.findById(waiting)).isEmpty();
    assertThat(dataRoot.resolve("documents").resolve(profileId)).doesNotExist();
    assertThat(memories.findProfile("p")).isEmpty();
    assertThat(ingestor.started.poll(300, TimeUnit.MILLISECONDS)).as("nothing else started").isNull();
  }

  @Test
  void anErrorDuringARunFailsTheDocumentFreesTheWorkerAndCanBeRetried() throws Exception {
    String broken = queue("broken", Instant.parse("2026-12-01T00:00:00Z"), DocumentStatus.QUEUED);
    String next = queue("next", Instant.parse("2026-12-02T00:00:00Z"), DocumentStatus.QUEUED);
    ingestor.failure = new OutOfMemoryError("simulated");

    assertThat(worker.drainOnce()).isTrue();

    Document failed = awaitStatus(broken, DocumentStatus.FAILED);
    assertThat(failed.error()).isEqualTo("the file could not be read");
    assertThat(next(ingestor.started)).isEqualTo(broken);
    assertThat(next(ingestor.started)).as("the worker was freed").isEqualTo(next);
    assertThat(next(ingestor.finished)).isEqualTo(next);
    DocumentService service = new DocumentService(memories, documents, files, null, null, worker, null, new RecordingSwitchListener());
    assertThat(service.retry("p", broken).status()).isEqualTo(DocumentStatus.QUEUED);
    assertThat(next(ingestor.started)).as("read again").isEqualTo(broken);
  }

  @Test
  void anUnexpectedExceptionFailsADocumentStillBeingRead() throws Exception {
    String id = queue("doc", Instant.parse("2026-12-01T00:00:00Z"), DocumentStatus.QUEUED);
    ingestor.failure = new IllegalStateException("simulated");

    worker.drainOnce();

    assertThat(awaitStatus(id, DocumentStatus.FAILED).error()).isEqualTo("the file could not be read");
  }

  @Test
  void aFailureTheIngestorAlreadyRecordedKeepsItsMessage() throws Exception {
    String id = queue("doc", Instant.parse("2026-12-01T00:00:00Z"), DocumentStatus.QUEUED);
    String after = queue("after", Instant.parse("2026-12-02T00:00:00Z"), DocumentStatus.QUEUED);
    ingestor.recordedError = "the model wasn't available — retry once it's running";
    ingestor.failure = new IllegalStateException("model down");

    worker.drainOnce();
    assertThat(next(ingestor.started)).isEqualTo(id);
    assertThat(next(ingestor.started)).as("the run has ended").isEqualTo(after);

    assertThat(documents.findById(id).orElseThrow().error())
      .isEqualTo("the model wasn't available — retry once it's running");
  }
}
