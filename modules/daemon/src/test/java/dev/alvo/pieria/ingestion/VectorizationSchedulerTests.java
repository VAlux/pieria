package dev.alvo.pieria.ingestion;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.VerifyMode;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.model.slots.TestRegistry;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests {@link VectorizationScheduler} against a real {@link SqliteMemoryStore}: it drains on a
 * thread of its own, so the daemon's shared scheduler (where model-bound jobs such as importance
 * assessment and clustering run) cannot hold the embedding queue back, and one tick keeps draining
 * while batches succeed instead of embedding a single batch per interval.
 */
class VectorizationSchedulerTests {

  private static final long ONE_HOUR_MS = 3_600_000;

  private Path dbFile;
  private HikariDataSource dataSource;
  private SqliteMemoryStore store;
  private String profileId;

  private static PieriaProperties props(int batchSize, long intervalMs) {
    return new PieriaProperties(null, null,
      new PieriaProperties.Model(null, null, null),
      new PieriaProperties.Ingestion(10000, 2, 4, VerifyMode.ALWAYS,
        1, 0, 0, false, 3, 3, batchSize, 5, true, intervalMs, true, 0.70),
      null,
      null);
  }

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-vec-scheduler-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    store = new SqliteMemoryStore(JdbcClient.create(dataSource));
    profileId = store.getOrCreateProfile("proj").id();
  }

  @AfterEach
  void tearDown() throws Exception {
    if (dataSource != null) {
      dataSource.close();
    }
    if (dbFile != null) {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-wal"));
      Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-shm"));
    }
  }

  private void enqueueFact(String content) {
    store.store(profileId, new Memory(null, "s1", MemoryType.FACT, content,
      "topic." + content, null, false, "{}", "queries " + content, null));
  }

  private int outboxSize() {
    return store.drainOutbox(1000).size();
  }

  /** Records the name of every thread that embeds. */
  private static final class ThreadRecordingGateway extends FakeModelGateway {
    private final Set<String> threads = ConcurrentHashMap.newKeySet();

    @Override
    public List<float[]> embedAll(List<String> texts) {
      threads.add(Thread.currentThread().getName());
      return super.embedAll(texts);
    }
  }

  @Test
  void oneTickDrainsTheWholeBacklogOnItsOwnThread() throws Exception {
    for (String content : List.of("alpha", "beta", "gamma", "delta", "epsilon")) {
      enqueueFact(content);
    }
    ThreadRecordingGateway gateway = new ThreadRecordingGateway();
    VectorizationWorker worker = new VectorizationWorker(store, gateway, props(2, ONE_HOUR_MS),
      TestRegistry.seeded());
    VectorizationScheduler scheduler = new VectorizationScheduler(worker, props(2, ONE_HOUR_MS));

    // Three batches of at most two: with one batch per tick and an hour between ticks, the backlog
    // would still be queued when the deadline passes.
    scheduler.start();
    try {
      long deadline = System.nanoTime() + 10_000_000_000L;
      while (outboxSize() > 0 && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }
    } finally {
      scheduler.stop();
    }

    assertEquals(0, outboxSize(), "the whole backlog drains in the first tick");
    assertEquals(Set.of("vectorization"), gateway.threads, "every batch runs on the dedicated thread");
  }
}
