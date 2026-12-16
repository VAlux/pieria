package dev.alvo.pieria.sleep;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.SleepProperties;
import dev.alvo.pieria.config.VerifyMode;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.wiki.WikiTestSupport;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.sleep.SleepRun;
import dev.alvo.pieria.domain.sleep.SleepTrigger;
import dev.alvo.pieria.graph.GraphAdoptionService;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import dev.alvo.pieria.task.TaskRegistry;
import dev.alvo.pieria.task.TaskStatus;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class SleepSchedulerTests {
  private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");

  private Path dbFile;
  private HikariDataSource dataSource;
  private SqliteMemoryStore store;
  private TaskRegistry tasks;
  private FakeModelGateway model;
  private SleepService service;
  private SleepScheduler scheduler;

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-sleep-scheduler-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    store = new SqliteMemoryStore(JdbcClient.create(dataSource));
    tasks = new TaskRegistry();
    model = new FakeModelGateway();
    SleepProperties sleep = new SleepProperties(true, 500, 20, 2, false, 0, 300_000L, 8, 6000, 500, 8, 0);
    EffectiveConfigResolver config = new EffectiveConfigResolver(props(), store, WikiProperties.DEFAULT, sleep);
    SleepRunner runner = new SleepRunner(store, new GraphAdoptionService(store, model, sleep),
      new ContradictionStage(store, model, sleep), new ClusterStage(store), WikiTestSupport.stage(store, model, config), config);
    SleepActivityTracker tracker = new SleepActivityTracker();
    service = new SleepService(store, tasks, runner, model, config, tracker, JsonMapper.builder().build());
    scheduler = new SleepScheduler(store, tasks, service, model, config, tracker, sleep);
  }

  @AfterEach
  void tearDown() throws Exception {
    dataSource.close();
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-wal"));
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-shm"));
  }

  private static PieriaProperties props() {
    return new PieriaProperties(null, null,
      new PieriaProperties.Model(null, null, null),
      new PieriaProperties.Ingestion(10000, 2, 4, VerifyMode.ALWAYS,
        1, 0, 0, false, 3, 3, 32, 5, false, 5000, true, 0.70),
      null,
      null);
  }

  private String seed(String profile, int count) {
    String id = store.getOrCreateProfile(profile).id();
    for (int i = 0; i < count; i++) {
      store.insertMemory(id, new Memory(null, "s", MemoryType.FACT, profile + " alpha" + i + " beta" + i + " gamma",
        null, null, false, "{}", null, BASE.plusSeconds(i)));
    }
    return id;
  }

  private List<TaskRegistry.TaskInfo> sleepTasks() {
    return tasks.all().stream().filter(t -> t.kind().equals("sleep")).toList();
  }

  private void awaitNoRunningTasks() throws InterruptedException {
    for (int i = 0; i < 200; i++) {
      if (tasks.all().stream().noneMatch(t -> t.snapshot().status() == TaskStatus.RUNNING)) {
        return;
      }
      Thread.sleep(50);
    }
    throw new AssertionError("tasks did not finish in time");
  }

  @Test
  void tickStartsOneAutoSleepForTheProfileWithMostNewMemories() throws Exception {
    String p1 = seed("p1", 2);
    String p2 = seed("p2", 4);

    scheduler.tick();

    assertThat(sleepTasks()).singleElement().satisfies(t -> assertThat(t.profile()).isEqualTo("p2"));
    awaitNoRunningTasks();
    for (int i = 0; i < 200 && store.sleepRuns(p2, 1).stream().noneMatch(r -> r.finishedAt() != null); i++) {
      Thread.sleep(50);
    }
    assertThat(store.sleepRuns(p2, 5)).singleElement().satisfies(r -> {
      assertThat(r.trigger()).isEqualTo(SleepTrigger.AUTO);
      assertThat(r.limitApplied()).isEqualTo(500);
    });
    assertThat(store.sleepRuns(p1, 5)).isEmpty();
  }

  @Test
  void tickDoesNothingWhileAnotherTaskRuns() throws Exception {
    seed("p1", 3);
    CountDownLatch release = new CountDownLatch(1);
    tasks.submit("ingest", "other", progress -> {
      try {
        release.await(10, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return JsonMapper.builder().build().createObjectNode();
    });

    try {
      scheduler.tick();

      assertThat(sleepTasks()).isEmpty();
    } finally {
      release.countDown();
      awaitNoRunningTasks();
    }
  }

  @Test
  void anIdleTickWithNothingDueNeverProbesTheProvider() {
    seed("p1", 1);  // below min-new-memories (2), so nothing is due

    scheduler.tick();

    assertThat(sleepTasks()).isEmpty();
    assertThat(model.extractionModelChecks.get()).as("provider probes").isZero();
  }

  @Test
  void tickSkipsQuietlyWhenTheModelIsDown() {
    String id = seed("p1", 3);
    model.setUnavailable(true);

    scheduler.tick();

    assertThat(sleepTasks()).isEmpty();
    assertThat(store.sleepRuns(id, 5)).isEmpty();
  }

  @Test
  void tickSkipsQuietlyWhenTheProviderDoesNotServeTheExtractionModel() {
    String id = seed("p1", 3);
    model.setExtractionModelMissing(true);

    scheduler.tick();

    assertThat(sleepTasks()).isEmpty();
    assertThat(store.sleepRuns(id, 5)).isEmpty();
  }

  @Test
  void tickSkipsProfilesBelowTheMinimumNewMemories() {
    seed("p1", 1);

    scheduler.tick();

    assertThat(sleepTasks()).isEmpty();
  }

  @Test
  void tickDoesNothingWhileTheDaemonIsNotIdle() {
    seed("p1", 3);
    SleepProperties patient = new SleepProperties(true, 500, 20, 2, false, 60, 300_000L, 8, 6000, 500, 8, 0);
    EffectiveConfigResolver config = new EffectiveConfigResolver(props(), store, WikiProperties.DEFAULT, patient);
    SleepScheduler waiting = new SleepScheduler(store, tasks, service, model, config, new SleepActivityTracker(), patient);

    waiting.tick();

    assertThat(sleepTasks()).isEmpty();
  }

  @Test
  void recoverMarksRunningRowsInterruptedAndProfileStaysDue() {
    String id = seed("p", 3);
    store.insertSleepRun(new SleepRun("run-1", id, SleepTrigger.AUTO, "task-1", Instant.now().minusSeconds(60), null,
      "running", 500, 0, false, List.of("graph", "contradictions"), null, null));

    scheduler.recover();

    assertThat(store.sleepRuns(id, 1).getFirst().state()).isEqualTo("interrupted");
    assertThat(service.status("p").due()).isTrue();
  }
}
