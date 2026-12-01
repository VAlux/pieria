package dev.alvo.pieria.graph;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.config.SleepProperties;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.graph.GraphFragment;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.ingestion.IngestProgressListener;
import dev.alvo.pieria.onboarding.ContentIngestor;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.model.ModelUnavailableException;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import dev.alvo.pieria.task.TaskCancelledException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Network-free test for {@link GraphAdoptionService} over a real {@link SqliteMemoryStore} (temp DB)
 * and a {@link FakeModelGateway}: orphan adoption weaves edgeless memories into the graph, stamps
 * them so a re-run is a no-op, resumes after cancellation, and fails closed (stamps nothing) when the
 * model provider is unreachable.
 */
class GraphAdoptionServiceTests {

  private Path dbFile;
  private HikariDataSource dataSource;
  private SqliteMemoryStore store;
  private FakeModelGateway model;
  private GraphAdoptionService service;

  private static SleepProperties props(int graphBatchSize) {
    return new SleepProperties(true, 500, 20, 25, true, 15, 300000, graphBatchSize, 6000, 500, 4, 30);
  }

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-adoption-test-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();

    store = new SqliteMemoryStore(JdbcClient.create(dataSource));
    model = new FakeModelGateway();
    service = new GraphAdoptionService(store, model, props(8));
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

  /** Seed N edgeless FACT memories; the fake yields a 2-entity/1-edge fragment for normal content. */
  private Profile seed(String profileName, String... contents) {
    Profile p = store.getOrCreateProfile(profileName);
    int s = 0;
    for (String content : contents) {
      store.store(p.id(), Memory.of(MemoryType.FACT, content, "s" + s++, null, null));
    }
    return p;
  }

  /** The session ids {@link #seed} gives its memories: {@code s0 .. s(n-1)}. */
  private static List<String> sessions(int count) {
    return IntStream.range(0, count).mapToObj(i -> "s" + i).toList();
  }

  @Test
  void adoptsOrphansAndASecondRunIsANoop() {
    Profile p = seed("rem-adopt", "alpha beta one", "delta epsilon two", "eta theta three", "NOGRAPH trivial");

    GraphAdoptionResult result = service.adoptSessionOrphans("rem-adopt", sessions(4), IngestProgressListener.noop());

    assertEquals(4, result.memoriesScanned());
    assertEquals(3, result.memoriesAdopted());   // the NOGRAPH one yields nothing
    assertEquals(6, result.entitiesAdded());      // 2 per adopted memory
    assertEquals(3, result.edgesAdded());         // 1 per adopted memory
    assertTrue(store.graphCounts(p.id()).edgeCount() > 0);
    assertEquals(0L, store.countGraphOrphans(p.id()), "every scanned memory is stamped");

    // Re-run: nothing left to adopt.
    GraphAdoptionResult again = service.adoptSessionOrphans("rem-adopt", sessions(4), IngestProgressListener.noop());
    assertEquals(0, again.memoriesScanned());
    assertEquals(0, again.memoriesAdopted());
  }

  @Test
  void concurrentBatchesAdoptEveryOrphanExactlyOnceWithMonotonicProgress() {
    String[] contents = new String[25];
    for (int i = 0; i < contents.length; i++) {
      contents[i] = "alpha" + i + " beta" + i + " gamma";
    }
    Profile p = seed("rem-parallel", contents);
    // Small batches against a wider gate, so a page really does fan out across several workers.
    GraphAdoptionService parallel =
      new GraphAdoptionService(store, model, props(2));

    List<Integer> ticks = new ArrayList<>();
    GraphAdoptionResult result = parallel.adoptSessionOrphans("rem-parallel", sessions(25),
      (phase, done, _) -> {
        assertEquals("harvest-graph", phase);
        ticks.add(done);
      });

    // A memory extracted twice would inflate the tally past the number seeded.
    assertEquals(25, result.memoriesScanned());
    assertEquals(25, result.memoriesAdopted());
    assertEquals(50, result.entitiesAdded());
    assertEquals(25, result.edgesAdded());
    assertEquals(0L, store.countGraphOrphans(p.id()));

    // Fragments are attached in submission order, so the client never sees progress go backwards.
    assertEquals(ticks.stream().sorted().toList(), ticks, "progress must not go backwards");
    assertEquals(25, ticks.getLast());
  }

  @Test
  void cancellationPropagatesAndKeepsAlreadyAdoptedRowsStamped() {
    Profile p = seed("rem-cancel", "alpha beta one", "delta epsilon two", "eta theta three");
    // One memory per model call so the first commits before the cancel tick fires.
    GraphAdoptionService oneAtATime =
      new GraphAdoptionService(store, model, props(1));

    // The progress listener is the cancellation checkpoint: throw once at least one memory is done.
    IngestProgressListener cancelAfterFirst = (phase, done, total) -> {
      if (done >= 1) {
        throw new TaskCancelledException();
      }
    };

    assertThrows(TaskCancelledException.class,
      () -> oneAtATime.adoptSessionOrphans("rem-cancel", sessions(3), cancelAfterFirst));

    long remaining = store.countGraphOrphans(p.id());
    assertTrue(remaining < 3, "at least one memory was adopted and stamped before cancellation");
    assertTrue(remaining >= 1, "cancellation stopped the run before adopting everything");
  }

  @Test
  void modelProviderUnreachableFailsClosedWithoutStampingAnything() {
    Profile p = seed("rem-down", "alpha beta one", "delta epsilon two");
    model.setUnavailable(true);

    assertThrows(ModelUnavailableException.class,
      () -> service.adoptSessionOrphans("rem-down", sessions(2), IngestProgressListener.noop()));

    // Nothing was stamped: every seeded memory is still an orphan, retryable once the model returns.
    assertEquals(2L, store.countGraphOrphans(p.id()));
  }

  @Test
  void onboardingEnrichmentLeavesOtherSessionsForTheirOwnAdoption() {
    Profile p = store.getOrCreateProfile("rem-scoped");
    store.store(p.id(), Memory.of(MemoryType.FACT, "onboard alpha beta",
      ContentIngestor.SESSION_ID, null, null));
    store.store(p.id(), Memory.of(MemoryType.FACT, "manual gamma delta",
      "human-session", null, null));

    GraphAdoptionResult automatic = service.adoptOnboardingOrphans(
      "rem-scoped", IngestProgressListener.noop());

    assertEquals(1, automatic.memoriesScanned());
    assertEquals(1L, store.countGraphOrphans(p.id()), "manual-session orphan must remain");
    GraphAdoptionResult manual = service.adoptSessionOrphans("rem-scoped", List.of("human-session"), IngestProgressListener.noop());
    assertEquals(1, manual.memoriesScanned());
    assertEquals(0L, store.countGraphOrphans(p.id()));
  }

  @Test
  void adoptOnlyTouchesTheGivenOrphans() {
    Profile p = seed("ga-subset", "alpha beta one", "delta epsilon two", "eta theta three");
    List<Memory> all = store.listMemories(p.id(), null, null);

    GraphAdoptionResult r = service.adopt(p.id(), all.subList(0, 2), IngestProgressListener.noop());

    assertEquals(2, r.memoriesScanned());
    assertEquals(1L, store.countGraphOrphans(p.id()));
  }

  @Test
  void adoptSkipsTasksAndAlreadyAdoptedMemories() {
    Profile p = store.getOrCreateProfile("ga-skip");
    Memory task = store.store(p.id(), Memory.of(MemoryType.TASK, "alpha beta task", "s0", null, null)).stored();
    Memory adopted = store.store(p.id(), Memory.of(MemoryType.FACT, "delta epsilon adopted", "s1", null, null)).stored();
    store.markGraphAdopted(p.id(), adopted.id());

    GraphAdoptionResult r = service.adopt(p.id(), List.of(task, adopted), IngestProgressListener.noop());

    assertEquals(0, r.memoriesScanned());
    assertEquals(GraphAdoptionResult.EMPTY, r);
  }

  @Test
  void adoptReportsProgressUnderTheGraphPhase() {
    Profile p = seed("ga-phase", "alpha beta one", "delta epsilon two", "eta theta three");
    List<String> phases = new ArrayList<>();
    List<Integer> ticks = new ArrayList<>();

    service.adopt(p.id(), store.listMemories(p.id(), null, null), (phase, done, total) -> {
      phases.add(phase);
      ticks.add(done);
      assertEquals(3, total);
    });

    assertTrue(phases.stream().allMatch("graph"::equals));
    assertEquals(3, ticks.getLast());
  }

  @Test
  void providerLostDuringExtractionAttachesNothing() {
    FakeModelGateway losing = new FakeModelGateway() {
      @Override
      public List<GraphFragment> extractGraphAll(List<String> contents) {
        List<GraphFragment> fragments = super.extractGraphAll(contents);
        setUnavailable(true);
        return fragments;
      }
    };
    GraphAdoptionService losingService = new GraphAdoptionService(store, losing, props(1));
    Profile p = seed("ga-lost", "alpha beta one", "delta epsilon two", "eta theta three");
    List<Memory> all = store.listMemories(p.id(), null, null);

    assertThrows(ModelUnavailableException.class,
      () -> losingService.adopt(p.id(), all, IngestProgressListener.noop()));

    assertEquals(3L, store.countGraphOrphans(p.id()), "nothing stamped graph_adopted_at");
  }

  @Test
  void adoptFailsClosedBeforeExtractionWhenProviderIsDown() {
    Profile p = seed("ga-down", "alpha beta one");
    model.setUnavailable(true);

    assertThrows(ModelUnavailableException.class,
      () -> service.adopt(p.id(), store.listMemories(p.id(), null, null), IngestProgressListener.noop()));

    assertEquals(1L, store.countGraphOrphans(p.id()));
  }

  @Test
  void adoptFailsClosedWhenTheProviderDoesNotServeTheExtractionModel() {
    Profile p = seed("ga-no-model", "alpha beta one", "delta epsilon two");
    model.setExtractionModelMissing(true);

    assertThrows(ModelUnavailableException.class,
      () -> service.adopt(p.id(), store.listMemories(p.id(), null, null), IngestProgressListener.noop()));

    assertEquals(2L, store.countGraphOrphans(p.id()), "nothing stamped graph_adopted_at");
  }

  @Test
  void theExtractionModelLostDuringExtractionAttachesNothing() {
    FakeModelGateway losing = new FakeModelGateway() {
      @Override
      public List<GraphFragment> extractGraphAll(List<String> contents) {
        setExtractionModelMissing(true);
        return super.extractGraphAll(contents);
      }
    };
    GraphAdoptionService losingService = new GraphAdoptionService(store, losing, props(1));
    Profile p = seed("ga-model-lost", "alpha beta one", "delta epsilon two", "eta theta three");

    assertThrows(ModelUnavailableException.class,
      () -> losingService.adopt(p.id(), store.listMemories(p.id(), null, null), IngestProgressListener.noop()));

    assertEquals(3L, store.countGraphOrphans(p.id()), "nothing stamped graph_adopted_at");
  }

  @Test
  void onboardingAndHarvestAdoptionStillNeedOnlyAReachableProvider() {
    seed("ga-reachable", "alpha beta one");
    store.store(store.getOrCreateProfile("ga-reachable").id(), Memory.of(MemoryType.FACT, "onboard gamma delta",
      ContentIngestor.SESSION_ID, null, null));
    model.setExtractionModelMissing(true);

    // Unchanged by sleep's stronger check: both passes run, as they did before it.
    assertEquals(1, service.adoptSessionOrphans("ga-reachable", sessions(1), IngestProgressListener.noop())
      .memoriesScanned());
    assertEquals(1, service.adoptOnboardingOrphans("ga-reachable", IngestProgressListener.noop()).memoriesScanned());
  }

  @Test
  void graphOrphanIdsReturnsOnlyTheMatchingSubset() {
    Profile p = store.getOrCreateProfile("ga-ids");
    Memory orphan = store.store(p.id(), Memory.of(MemoryType.FACT, "alpha beta orphan", "s0", null, null)).stored();
    Memory adopted = store.store(p.id(), Memory.of(MemoryType.FACT, "delta epsilon adopted", "s1", null, null)).stored();
    Memory task = store.store(p.id(), Memory.of(MemoryType.TASK, "eta theta task", "s2", null, null)).stored();
    store.markGraphAdopted(p.id(), adopted.id());

    assertEquals(java.util.Set.of(orphan.id()),
      store.graphOrphanIds(p.id(), List.of(orphan.id(), adopted.id(), task.id(), "missing")));
    assertEquals(java.util.Set.of(), store.graphOrphanIds(p.id(), List.of()));
  }
}
