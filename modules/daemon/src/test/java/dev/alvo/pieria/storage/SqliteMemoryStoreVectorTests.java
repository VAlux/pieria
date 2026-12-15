package dev.alvo.pieria.storage;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.api.request.RecallMode;
import dev.alvo.pieria.config.DataSourceConfig.VecCapability;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.VerifyMode;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.model.slots.ModelSlotRegistry;
import dev.alvo.pieria.model.slots.ProviderDialect;
import dev.alvo.pieria.model.slots.TestRegistry;
import dev.alvo.pieria.storage.MemoryStore.StoreOutcome;
import dev.alvo.pieria.testsupport.VecExtension;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * sqlite-vec index behavior. Every assertion that depends on the native extension calls
 * {@link VecExtension#requireLoaded(boolean)}, which <em>fails</em> when the extension is missing
 * rather than skipping — see that class for why a skip was the wrong default.
 */
class SqliteMemoryStoreVectorTests {

  private static final int DIM = 4;

  private Path dbFile;
  private HikariDataSource dataSource;
  private JdbcClient jdbc;
  private SqliteMemoryStore store;
  private VecCapability cap;

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-vec-test-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath() + "?enable_load_extension=true")
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");

    Flyway.configure().dataSource(dataSource).load().migrate();

    cap = new VecCapability();
    boolean loaded = tryLoadVec(cap);

    jdbc = JdbcClient.create(dataSource);
    PieriaProperties props = properties(DIM, true);
    store = new SqliteMemoryStore(jdbc, cap, props);

    if (loaded) {
      // Mirror what SqliteVectorIndex does at startup, using the test embedding width.
      jdbc.sql("CREATE VIRTUAL TABLE IF NOT EXISTS memories_vec USING vec0("
        + "memory_id TEXT PRIMARY KEY, embedding FLOAT[" + DIM + "])").update();
    }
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

  /**
   * Mirrors {@code DataSourceConfig.firstLoadableSql}: the bundled extension is tried first by
   * absolute path, with the bare entry-point names kept only as a fallback for machines that have
   * the library on the OS extension search path. Loading by bare name alone never resolves from
   * Gradle's working directory, which is what silently disabled this whole suite.
   */
  private boolean tryLoadVec(VecCapability cap) {
    List<String> argLists = new ArrayList<>();
    VecExtension.locate().ifPresent(path -> argLists.add("'" + path + "'"));
    argLists.addAll(List.of("'vec0'", "'vec'", "'sqlite_vec'", "'vec0', 'sqlite3_vec_init'"));
    try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
      boolean ok = false;
      for (String args : argLists) {
        try {
          st.execute("SELECT load_extension(" + args + ")");
          ok = true;
          break;
        } catch (Exception ignored) {
          // try next candidate
        }
      }
      if (ok) {
        try (var rs = st.executeQuery("SELECT vec_version()")) {
          if (rs.next()) {
            markLoaded(cap);
            return true;
          }
        }
      }
    } catch (Exception ignored) {
      // Extension unavailable; VecExtension.requireLoaded turns that into a failure.
    }
    return false;
  }

  /** VecCapability.markLoaded is package-private to config; set it reflectively from the test. */
  private static void markLoaded(VecCapability cap) {
    try {
      var m = VecCapability.class.getDeclaredMethod("markLoaded");
      m.setAccessible(true);
      m.invoke(cap);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private static PieriaProperties properties(int dimension, boolean vectorEnabled) {
    // Build via the canonical record constructor with sensible defaults for unused groups.
    Constructor<?> ctor = PieriaProperties.class.getDeclaredConstructors()[0];
    try {
      return new PieriaProperties(
        new PieriaProperties.Daemon("127.0.0.1", 8077),
        new PieriaProperties.Db("ignored"),
        new PieriaProperties.Model(null, null, null),
        new PieriaProperties.Ingestion(10000, 2, 4, VerifyMode.ALWAYS,
          1, 0, 0, false, 3, 3, 32, 5, true, 5000, true, 0.70),
        new PieriaProperties.Retrieval(vectorEnabled, 60, 3.0, 1.0, 1.0, 1.0, 0.5, 1.0, 2, 20, 8, 10, 3000, 0.0, 0.0, 2, 20, 8, "heuristic", RecallMode.SYNTHESIZED, 0.60, 0.78,
          false, 0.4, true, 30, 400, 4000L, 1.0),
      null);
    } catch (Throwable t) {
      throw new IllegalStateException("PieriaProperties shape changed; update this test", t);
    }
  }

  private static ModelSlotRegistry models(String embeddingModel) {
    return TestRegistry.with("http://localhost:11434", ProviderDialect.OPENAI, embeddingModel, DIM);
  }

  private float[] vec(float a, float b, float c, float d) {
    return new float[] {a, b, c, d};
  }

  @Test
  void changingModelsAtTheSameWidthInvalidatesAndRequeuesVectors() {
    VecExtension.requireLoaded(store.isVectorSearchAvailable());
    var transactions = new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource);
    ModelSlotRegistry oldModels = models("embed");
    new SqliteVectorIndex(jdbc, cap, oldModels, store, transactions).initialize();
    Profile profile = store.getOrCreateProfile("new-model");
    String id = store.store(profile.id(), Memory.of(MemoryType.FACT, "Needs new vector", "s", null, null)).stored().id();
    store.completeVectorization(id, vec(1f, 0f, 0f, 0f));
    new SqliteVectorIndex(jdbc, cap, oldModels, store, transactions).initialize();
    assertTrue(store.embeddingsFor(profile.id(), List.of(id)).containsKey(id));

    new SqliteVectorIndex(jdbc, cap, models("different-model"), store, transactions).initialize();

    assertTrue(store.embeddingsFor(profile.id(), List.of(id)).isEmpty());
    assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM memories_vec").query(Integer.class).single());
    assertEquals(id, store.drainOutbox(1).getFirst().memoryId());
    store.upsertEmbedding(id, vec(0f, 1f, 0f, 0f));
    assertEquals(1, vecRows(id));
  }

  @Test
  void embeddingProviderChangeWithSameModelKeepsVectors() {
    VecExtension.requireLoaded(store.isVectorSearchAvailable());
    var transactions = new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource);
    new SqliteVectorIndex(jdbc, cap, models("embed"), store, transactions).initialize();
    Profile profile = store.getOrCreateProfile("provider-move");
    String id = store.store(profile.id(), Memory.of(MemoryType.FACT, "Keeps its vector", "s", null, null)).stored().id();
    store.completeVectorization(id, vec(1f, 0f, 0f, 0f));

    ModelSlotRegistry moved = TestRegistry.with("https://other.example/v1", ProviderDialect.OPENAI, "embed", DIM);
    new SqliteVectorIndex(jdbc, cap, moved, store, transactions).initialize();

    assertTrue(store.embeddingsFor(profile.id(), List.of(id)).containsKey(id));
    assertEquals(1, vecRows(id));
    assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM vectorization_outbox").query(Integer.class).single());
  }

  @Test
  void acknowledgedWidthChangeRebuildsAtNewWidth() {
    VecExtension.requireLoaded(store.isVectorSearchAvailable());
    var transactions = new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource);
    new SqliteVectorIndex(jdbc, cap, models("embed"), store, transactions).initialize();
    Profile profile = store.getOrCreateProfile("width-change");
    String id = store.store(profile.id(), Memory.of(MemoryType.FACT, "Gets re-embedded", "s", null, null)).stored().id();
    store.completeVectorization(id, vec(1f, 0f, 0f, 0f));

    ModelSlotRegistry promoted = TestRegistry.started(withPendingEmbedding("wide-embed", 768));
    assertNotNull(promoted.previousEmbeddingIfPromoted());
    new SqliteVectorIndex(jdbc, cap, promoted, store, transactions).initialize();

    String ddl = jdbc.sql("SELECT sql FROM sqlite_master WHERE name = 'memories_vec'").query(String.class).single();
    assertTrue(ddl.contains("FLOAT[768]"), ddl);
    assertEquals(id, store.drainOutbox(1).getFirst().memoryId());
    assertTrue(store.embeddingsFor(profile.id(), List.of(id)).isEmpty());
  }

  // An install upgraded from settings in the config file: the first start saves the shipped local
  // provider, and nothing records which model built the old index. Refusing to start would leave the
  // person no way to reach the slot the error points at.
  @Test
  void anIndexOlderThanTheDefaultProviderSavedThisStartIsRebuilt() {
    VecExtension.requireLoaded(store.isVectorSearchAvailable());
    var transactions = new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource);
    new SqliteVectorIndex(jdbc, cap, models("embed"), store, transactions).initialize();
    Profile profile = store.getOrCreateProfile("upgrade");
    String id = store.store(profile.id(), Memory.of(MemoryType.FACT, "Embedded by the old model", "s", null, null))
      .stored().id();
    store.completeVectorization(id, vec(1f, 0f, 0f, 0f));

    ModelSlotRegistry seededNow = TestRegistry.seeded();
    new SqliteVectorIndex(jdbc, cap, seededNow, store, transactions).initialize();

    String ddl = jdbc.sql("SELECT sql FROM sqlite_master WHERE name = 'memories_vec'").query(String.class).single();
    assertTrue(ddl.contains("FLOAT[1024]"), ddl);
    assertEquals(id, store.drainOutbox(1).getFirst().memoryId());
    assertTrue(store.embeddingsFor(profile.id(), List.of(id)).isEmpty());
  }

  @Test
  void unexpectedWidthMismatchStillRefusesToStart() {
    VecExtension.requireLoaded(store.isVectorSearchAvailable());
    var transactions = new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource);
    ModelSlotRegistry wide = TestRegistry.with("http://localhost:11434", ProviderDialect.OPENAI, "embed", 768);
    assertNull(wide.previousEmbeddingIfPromoted());

    var failure = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
      () -> new SqliteVectorIndex(jdbc, cap, wide, store, transactions).initialize());

    assertTrue(failure.getMessage().contains("the embedding slot"), failure.getMessage());
  }

  private static dev.alvo.pieria.model.slots.InMemoryProviderRepository withPendingEmbedding(String model, int dimension) {
    var repo = new dev.alvo.pieria.model.slots.InMemoryProviderRepository();
    var provider = new dev.alvo.pieria.model.slots.ProviderConnection("test", "test-provider", ProviderDialect.OPENAI,
      "http://localhost:11434", "test-key", "2024-10-21", 4);
    repo.seed(provider, List.of(
      new dev.alvo.pieria.model.slots.ModelAssignment(dev.alvo.pieria.model.slots.Slot.SMALL,
        dev.alvo.pieria.model.slots.SlotRole.PRIMARY, "test", "small", "none", "", 0.0, 0.0, null),
      new dev.alvo.pieria.model.slots.ModelAssignment(dev.alvo.pieria.model.slots.Slot.BIG,
        dev.alvo.pieria.model.slots.SlotRole.PRIMARY, "test", "large", "none", "", 0.0, 0.0, null),
      new dev.alvo.pieria.model.slots.ModelAssignment(dev.alvo.pieria.model.slots.Slot.EMBEDDING,
        dev.alvo.pieria.model.slots.SlotRole.PRIMARY, "test", "embed", "", "", 0.0, 0.0, DIM)));
    repo.putAssignment(new dev.alvo.pieria.model.slots.ModelAssignment(dev.alvo.pieria.model.slots.Slot.EMBEDDING,
      dev.alvo.pieria.model.slots.SlotRole.PRIMARY, "test", model, "", "", 0.0, 0.0, dimension), true);
    return repo;
  }

  // Startup runs before the HTTP port binds, so it must not scan the store for missing vectors:
  // that scan waits for the daemon to be serving.
  @Test
  void startupLeavesTheBackfillUntilTheDaemonIsServing() {
    VecExtension.requireLoaded(store.isVectorSearchAvailable());
    var transactions = new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource);
    var index = new SqliteVectorIndex(jdbc, cap, models("embed"), store, transactions);
    index.initialize();
    Profile profile = store.getOrCreateProfile("late-backfill");
    String id = store.store(profile.id(), Memory.of(MemoryType.FACT, "Backfill after start", "s", null, null)).stored().id();
    jdbc.sql("UPDATE memories SET embedding = ? WHERE id = ?").params(encodeForTest(vec(1f, 0f, 0f, 0f)), id).update();

    index.initialize();
    assertEquals(0, vecRows(id));

    index.backfillAfterStartup();
    assertEquals(1, vecRows(id));
  }

  private int vecRows(String memoryId) {
    return jdbc.sql("SELECT COUNT(*) FROM memories_vec WHERE memory_id = ?").param(memoryId).query(Integer.class).single();
  }

  @Test
  void capabilityReflectsExtensionAndFlag() {
    // The extension is required, and this store was constructed with vector-enabled = true, so the
    // capability must be on. Previously this branched on the very flag it meant to check, which made
    // it pass either way.
    VecExtension.requireLoaded(store.isVectorSearchAvailable());
    assertTrue(store.isVectorSearchAvailable());
  }

  @Test
  void upsertThenVectorSearchReturnsNearest() {
    VecExtension.requireLoaded(store.isVectorSearchAvailable());
    Profile p = store.getOrCreateProfile("vec-a");

    StoreOutcome near = store.store(p.id(), Memory.of(MemoryType.FACT, "near memory", "s1", "k.near", null));
    StoreOutcome far = store.store(p.id(), Memory.of(MemoryType.FACT, "far memory", "s2", "k.far", null));
    store.completeVectorization(near.stored().id(), vec(1f, 0f, 0f, 0f));
    store.completeVectorization(far.stored().id(), vec(0f, 0f, 0f, 1f));

    List<Memory> hits = store.vectorSearch(p.id(), vec(0.9f, 0.1f, 0f, 0f), 10);
    assertFalse(hits.isEmpty());
    assertEquals(near.stored().id(), hits.get(0).id());
  }

  @Test
  void semanticClaimHitFindsEligibleClusterWithoutLexicalOverlap() {
    VecExtension.requireLoaded(store.isVectorSearchAvailable());
    Profile p=store.getOrCreateProfile("claim-vector");
    var members=new ArrayList<dev.alvo.pieria.cluster.ClusterRepository.Member>();
    var sources=new ArrayList<dev.alvo.pieria.cluster.ClusterRepository.Source>();
    for(int i=0;i<3;i++) {
      Memory memory=store.store(p.id(),Memory.of(MemoryType.FACT,"writer detail "+i,
        "s"+i,"claim-test:"+i,null)).stored();
      members.add(new dev.alvo.pieria.cluster.ClusterRepository.Member("memory",memory.id()));
      String revision=jdbc.sql("SELECT id FROM assertion_revisions WHERE memory_id=?")
        .param(memory.id()).query(String.class).single();
      sources.add(new dev.alvo.pieria.cluster.ClusterRepository.Source(memory.id(),revision));
    }
    var group=store.writeClusters(repo->repo.create(p.id(),"Writer model","writer model",members,"test"));
    String fingerprint=store.readClusters(repo->repo.fingerprint(p.id(),group.id()));
    store.writeClusters(repo->repo.publish(p.id(),group.id(),group.revision(),fingerprint,
      "One writer coordinates storage.",List.of(new dev.alvo.pieria.cluster.ClusterRepository.Claim(
        "One writer coordinates storage.",sources,sources)),"fake","v1","{}","test",
      List.of(vec(1f,0f,0f,0f)),new dev.alvo.pieria.model.slots.ServedBy(dev.alvo.pieria.model.slots.Slot.BIG,
        dev.alvo.pieria.model.slots.SlotRole.PRIMARY,"fake","fake-large")));

    var snapshot=store.temporalSnapshot(null,null);
    assertEquals(1,store.searchClusterClaims(p.id(),"unrelated",vec(1f,0f,0f,0f),
      snapshot,false,10).size());
    assertTrue(store.searchClusterClaims(p.id(),"unrelated",vec(0f,0f,0f,1f),
      snapshot,false,10).isEmpty());
  }

  @Test
  void supersessionRemovesVectorFromResults() {
    VecExtension.requireLoaded(store.isVectorSearchAvailable());
    Profile p = store.getOrCreateProfile("vec-supersede");

    StoreOutcome first = store.store(p.id(), Memory.of(MemoryType.FACT, "lives in Berlin", "s1", "location", null));
    store.completeVectorization(first.stored().id(), vec(1f, 0f, 0f, 0f));
    assertEquals(1, store.vectorSearch(p.id(), vec(1f, 0f, 0f, 0f), 10).size());

    StoreOutcome second = store.store(p.id(), Memory.of(MemoryType.FACT, "lives in Munich", "s2", "location", null));
    store.completeVectorization(second.stored().id(), vec(0f, 1f, 0f, 0f));

    // The superseded vector must be gone; only the new one remains.
    List<Memory> hits = store.vectorSearch(p.id(), vec(1f, 0f, 0f, 0f), 10);
    assertEquals(1, hits.size());
    assertEquals(second.stored().id(), hits.get(0).id());
  }

  @Test
  void forgetRemovesVectorFromResults() {
    VecExtension.requireLoaded(store.isVectorSearchAvailable());
    Profile p = store.getOrCreateProfile("vec-forget");
    StoreOutcome s = store.store(p.id(), Memory.of(MemoryType.FACT, "ephemeral", "s1", null, null));
    store.completeVectorization(s.stored().id(), vec(1f, 0f, 0f, 0f));
    assertEquals(1, store.vectorSearch(p.id(), vec(1f, 0f, 0f, 0f), 10).size());

    store.forgetMemory(p.id(), s.stored().id());
    assertTrue(store.vectorSearch(p.id(), vec(1f, 0f, 0f, 0f), 10).isEmpty());
  }

  @Test
  void tasksNeverAppearInVectorResults() {
    VecExtension.requireLoaded(store.isVectorSearchAvailable());
    Profile p = store.getOrCreateProfile("vec-task");
    // Tasks are not enqueued for vectorization, but force a vec row defensively to prove the query
    // filters them out even if one ever leaked in.
    StoreOutcome task = store.store(p.id(), Memory.of(MemoryType.TASK, "buy milk", "s1", "todo", null));
    store.upsertEmbedding(task.stored().id(), vec(1f, 0f, 0f, 0f));

    assertTrue(store.vectorSearch(p.id(), vec(1f, 0f, 0f, 0f), 10).isEmpty());
  }

  @Test
  void temporalRankingFiltersBeforeLimitAtFiveAndFiftyThousandRows() {
    VecExtension.requireLoaded(store.isVectorSearchAvailable());
    for (int size : new int[]{5_000, 50_000}) {
      Profile p = store.getOrCreateProfile("temporal-scale-" + size);
      jdbc.sql("WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < ?) "
          + "INSERT INTO memories(id, profile_id, type, content, payload, created_at, embedding) "
          + "SELECT ? || i, ?, 'fact', 'fixture temporal memory ' || i, '{}', '2020-01-01T00:00:00Z', "
          + "CASE WHEN i <= ? THEN ? ELSE ? END FROM n")
        .params(size, p.id() + ":", p.id(), size - 50, encodeForTest(vec(0f, 0f, 0f, 0f)),
          encodeForTest(vec(10f, 0f, 0f, 0f))).update();
      jdbc.sql("INSERT INTO memory_assertions(id, profile_id, source_occurrence, fact_group) "
          + "SELECT id, profile_id, id, id FROM memories WHERE profile_id = ?").param(p.id()).update();
      jdbc.sql("INSERT INTO assertion_revisions(id, assertion_id, memory_id, valid_from, recorded_from, from_sequence) "
          + "SELECT id, id, id, '2020-01-01T00:00:00.000000000Z', '2020-01-01T00:00:00.000000000Z', 0 "
          + "FROM memories WHERE profile_id = ?").param(p.id()).update();
      jdbc.sql("INSERT INTO validity_segments(revision_id, profile_id, fact_group, valid_from, valid_to, recorded_from, from_sequence) "
          + "SELECT id, profile_id, id, '2020-01-01T00:00:00.000000000Z', "
          + "CASE WHEN CAST(substr(id, length(?) + 2) AS INTEGER) <= ? THEN '2021-01-01T00:00:00.000000000Z' ELSE NULL END, "
          + "'2020-01-01T00:00:00.000000000Z', 0 FROM memories WHERE profile_id = ?")
        .params(p.id(), size - 50, p.id()).update();
      var current = store.temporalSnapshot(null, null);
      var historical = store.temporalSnapshot("2020-06-01T00:00:00Z", null);
      for (var snapshot : List.of(current, historical)) {
        long[] elapsed = new long[5];
        for (int run = 0; run < elapsed.length; run++) {
          long started = System.nanoTime();
          var hits = store.atSnapshot(snapshot, () -> store.vectorSearch(p.id(), vec(0f, 0f, 0f, 0f), 10));
          elapsed[run] = System.nanoTime() - started;
          assertEquals(10, hits.size(), "ineligible nearest vectors must not starve the limit");
          if (snapshot == current) assertTrue(hits.stream().allMatch(m -> Integer.parseInt(m.id().substring(p.id().length() + 1)) > size - 50));
        }
        Arrays.sort(elapsed);
        System.out.printf("TEMPORAL_BENCH rows=%d dimensions=4 mode=%s median_ms=%.3f max_ms=%.3f%n",
          size, snapshot == current ? "current" : "historical", elapsed[2] / 1e6, elapsed[4] / 1e6);
      }
    }
  }

  @Test
  void backfillPopulatesVecFromExistingBlobs() {
    VecExtension.requireLoaded(store.isVectorSearchAvailable());
    Profile p = store.getOrCreateProfile("vec-backfill");
    StoreOutcome s = store.store(p.id(), Memory.of(MemoryType.FACT, "backfill me", "s1", null, null));
    // Write only the BLOB (simulate a Phase-2 row) by going around the vec upsert.
    jdbc.sql("UPDATE memories SET embedding = ? WHERE id = ?")
      .params(encodeForTest(vec(1f, 0f, 0f, 0f)), s.stored().id())
      .update();
    jdbc.sql("DELETE FROM memories_vec WHERE memory_id = ?").param(s.stored().id()).update();
    assertEquals(1, store.vectorSearch(p.id(), vec(1f, 0f, 0f, 0f), 10).size());

    int n = store.backfillVectors();
    assertEquals(1, n);
    assertEquals(1, store.vectorSearch(p.id(), vec(1f, 0f, 0f, 0f), 10).size());
  }

  // Backs the retrieval-side semantic duplicate collapse, which needs the raw vectors rather than a
  // KNN. Reads the BLOB column directly, so unlike vectorSearch it does not need the vec extension.
  @Test
  void embeddingsForReturnsStoredVectorsRoundTripped() {
    Profile p = store.getOrCreateProfile("vec-embeddings");
    StoreOutcome a = store.store(p.id(), Memory.of(MemoryType.FACT, "vectorized", "s1", "k.a", null));
    StoreOutcome b = store.store(p.id(), Memory.of(MemoryType.FACT, "also vectorized", "s1", "k.b", null));
    StoreOutcome pending = store.store(p.id(), Memory.of(MemoryType.FACT, "not yet", "s1", "k.c", null));
    store.completeVectorization(a.stored().id(), vec(1f, 0f, 0f, 0f));
    store.completeVectorization(b.stored().id(), vec(0f, 1f, 0f, 0f));

    Map<String, float[]> found = store.embeddingsFor(p.id(),
      List.of(a.stored().id(), b.stored().id(), pending.stored().id(), "no-such-id"));

    assertEquals(2, found.size());
    assertArrayEquals(vec(1f, 0f, 0f, 0f), found.get(a.stored().id()));
    assertArrayEquals(vec(0f, 1f, 0f, 0f), found.get(b.stored().id()));
    // A memory awaiting vectorization is absent, not null-mapped — callers must read that as
    // "cannot compare", never as "not similar".
    assertFalse(found.containsKey(pending.stored().id()));
  }

  @Test
  void embeddingsForIsScopedToTheProfile() {
    Profile mine = store.getOrCreateProfile("vec-scope-mine");
    Profile other = store.getOrCreateProfile("vec-scope-other");
    StoreOutcome theirs = store.store(other.id(), Memory.of(MemoryType.FACT, "theirs", "s1", "k", null));
    store.completeVectorization(theirs.stored().id(), vec(1f, 0f, 0f, 0f));

    assertTrue(store.embeddingsFor(mine.id(), List.of(theirs.stored().id())).isEmpty());
  }

  @Test
  void embeddingsForHandlesEmptyAndDuplicateInput() {
    Profile p = store.getOrCreateProfile("vec-empty");
    StoreOutcome a = store.store(p.id(), Memory.of(MemoryType.FACT, "dup input", "s1", "k.a", null));
    store.completeVectorization(a.stored().id(), vec(1f, 0f, 0f, 0f));

    assertTrue(store.embeddingsFor(p.id(), List.of()).isEmpty());
    // Repeats must not multiply the IN-list placeholders past the bound parameters.
    assertEquals(1, store.embeddingsFor(p.id(),
      List.of(a.stored().id(), a.stored().id(), a.stored().id())).size());
  }

  private static byte[] encodeForTest(float[] embedding) {
    java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(embedding.length * Float.BYTES)
      .order(java.nio.ByteOrder.LITTLE_ENDIAN);
    for (float v : embedding) {
      buf.putFloat(v);
    }
    return buf.array();
  }
}
