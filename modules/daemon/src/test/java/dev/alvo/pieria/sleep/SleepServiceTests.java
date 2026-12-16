package dev.alvo.pieria.sleep;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.SleepProperties;
import dev.alvo.pieria.config.VerifyMode;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.wiki.WikiTestSupport;
import dev.alvo.pieria.api.response.RevisionResponse;
import dev.alvo.pieria.domain.graph.GraphFragment;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.sleep.SleepRun;
import dev.alvo.pieria.domain.temporal.ConflictDecision;
import dev.alvo.pieria.graph.GraphAdoptionService;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.model.ModelUnavailableException;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import dev.alvo.pieria.task.TaskRegistry;
import dev.alvo.pieria.task.TaskSnapshot;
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
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static dev.alvo.pieria.domain.sleep.SleepTrigger.AUTO;
import static dev.alvo.pieria.domain.sleep.SleepTrigger.MANUAL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SleepServiceTests {
  private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");

  /** A model whose graph extraction can hold a run open, signal activity, or lose the provider. */
  private static final class ScriptedGateway extends FakeModelGateway {
    volatile CountDownLatch holdGraph;
    volatile CountDownLatch graphEntered = new CountDownLatch(1);
    volatile Runnable onFirstGraph;
    volatile boolean failContradictions;
    volatile RuntimeException contradictionFailure;

    @Override
    public List<GraphFragment> extractGraphAll(List<String> contents) {
      Runnable first = onFirstGraph;
      if (first != null) {
        onFirstGraph = null;
        first.run();
      }
      CountDownLatch hold = holdGraph;
      if (hold != null) {
        graphEntered.countDown();
        try {
          hold.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      return super.extractGraphAll(contents);
    }

    @Override
    public List<ConflictDecision> classifyConflicts(String incoming, List<RevisionResponse> candidates) {
      if (contradictionFailure != null) {
        throw contradictionFailure;
      }
      if (failContradictions) {
        throw new ModelUnavailableException("provider lost");
      }
      return super.classifyConflicts(incoming, candidates);
    }
  }

  private Path dbFile;
  private HikariDataSource dataSource;
  private SqliteMemoryStore store;
  private TaskRegistry tasks;
  private ScriptedGateway model;
  private SleepActivityTracker tracker;
  private SleepService service;
  private String pid;

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-sleep-service-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    store = new SqliteMemoryStore(JdbcClient.create(dataSource));
    tasks = new TaskRegistry();
    model = new ScriptedGateway();
    tracker = new SleepActivityTracker();
    pid = store.getOrCreateProfile("p").id();
    service = service(new SleepProperties(true, 500, 20, 1, false, 15, 300_000L, 8, 6000, 500, 8, 0));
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

  private SleepService service(SleepProperties sleep) {
    EffectiveConfigResolver config = new EffectiveConfigResolver(props(), store, WikiProperties.DEFAULT, sleep);
    SleepRunner runner = new SleepRunner(store, new GraphAdoptionService(store, model, sleep),
      new ContradictionStage(store, model, sleep), new ClusterStage(store), WikiTestSupport.stage(store, model, config), config);
    return new SleepService(store, tasks, runner, model, config, tracker, JsonMapper.builder().build());
  }

  private List<String> seed(int count) {
    return java.util.stream.IntStream.range(0, count)
      .mapToObj(i -> store.insertMemory(pid, new Memory(null, "s", MemoryType.FACT,
        "alpha" + i + " beta" + i + " gamma", null, null, false, "{}", null, BASE.plusSeconds(i))).id())
      .toList();
  }

  private TaskSnapshot awaitTerminal(UUID id) throws InterruptedException {
    for (int i = 0; i < 200; i++) {
      TaskSnapshot snapshot = tasks.find(id).orElseThrow();
      if (snapshot.status() != TaskStatus.RUNNING) {
        return snapshot;
      }
      Thread.sleep(50);
    }
    throw new AssertionError("task did not finish in time");
  }

  /** The run row settles after the task can already read terminal (a cancel does), so poll it. */
  private SleepRun awaitRunState(String state) throws InterruptedException {
    for (int i = 0; i < 200; i++) {
      List<SleepRun> runs = store.sleepRuns(pid, 5);
      if (runs.size() == 1 && state.equals(runs.getFirst().state())) {
        return runs.getFirst();
      }
      Thread.sleep(50);
    }
    throw new AssertionError("run did not reach " + state + ": " + store.sleepRuns(pid, 5));
  }

  @Test
  void startRunsATaskThatRecordsASucceededRun() throws Exception {
    seed(3);

    UUID id = service.start("p", MANUAL, null).taskId();
    TaskSnapshot task = awaitTerminal(id);

    assertThat(task.status()).isEqualTo(TaskStatus.SUCCEEDED);
    assertThat(store.sleepRuns(pid, 5)).singleElement().satisfies(r -> {
      assertThat(r.state()).isEqualTo("succeeded");
      assertThat(r.memoriesSlept()).isEqualTo(3);
      assertThat(r.trigger()).isEqualTo(MANUAL);
      assertThat(r.taskId()).isEqualTo(id.toString());
      assertThat(r.stages()).containsExactly("graph", "contradictions");
      assertThat(r.finishedAt()).isNotNull();
      assertThat(r.result()).contains("\"memoriesSlept\":3");
    });
    assertThat(task.result().get("memoriesSlept").asInt()).isEqualTo(3);
    assertThat(task.result().get("neverSleptRemaining").asInt()).isZero();
    assertThat(store.countUnslept(pid, false)).isZero();
    assertThat(service.isRunning(pid)).isFalse();
  }

  @Test
  void aSleepWithClustersOnListsTheClusterStage() throws Exception {
    service = service(new SleepProperties(true, 500, 20, 1, true, 15, 300_000L, 8, 6000, 500, 8, 0));
    seed(1);

    awaitTerminal(service.start("p", MANUAL, null).taskId());

    assertThat(store.sleepRuns(pid, 5).getFirst().stages()).containsExactly("graph", "contradictions", "clusters");
  }

  @Test
  void limitSleepsTheNewestOnlyAndIsRecorded() throws Exception {
    seed(5);

    awaitTerminal(service.start("p", MANUAL, 2).taskId());

    assertThat(store.countUnslept(pid, false)).isEqualTo(3);
    assertThat(store.sleepRuns(pid, 5).getFirst().limitApplied()).isEqualTo(2);
  }

  @Test
  void aLimitBelowOneIsRejected() {
    assertThatThrownBy(() -> service.start("p", MANUAL, 0)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void anUnknownProfileIsNotFound() {
    assertThatThrownBy(() -> service.start("nope", MANUAL, null))
      .isInstanceOf(dev.alvo.pieria.domain.error.NotFoundException.class);
  }

  @Test
  void concurrentStartsShareOneTask() throws Exception {
    seed(3);
    model.holdGraph = new CountDownLatch(1);
    CountDownLatch go = new CountDownLatch(1);
    List<SleepStart> starts = new java.util.concurrent.CopyOnWriteArrayList<>();
    List<Thread> threads = java.util.stream.IntStream.range(0, 2).mapToObj(i -> Thread.ofVirtual().start(() -> {
      try {
        go.await();
      } catch (InterruptedException e) {
        return;
      }
      starts.add(service.start("p", AUTO, null));
    })).toList();
    go.countDown();
    for (Thread t : threads) {
      t.join();
    }

    SleepStart a = starts.get(0);
    SleepStart b = starts.get(1);
    assertThat(new java.util.HashSet<>(List.of(a.taskId(), b.taskId()))).hasSize(1);
    assertThat(List.of(a.alreadyRunning(), b.alreadyRunning())).containsExactlyInAnyOrder(true, false);
    assertThat(service.isRunning(pid)).isTrue();

    model.holdGraph.countDown();
    awaitTerminal(a.taskId());
    assertThat(store.sleepRuns(pid, 5)).hasSize(1);
  }

  @Test
  void manualStartWhileRunningThrowsWithTheRunningTaskId() throws Exception {
    seed(3);
    model.holdGraph = new CountDownLatch(1);
    UUID running = service.start("p", MANUAL, null).taskId();

    assertThatThrownBy(() -> service.start("p", MANUAL, null))
      .isInstanceOfSatisfying(SleepAlreadyRunningException.class, e -> assertThat(e.taskId()).isEqualTo(running));

    model.holdGraph.countDown();
    awaitTerminal(running);
    assertThat(service.start("p", MANUAL, null).alreadyRunning()).isFalse();
  }

  @Test
  void modelDownFailsTheTaskAsModelUnavailableAndStampsNothing() throws Exception {
    seed(3);
    model.setUnavailable(true);

    UUID id = service.start("p", MANUAL, null).taskId();
    TaskSnapshot task = awaitTerminal(id);

    assertThat(task.status()).isEqualTo(TaskStatus.FAILED);
    assertThat(task.errorKind()).isEqualTo("model-unavailable");
    assertThat(store.countUnslept(pid, false)).isEqualTo(3);
    assertThat(store.sleepRuns(pid, 5)).isEmpty();
    for (int i = 0; i < 100 && service.isRunning(pid); i++) {
      Thread.sleep(20);
    }
    assertThat(service.isRunning(pid)).isFalse();
  }

  @Test
  void aReachableProviderWithoutTheExtractionModelFailsTheTaskAndStampsNothing() throws Exception {
    List<String> ids = seed(3);
    model.setExtractionModelMissing(true);

    TaskSnapshot task = awaitTerminal(service.start("p", MANUAL, null).taskId());

    assertThat(task.status()).isEqualTo(TaskStatus.FAILED);
    assertThat(task.errorKind()).isEqualTo("model-unavailable");
    assertThat(task.errorMessage()).contains("extraction model 'fake-small'").contains("the small slot");
    assertThat(store.sleepRuns(pid, 5)).isEmpty();
    assertThat(store.countUnslept(pid, false)).isEqualTo(3);
    assertThat(store.graphOrphanIds(pid, ids)).hasSize(3);
  }

  @Test
  void aProviderLostMidRunRecordsAFailedRunAndRethrows() throws Exception {
    seed(3);
    model.failContradictions = true;

    UUID id = service.start("p", MANUAL, null).taskId();
    TaskSnapshot task = awaitTerminal(id);

    assertThat(task.status()).isEqualTo(TaskStatus.FAILED);
    assertThat(task.errorKind()).isEqualTo("model-unavailable");
    SleepRun run = awaitRunState("failed");
    assertThat(run.error()).isNotBlank();
    assertThat(run.finishedAt()).isNotNull();
    assertThat(store.countUnslept(pid, false)).isEqualTo(3);
  }

  @Test
  void aFailedRunKeepsTheProviderTextOfAnAuthFailureOutOfItsError() throws Exception {
    seed(3);
    var unauthorized = com.openai.errors.UnauthorizedException.builder()
      .headers(com.openai.core.http.Headers.builder().build())
      .error(com.openai.models.ErrorObject.builder()
        .message("Incorrect API key provided: sk-abc…wxyz. See https://platform.example.com/account")
        .type("invalid_request_error").code("401").param((String) null).build())
      .build();
    model.contradictionFailure = new ModelUnavailableException("model classification failed", unauthorized);

    TaskSnapshot task = awaitTerminal(service.start("p", MANUAL, null).taskId());

    assertThat(task.errorMessage()).doesNotContain("sk-").doesNotContain("https://");
    SleepRun run = awaitRunState("failed");
    assertThat(run.error()).isEqualTo("unauthorized (HTTP 401)");
  }

  @Test
  void cancelledTaskRecordsACancelledRun() throws Exception {
    seed(3);
    model.holdGraph = new CountDownLatch(1);
    UUID id = service.start("p", MANUAL, null).taskId();
    assertThat(model.graphEntered.await(10, TimeUnit.SECONDS)).isTrue();

    tasks.cancel(id);
    model.holdGraph.countDown();

    SleepRun run = awaitRunState("cancelled");
    assertThat(run.finishedAt()).isNotNull();
    assertThat(tasks.find(id).orElseThrow().status()).isEqualTo(TaskStatus.CANCELLED);
    assertThat(store.countUnslept(pid, false)).isEqualTo(3);
    for (int i = 0; i < 100 && service.isRunning(pid); i++) {
      Thread.sleep(20);
    }
    assertThat(service.isRunning(pid)).isFalse();
  }

  @Test
  void aCancelledSleepReleasesTheProfileForTheNextOne() throws Exception {
    seed(1);
    model.holdGraph = new CountDownLatch(1);
    UUID first = service.start("p", MANUAL, null).taskId();
    assertThat(model.graphEntered.await(10, TimeUnit.SECONDS)).isTrue();
    tasks.cancel(first);
    model.holdGraph.countDown();
    awaitRunState("cancelled");
    for (int i = 0; i < 100 && service.isRunning(pid); i++) {
      Thread.sleep(20);
    }

    SleepStart next = service.start("p", MANUAL, null);

    assertThat(next.alreadyRunning()).isFalse();
    assertThat(next.taskId()).isNotEqualTo(first);
    awaitTerminal(next.taskId());
  }

  private void awaitReleased() throws InterruptedException {
    for (int i = 0; i < 100 && service.isRunning(pid); i++) {
      Thread.sleep(20);
    }
    assertThat(service.isRunning(pid)).isFalse();
  }

  @Test
  void aRetriedSleepHoldsTheProfileAndRecordsItsOwnTaskId() throws Exception {
    seed(3);
    model.holdGraph = new CountDownLatch(1);
    UUID first = service.start("p", MANUAL, null).taskId();
    assertThat(model.graphEntered.await(10, TimeUnit.SECONDS)).isTrue();
    tasks.cancel(first);
    model.holdGraph.countDown();
    awaitRunState("cancelled");
    awaitReleased();

    model.holdGraph = new CountDownLatch(1);
    model.graphEntered = new CountDownLatch(1);
    UUID retried = tasks.retry(first);
    assertThat(model.graphEntered.await(10, TimeUnit.SECONDS)).isTrue();

    assertThat(service.isRunning(pid)).isTrue();
    assertThat(service.status("p").notDueReason()).isEqualTo("running");
    assertThatThrownBy(() -> service.start("p", MANUAL, null))
      .isInstanceOfSatisfying(SleepAlreadyRunningException.class, e -> assertThat(e.taskId()).isEqualTo(retried));
    assertThat(service.start("p", AUTO, null)).isEqualTo(new SleepStart(retried, true));

    model.holdGraph.countDown();
    assertThat(awaitTerminal(retried).status()).isEqualTo(TaskStatus.SUCCEEDED);
    List<SleepRun> runs = store.sleepRuns(pid, 5);
    assertThat(runs).hasSize(2);
    assertThat(runs).filteredOn(r -> r.state().equals("succeeded")).singleElement()
      .satisfies(r -> assertThat(r.taskId()).isEqualTo(retried.toString()));
    assertThat(runs).filteredOn(r -> r.state().equals("cancelled")).singleElement()
      .satisfies(r -> assertThat(r.taskId()).isEqualTo(first.toString()));
    awaitReleased();
  }

  @Test
  void aRetryWhileAnotherSleepHoldsTheProfileFailsWithoutARun() throws Exception {
    seed(3);
    // Failed at pre-flight: no graph work was done, so the next sleep still has extraction to hold.
    model.setUnavailable(true);
    UUID failed = service.start("p", MANUAL, null).taskId();
    assertThat(awaitTerminal(failed).status()).isEqualTo(TaskStatus.FAILED);
    awaitReleased();
    model.setUnavailable(false);
    model.holdGraph = new CountDownLatch(1);
    UUID holder = service.start("p", MANUAL, null).taskId();
    assertThat(model.graphEntered.await(10, TimeUnit.SECONDS)).isTrue();

    TaskSnapshot retried = awaitTerminal(tasks.retry(failed));

    assertThat(retried.status()).isEqualTo(TaskStatus.FAILED);
    assertThat(retried.errorMessage()).contains("already running").contains(holder.toString());
    assertThat(store.sleepRuns(pid, 5)).singleElement()
      .satisfies(r -> assertThat(r.taskId()).isEqualTo(holder.toString()));
    assertThat(service.isRunning(pid)).isTrue();
    assertThatThrownBy(() -> service.start("p", MANUAL, null))
      .isInstanceOfSatisfying(SleepAlreadyRunningException.class, e -> assertThat(e.taskId()).isEqualTo(holder));
    model.holdGraph.countDown();
    assertThat(awaitTerminal(holder).status()).isEqualTo(TaskStatus.SUCCEEDED);
    assertThat(store.countUnslept(pid, false)).isZero();
  }

  @Test
  void aSleepCancelledTheMomentItStartsNeverStrandsTheProfile() throws Exception {
    seed(1);
    UUID id = service.start("p", MANUAL, null).taskId();

    tasks.cancel(id);

    // The task may be cancelled before its work ever ran; either way the profile frees up.
    for (int i = 0; i < 100 && service.isRunning(pid); i++) {
      Thread.sleep(20);
    }
    assertThat(service.isRunning(pid)).isFalse();
    awaitTerminal(service.start("p", MANUAL, null).taskId());
  }

  @Test
  void activityDuringAnAutoRunWakesItEarlyAndItStaysDue() throws Exception {
    // Chunks of one memory, so the run has a boundary to wake at.
    service = service(new SleepProperties(true, 500, 20, 1, false, 15, 300_000L, 1, 6000, 500, 1, 0));
    seed(3);
    model.onFirstGraph = tracker::touch;

    UUID id = service.start("p", AUTO, null).taskId();
    TaskSnapshot task = awaitTerminal(id);

    assertThat(task.status()).isEqualTo(TaskStatus.SUCCEEDED);
    assertThat(store.sleepRuns(pid, 5)).singleElement().satisfies(r -> {
      assertThat(r.state()).isEqualTo("succeeded");
      assertThat(r.wokeEarly()).isTrue();
      assertThat(r.memoriesSlept()).isEqualTo(1);
    });
    assertThat(service.status("p").due()).isTrue();
    assertThat(service.status("p").neverSlept()).isEqualTo(2);
  }

  @Test
  void statusReportsCountsSettingsAndTheLastRun() throws Exception {
    seed(3);
    SleepService.Status before = service.status("p");
    assertThat(before.neverSlept()).isEqualTo(3);
    assertThat(before.neverSleptCounted()).isEqualTo(3);
    assertThat(before.settings().budget()).isEqualTo(500);
    assertThat(before.lastRun()).isNull();
    assertThat(before.due()).isTrue();

    awaitTerminal(service.start("p", MANUAL, null).taskId());

    SleepService.Status after = service.status("p");
    assertThat(after.neverSlept()).isZero();
    assertThat(after.lastRun().state()).isEqualTo("succeeded");
    assertThat(after.due()).isFalse();
    assertThat(after.notDueReason()).isEqualTo("not-due-interval");
  }

  @Test
  void statusSaysRunningWhileASleepIsRunning() throws Exception {
    seed(3);
    model.holdGraph = new CountDownLatch(1);
    UUID id = service.start("p", MANUAL, null).taskId();

    assertThat(service.status("p").notDueReason()).isEqualTo("running");

    model.holdGraph.countDown();
    awaitTerminal(id);
  }

  @Test
  void runsListNewestFirstAndAnUnknownProfileIsNotFound() throws Exception {
    seed(1);
    awaitTerminal(service.start("p", MANUAL, null).taskId());
    seed(2);
    awaitTerminal(service.start("p", MANUAL, null).taskId());

    List<SleepRun> runs = service.runs("p", 20);

    assertThat(runs).hasSize(2);
    assertThat(runs.get(0).startedAt()).isAfterOrEqualTo(runs.get(1).startedAt());
    assertThatThrownBy(() -> service.runs("nope", 20))
      .isInstanceOf(dev.alvo.pieria.domain.error.NotFoundException.class);
  }
}
