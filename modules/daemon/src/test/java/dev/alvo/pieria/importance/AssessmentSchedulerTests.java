package dev.alvo.pieria.importance;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.ImportanceProperties;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.domain.importance.AssessmentQueueEntry;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.model.FakeModelGateway;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** The assessment scheduler's two entry points, over a real temp-file SQLite store. */
class AssessmentSchedulerTests {

  private Path dbFile;
  private HikariDataSource dataSource;
  private JdbcClient jdbc;
  private SqliteMemoryStore store;
  private AssessmentScheduler scheduler;

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-assessment-scheduler-test-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    jdbc = JdbcClient.create(dataSource);
    store = new SqliteMemoryStore(jdbc);
    FakeModelGateway gateway = new FakeModelGateway();
    ImportanceProperties props = ImportanceProperties.DEFAULT;
    EffectiveConfigResolver resolver = new EffectiveConfigResolver(
      new PieriaProperties(null, null, null, null, null, null), store);
    AssessmentWorker worker = new AssessmentWorker(store, new LocalImportanceClassifier(gateway), gateway,
      new PrioritiesChain(store, resolver), props, new ReassessRoles());
    scheduler = new AssessmentScheduler(worker, store);
  }

  @AfterEach
  void tearDown() throws Exception {
    if (dataSource != null && !dataSource.isClosed()) {
      dataSource.close();
    }
    if (dbFile != null) {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-wal"));
      Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-shm"));
    }
  }

  @Test
  void drainAssessesTheQueue() {
    String profileId = store.getOrCreateProfile("p").id();
    String id = store.store(profileId, Memory.of(MemoryType.FACT, "Rent is due", "s", null, null)).stored().id();

    scheduler.drain();

    assertThat(store.assessments(List.of(id))).containsKey(id);
  }

  @Test
  void backfillQueuesMemoriesThatHaveNoAssessment() {
    String profileId = store.getOrCreateProfile("p").id();
    String id = store.store(profileId, Memory.of(MemoryType.FACT, "Rent is due", "s", null, null)).stored().id();
    store.dropAssessmentQueueRow(id);
    assertThat(store.drainAssessmentQueue(10)).isEmpty();

    scheduler.backfill();

    assertThat(store.drainAssessmentQueue(10)).containsExactly(new AssessmentQueueEntry(id, 0));
  }

  @Test
  void aFailingTickAndAFailingBackfillNeverThrow() {
    dataSource.close();

    assertThatCode(scheduler::drain).doesNotThrowAnyException();
    assertThatCode(scheduler::backfill).doesNotThrowAnyException();
  }
}
