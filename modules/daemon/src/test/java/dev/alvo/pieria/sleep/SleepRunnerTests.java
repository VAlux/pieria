package dev.alvo.pieria.sleep;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.api.response.RevisionResponse;
import dev.alvo.pieria.api.response.SleepResult;
import dev.alvo.pieria.cluster.ClusterRepository;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.SleepProperties;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.temporal.ConflictDecision;
import dev.alvo.pieria.graph.GraphAdoptionService;
import dev.alvo.pieria.ingestion.IngestProgressListener;
import dev.alvo.pieria.config.VerifyMode;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.model.ModelUnavailableException;
import dev.alvo.pieria.sleep.SleepRunner.Lanes;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import dev.alvo.pieria.task.TaskCancelledException;
import dev.alvo.pieria.wiki.WikiTestSupport;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.alvo.pieria.domain.sleep.SleepTrigger.AUTO;
import static dev.alvo.pieria.domain.sleep.SleepTrigger.MANUAL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SleepRunnerTests {
  private static final Instant T = Instant.parse("2026-11-30T03:12:00Z");
  private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");

  /** Throws a provider outage from the contradiction check of memories whose content has the marker. */
  private static final class OutageGateway extends FakeModelGateway {
    String outageMarker;
    /** The outage a real gateway hides: the provider drops and the call answers "no conflicts". */
    String swallowedOutageMarker;

    @Override
    public List<ConflictDecision> classifyConflicts(String incoming, List<RevisionResponse> candidates) {
      if (outageMarker != null && incoming.contains(outageMarker)) {
        throw new ModelUnavailableException("provider down during contradictions");
      }
      if (swallowedOutageMarker != null && incoming.contains(swallowedOutageMarker)) {
        setUnavailable(true);
        return List.of();
      }
      return super.classifyConflicts(incoming, candidates);
    }
  }

  private Path dbFile;
  private HikariDataSource dataSource;
  private SqliteMemoryStore store;
  private OutageGateway model;
  private String p;

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-sleep-runner-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    store = new SqliteMemoryStore(JdbcClient.create(dataSource));
    model = new OutageGateway();
    p = store.getOrCreateProfile("sleeper").id();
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
      WikiTestSupport.retrieval(),
      null);
  }

  private static SleepProperties sleep(int graphBatchSize, int parallelism, int followMinutes) {
    return new SleepProperties(true, 500, 20, 25, true, 15, 300_000L, graphBatchSize, 6000, 500, parallelism,
      followMinutes);
  }

  private SleepRunner runner(SleepProperties sleep) {
    return runner(sleep, WikiProperties.DEFAULT);
  }

  private SleepRunner runner(SleepProperties sleep, WikiProperties wiki) {
    EffectiveConfigResolver config = new EffectiveConfigResolver(props(), store, wiki, sleep);
    return new SleepRunner(store, new GraphAdoptionService(store, model, sleep),
      new ContradictionStage(store, model, sleep), new ClusterStage(store), WikiTestSupport.stage(store, model, config),
      config);
  }

  /** The default runner with the wiki on, where two memories make a page. */
  private SleepRunner wikiRunner() {
    return runner(sleep(8, 8, 0), new WikiProperties(true, 2, 200, 20, 12000, 3000, 300, 0.2, 30, 300, 40, 30));
  }

  /** Stores {@code count} facts whose graph links kafka and postgres, so both become wiki pages. */
  private void seedTools(int count) {
    seedTools(0, count);
  }

  private void seedTools(int from, int count) {
    for (int i = from; i < from + count; i++) {
      store.insertMemory(p, new Memory(null, "s", MemoryType.FACT, "kafka postgres note " + i + " about order flow",
        null, null, false, "{}", null, BASE.plusSeconds(i)));
    }
  }

  /** The default runner: one chunk holds 64 memories and a cluster run is not followed. */
  private SleepRunner runner() {
    return runner(sleep(8, 8, 0));
  }

  /** Chunks of two memories: graph batches of one, two at a time. */
  private SleepRunner smallChunks() {
    return runner(sleep(1, 2, 0));
  }

  /** Stores {@code count} facts, the first oldest; returns their ids oldest first. */
  private List<String> seed(String profileId, int count) {
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      ids.add(store.insertMemory(profileId, new Memory(null, "s", MemoryType.FACT,
        "alpha" + i + " beta" + i + " gamma", null, null, false, "{}", null, BASE.plusSeconds(i))).id());
    }
    return ids;
  }

  private SleepResult sleepAll(SleepRunner runner) {
    return runner.run(p, "run-1", MANUAL, T, null, () -> false, Lanes.noop());
  }

  @Test
  void sleepsEveryMemoryWithTheRunStartAndId() {
    List<String> ids = seed(p, 5);

    SleepResult r = sleepAll(runner());

    assertEquals(5, r.memoriesSlept());
    assertEquals(0, r.neverSleptRemaining());
    assertEquals("manual", r.trigger());
    assertEquals(T, r.sleptAt());
    assertEquals("run-1", r.runId());
    assertThat(store.sleepStamps(p, ids).values())
      .hasSize(5).allMatch(s -> s.sleptAt().equals(T) && s.runId().equals("run-1"));
    assertThat(r.graph()).isEqualTo(new SleepResult.Graph(5, 5, 10, 5));
    assertThat(r.contradictions().checked()).isEqualTo(5);
    assertThat(r.wokeEarly()).isFalse();
  }

  @Test
  void aMemoryForgottenMidRunIsNeitherStampedNorCounted() {
    List<String> ids = seed(p, 5);
    AtomicInteger forgotten = new AtomicInteger();
    Lanes lanes = new Lanes((phase, done, total) -> {
      if (forgotten.getAndIncrement() == 0) {
        assertTrue(store.forgetMemory(p, ids.get(2)));
      }
    }, IngestProgressListener.noop(), IngestProgressListener.noop(),
      IngestProgressListener.noop());

    SleepResult r = runner().run(p, "run-1", MANUAL, T, null, () -> false, lanes);

    assertEquals(4, r.memoriesSlept());
    assertThat(store.sleepStamps(p, ids)).hasSize(4).doesNotContainKey(ids.get(2));
  }

  @Test
  void limitTakesTheNewestOnly() {
    List<String> ids = seed(p, 5);

    SleepResult r = runner().run(p, "run-1", MANUAL, T, 2, () -> false, Lanes.noop());

    assertEquals(2, r.memoriesSlept());
    assertEquals(3, r.neverSleptRemaining());
    assertThat(store.sleepStamps(p, ids).keySet()).containsExactlyInAnyOrder(ids.get(4), ids.get(3));
  }

  @Test
  void emptyProfileSleepsNothingAndStartsNoClusterRun() {
    SleepResult r = runner().run(p, "run-1", AUTO, T, 500, () -> false, Lanes.noop());

    assertEquals(0, r.memoriesSlept());
    assertThat(r.clusters()).isEqualTo(new SleepResult.Clusters(null, null, false));
    assertThat(store.<List<ClusterRepository.Run>>readClusters(repo -> repo.runs(p, 10))).isEmpty();
  }

  @Test
  void sleepingAParentNeverTouchesChildMemories() {
    String child = store.createProfile("sleeper-child", p).id();
    seed(p, 2);
    seed(child, 2);

    SleepResult r = sleepAll(runner());

    assertEquals(2, r.memoriesSlept());
    assertEquals(2L, store.countUnslept(child, false));
    assertEquals(0L, store.countUnslept(p, false));
  }

  @Test
  void cancelMidRunLeavesOnlyFinishedChunksStamped() {
    List<String> ids = seed(p, 5);
    Lanes lanes = new Lanes((phase, done, total) -> {
      if (done > 2) {
        throw new TaskCancelledException();
      }
    }, IngestProgressListener.noop(), IngestProgressListener.noop(),
      IngestProgressListener.noop());

    assertThrows(TaskCancelledException.class,
      () -> smallChunks().run(p, "run-1", MANUAL, T, null, () -> false, lanes));

    assertEquals(3L, store.countUnslept(p, false));
    assertThat(store.sleepStamps(p, ids).keySet()).containsExactlyInAnyOrder(ids.get(4), ids.get(3));
  }

  @Test
  void providerDownMidChunkStampsNothingForThatChunk() {
    List<String> ids = seed(p, 5);
    AtomicInteger atChunkBoundary = new AtomicInteger();
    Lanes lanes = new Lanes((phase, done, total) -> {
      // Ticks at 2: the last attach of chunk 1, its end-of-graph tick, then chunk 2's opening tick.
      // Flipping on the third leaves chunk 1 complete and stamped.
      if (done == 2 && atChunkBoundary.incrementAndGet() == 3) {
        model.setUnavailable(true);
      }
    }, IngestProgressListener.noop(), IngestProgressListener.noop(),
      IngestProgressListener.noop());

    assertThrows(ModelUnavailableException.class,
      () -> smallChunks().run(p, "run-1", MANUAL, T, null, () -> false, lanes));

    assertEquals(3L, store.countUnslept(p, false));
    assertThat(store.sleepStamps(p, ids).keySet()).containsExactlyInAnyOrder(ids.get(4), ids.get(3));
  }

  @Test
  void aProviderThatDoesNotServeTheExtractionModelStampsNothing() {
    List<String> ids = seed(p, 5);
    model.setExtractionModelMissing(true);

    assertThrows(ModelUnavailableException.class, () -> sleepAll(runner()));

    assertEquals(5L, store.countUnslept(p, false));
    assertThat(store.graphOrphanIds(p, ids)).hasSize(5);
  }

  @Test
  void theExtractionModelGoingAwayMidRunStampsNothingForThatChunk() {
    List<String> ids = seed(p, 5);
    AtomicInteger atChunkBoundary = new AtomicInteger();
    Lanes lanes = new Lanes((phase, done, total) -> {
      // As in providerDownMidChunkStampsNothingForThatChunk: the third tick at 2 opens chunk 2.
      if (done == 2 && atChunkBoundary.incrementAndGet() == 3) {
        model.setExtractionModelMissing(true);
      }
    }, IngestProgressListener.noop(), IngestProgressListener.noop(),
      IngestProgressListener.noop());

    assertThrows(ModelUnavailableException.class,
      () -> smallChunks().run(p, "run-1", MANUAL, T, null, () -> false, lanes));

    assertEquals(3L, store.countUnslept(p, false));
    assertThat(store.sleepStamps(p, ids).keySet()).containsExactlyInAnyOrder(ids.get(4), ids.get(3));
    assertThat(store.graphOrphanIds(p, ids)).containsExactlyInAnyOrder(ids.get(0), ids.get(1), ids.get(2));
  }

  @Test
  void providerOutageDuringContradictionsStampsNothingForThatChunk() {
    List<String> ids = seed(p, 5);
    // Chunk 1 holds alpha4 and alpha3; chunk 2 holds alpha2 and alpha1, and has older memories to compare with.
    model.outageMarker = "alpha2";

    assertThrows(ModelUnavailableException.class,
      () -> smallChunks().run(p, "run-1", MANUAL, T, null, () -> false, Lanes.noop()));

    assertEquals(3L, store.countUnslept(p, false));
    assertThat(store.sleepStamps(p, ids).keySet()).containsExactlyInAnyOrder(ids.get(4), ids.get(3));
  }

  @Test
  void aProviderOutageTheGatewaySwallowsStampsNothingForThatChunk() {
    List<String> ids = seed(p, 5);
    model.swallowedOutageMarker = "alpha2";

    assertThrows(ModelUnavailableException.class,
      () -> smallChunks().run(p, "run-1", MANUAL, T, null, () -> false, Lanes.noop()));

    assertEquals(3L, store.countUnslept(p, false));
    assertThat(store.sleepStamps(p, ids).keySet()).containsExactlyInAnyOrder(ids.get(4), ids.get(3));
  }

  @Test
  void autoRunWakesAtTheNextChunkBoundary() {
    List<String> ids = seed(p, 5);
    AtomicInteger polls = new AtomicInteger();

    SleepResult r = smallChunks().run(p, "run-1", AUTO, T, null, () -> polls.incrementAndGet() > 1, Lanes.noop());

    assertTrue(r.wokeEarly());
    assertEquals(2, r.memoriesSlept());
    assertEquals(3, r.neverSleptRemaining());
    assertThat(store.sleepStamps(p, ids).keySet()).containsExactlyInAnyOrder(ids.get(4), ids.get(3));
    assertNull(r.clusters().runId(), "a run that woke early starts no cluster run");
    assertThat(store.<List<ClusterRepository.Run>>readClusters(repo -> repo.runs(p, 10))).isEmpty();
  }

  @Test
  void manualRunIgnoresWake() {
    seed(p, 5);

    SleepResult r = smallChunks().run(p, "run-1", MANUAL, T, null, () -> true, Lanes.noop());

    assertEquals(5, r.memoriesSlept());
    assertThat(r.wokeEarly()).isFalse();
  }

  @Test
  void lanesReportProgressAcrossTheWholeSelection() {
    seed(p, 5);
    List<int[]> graphTicks = new ArrayList<>();
    List<int[]> contradictionTicks = new ArrayList<>();
    Lanes lanes = new Lanes((phase, done, total) -> graphTicks.add(new int[]{done, total}),
      (phase, done, total) -> contradictionTicks.add(new int[]{done, total}), IngestProgressListener.noop(),
      IngestProgressListener.noop());

    smallChunks().run(p, "run-1", MANUAL, T, null, () -> false, lanes);

    for (List<int[]> ticks : List.of(graphTicks, contradictionTicks)) {
      assertThat(ticks).allMatch(t -> t[1] == 5);
      assertThat(ticks.stream().mapToInt(t -> t[0]).boxed().toList()).isSorted();
      assertThat(ticks.getLast()).containsExactly(5, 5);
    }
  }

  @Test
  void aSleepStartsAClusterRunAndReportsItStillRunning() {
    seed(p, 2);

    SleepResult r = sleepAll(runner());

    ClusterRepository.Run run = store.<List<ClusterRepository.Run>>readClusters(repo -> repo.runs(p, 10)).getFirst();
    assertEquals(run.id(), r.clusters().runId());
    assertEquals("sleep", run.trigger());
    assertTrue(r.clusters().stillRunning());
  }

  @Test
  void clustersStageReusesAnUnfinishedRunAndReportsStillRunning() {
    seed(p, 2);
    ClusterRepository.Run existing = store.writeClusters(repo -> repo.startRun(p, "manual"));

    SleepResult r = sleepAll(runner());

    assertEquals(existing.id(), r.clusters().runId());
    assertTrue(r.clusters().stillRunning());
  }

  /** A run whose first slice ended with work left: the worker parks it as {@code waiting}. */
  private ClusterRepository.Run waitingRun() {
    ClusterRepository.Run run = store.writeClusters(repo -> repo.startRun(p, "manual"));
    store.writeClusters(repo -> repo.claimRun("worker-1")).orElseThrow();
    store.writeClusters(repo -> {
      repo.finishSlice(run.id(), false);
      return null;
    });
    assertEquals("waiting", store.readClusters(repo -> repo.run(p, run.id())).orElseThrow().state());
    return run;
  }

  @Test
  void clustersStageResumesAWaitingRunSoTheWorkerClaimsItAgain() {
    seed(p, 2);
    ClusterRepository.Run waiting = waitingRun();

    SleepResult r = sleepAll(runner());

    assertEquals(new SleepResult.Clusters(waiting.id(), "queued", true), r.clusters());
    assertEquals("queued", store.readClusters(repo -> repo.run(p, waiting.id())).orElseThrow().state());
    assertEquals(waiting.id(),
      store.writeClusters(repo -> repo.claimRun("worker-2")).map(ClusterRepository.Run::id).orElse(null));
  }

  @Test
  void clustersStageLeavesAPausedRunPaused() {
    seed(p, 2);
    ClusterRepository.Run run = store.writeClusters(repo -> repo.startRun(p, "manual"));
    store.writeClusters(repo -> repo.transitionRun(p, run.id(), "pause"));

    SleepResult r = sleepAll(runner());

    assertEquals(new SleepResult.Clusters(run.id(), "paused", true), r.clusters());
    assertEquals("paused", store.readClusters(repo -> repo.run(p, run.id())).orElseThrow().state());
    assertTrue(store.writeClusters(repo -> repo.claimRun("worker-2")).isEmpty());
  }

  @Test
  void clustersStageFollowsTheRunToItsEnd() throws Exception {
    seed(p, 2);
    ClusterRepository.Run existing = store.writeClusters(repo -> repo.startRun(p, "manual"));
    Thread finisher = Thread.ofVirtual().start(() -> {
      try {
        Thread.sleep(300);
      } catch (InterruptedException e) {
        return;
      }
      store.writeClusters(repo -> repo.transitionRun(p, existing.id(), "cancel"));
    });

    SleepResult r = sleepAll(runner(sleep(8, 8, 1)));

    finisher.join();
    assertEquals(new SleepResult.Clusters(existing.id(), "cancelled", false), r.clusters());
  }

  @Test
  void clustersOffSkipsTheStage() {
    seed(p, 2);
    store.putProfileConfig(p, "{\"sleep\":{\"clusters\":false}}");

    SleepResult r = sleepAll(runner());

    assertEquals(2, r.memoriesSlept());
    assertNull(r.clusters().runId());
    assertThat(store.<List<ClusterRepository.Run>>readClusters(repo -> repo.runs(p, 10))).isEmpty();
  }

  @Test
  void wikiStageRunsAfterClustersWhenEnabled() {
    seedTools(3);
    model.articleReply = "Lead sentence.[^E1]\n\n## Details\n\nMore detail.[^E2]";

    SleepResult r = sleepAll(wikiRunner());

    assertEquals(3, r.memoriesSlept());
    assertThat(r.clusters().runId()).isNotNull();
    assertThat(r.wiki().pages()).isEqualTo(2);
    assertThat(r.wiki().outline()).isEqualTo("fallback");
    assertThat(r.wiki().written()).isEqualTo(3);
    assertNull(r.wiki().stopped());
  }

  @Test
  void wikiStageIsSkippedWhenDisabledOrWokeEarly() {
    seedTools(3);

    assertEquals(SleepResult.Wiki.SKIPPED, smallChunks().run(p, "run-1", MANUAL, T, null, () -> false, Lanes.noop()).wiki());

    seedTools(3, 3);
    AtomicInteger polls = new AtomicInteger();
    SleepResult woke = runner(sleep(1, 2, 0), new WikiProperties(true, 2, 200, 20, 12000, 3000, 300, 0.2, 30, 300, 40, 30))
      .run(p, "run-2", AUTO, T, null, () -> polls.incrementAndGet() > 1, Lanes.noop());

    assertTrue(woke.wokeEarly());
    assertEquals(SleepResult.Wiki.SKIPPED, woke.wiki());
    assertThat(model.prompts).isEmpty();
  }

  @Test
  void wikiModelOutageDoesNotFailTheSleep() {
    seedTools(3);
    model.articleReply = null;

    SleepResult r = sleepAll(wikiRunner());

    assertEquals(3, r.memoriesSlept());
    assertEquals(0L, store.countUnslept(p, false));
    assertThat(r.wiki().stopped()).isEqualTo("model-unavailable");
    assertThat(r.wiki().written()).isZero();
  }
}
