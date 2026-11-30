package dev.alvo.pieria.storage;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.domain.sleep.SleepRun;
import dev.alvo.pieria.domain.sleep.SleepStamp;
import dev.alvo.pieria.domain.sleep.SleepTrigger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Sleep stamps on memories and the sleep run history, over a real temp-file SQLite store. */
class SqliteSleepStoreTests {

  private Path dbFile;
  private HikariDataSource dataSource;
  private JdbcClient jdbc;
  private SqliteMemoryStore store;

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-sleep-store-test-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    jdbc = JdbcClient.create(dataSource);
    store = new SqliteMemoryStore(jdbc);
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

  /** Store a memory and pin its created_at, so newest-first ordering is deterministic. */
  private String put(Profile p, MemoryType type, String content, String topicKey, Instant createdAt) {
    String id = store.store(p.id(), Memory.of(type, content, "s", topicKey, null)).stored().id();
    jdbc.sql("UPDATE memories SET created_at = ? WHERE id = ?").params(createdAt.toString(), id).update();
    return id;
  }

  private static SleepRun run(String id, String profileId, Instant startedAt) {
    return new SleepRun(id, profileId, SleepTrigger.AUTO, null, startedAt, null, "running",
      500, 0, false, List.of("graph", "contradictions"), null, null);
  }

  @Test
  void findUnsleptIsNewestFirstAndScopedToTheExactProfile() {
    Profile p = store.getOrCreateProfile("sleep-parent");
    Profile child = store.createProfile("sleep-child", p.id());
    Instant base = Instant.parse("2026-01-01T00:00:00Z");
    String m1 = put(p, MemoryType.FACT, "one", null, base);
    String m2 = put(p, MemoryType.FACT, "two", null, base.plusSeconds(10));
    String m3 = put(p, MemoryType.FACT, "three", null, base.plusSeconds(20));
    put(child, MemoryType.FACT, "child only", null, base.plusSeconds(30));

    assertThat(store.findUnslept(p.id(), 10)).extracting(Memory::id).containsExactly(m3, m2, m1);
    assertThat(store.findUnslept(p.id(), 2)).extracting(Memory::id).containsExactly(m3, m2);
    assertThat(store.findUnslept(p.id(), 0)).isEmpty();
  }

  @Test
  void stampSkipsForgottenAndAlreadySleptRows() {
    Profile p = store.getOrCreateProfile("sleep-stamp");
    Instant base = Instant.parse("2026-01-01T00:00:00Z");
    String m1 = put(p, MemoryType.FACT, "one", null, base);
    String m2 = put(p, MemoryType.FACT, "two", null, base.plusSeconds(10));
    String m3 = put(p, MemoryType.FACT, "three", null, base.plusSeconds(20));
    Instant earlier = Instant.parse("2026-02-01T00:00:00Z");
    assertThat(store.stampSlept(p.id(), List.of(m2), earlier, "r0")).isEqualTo(1);
    assertThat(store.forgetMemory(p.id(), m1)).isTrue();

    Instant at = Instant.parse("2026-03-01T00:00:00Z");
    assertThat(store.stampSlept(p.id(), List.of(m1, m2, m3), at, "r1")).isEqualTo(1);

    assertThat(store.sleepStamps(p.id(), List.of(m1, m2, m3))).containsOnlyKeys(m2, m3);
    assertThat(store.sleepStamps(p.id(), List.of(m2)).get(m2)).isEqualTo(new SleepStamp(earlier, "r0"));
    assertThat(store.sleepStamps(p.id(), List.of(m3)).get(m3)).isEqualTo(new SleepStamp(at, "r1"));
    assertThat(store.findMemory(p.id(), m1)).isEmpty();
    assertThat(store.findUnslept(p.id(), 10)).isEmpty();
    assertThat(store.sleepStamps(p.id(), List.of())).isEmpty();
    assertThat(store.stampSlept(p.id(), List.of(), at, "r2")).isZero();
  }

  @Test
  void countUnsleptModelWorkOnlyIgnoresTasksAndCode() {
    Profile p = store.getOrCreateProfile("sleep-count");
    Instant base = Instant.parse("2026-01-01T00:00:00Z");
    put(p, MemoryType.FACT, "a fact", null, base);
    put(p, MemoryType.TASK, "a task", null, base.plusSeconds(1));
    put(p, MemoryType.FACT, "a code file", "code:file:Foo.java", base.plusSeconds(2));

    assertThat(store.countUnslept(p.id(), false)).isEqualTo(3);
    assertThat(store.countUnslept(p.id(), true)).isEqualTo(1);
  }

  @Test
  void runLifecycleAndLastCompletedIgnoresWokeEarly() {
    Profile p = store.getOrCreateProfile("sleep-runs");
    Instant t1 = Instant.parse("2026-01-01T00:00:00Z");
    Instant t2 = t1.plusSeconds(3600);
    store.insertSleepRun(run("r1", p.id(), t1));
    assertThat(store.lastCompletedSleep(p.id())).isEmpty();
    store.finishSleepRun("r1", "succeeded", t1.plusSeconds(60), 7, false, "{\"ok\":true}", null);
    store.insertSleepRun(run("r2", p.id(), t2));
    store.finishSleepRun("r2", "succeeded", t2.plusSeconds(60), 3, true, null, null);

    assertThat(store.lastCompletedSleep(p.id())).contains(t1);
    List<SleepRun> runs = store.sleepRuns(p.id(), 10);
    assertThat(runs).extracting(SleepRun::id).containsExactly("r2", "r1");
    assertThat(store.sleepRuns(p.id(), 1)).extracting(SleepRun::id).containsExactly("r2");

    SleepRun first = runs.get(1);
    assertThat(first.state()).isEqualTo("succeeded");
    assertThat(first.trigger()).isEqualTo(SleepTrigger.AUTO);
    assertThat(first.startedAt()).isEqualTo(t1);
    assertThat(first.finishedAt()).isEqualTo(t1.plusSeconds(60));
    assertThat(first.limitApplied()).isEqualTo(500);
    assertThat(first.memoriesSlept()).isEqualTo(7);
    assertThat(first.wokeEarly()).isFalse();
    assertThat(first.stages()).containsExactly("graph", "contradictions");
    assertThat(first.result()).isEqualTo("{\"ok\":true}");
    assertThat(first.error()).isNull();
    assertThat(runs.get(0).wokeEarly()).isTrue();
  }

  @Test
  void limitAppliedRoundTripsNullAndValue() {
    Profile p = store.getOrCreateProfile("sleep-limit");
    Instant t1 = Instant.parse("2026-01-01T00:00:00Z");
    store.insertSleepRun(new SleepRun("unlimited", p.id(), SleepTrigger.MANUAL, "task-1", t1, null, "running",
      null, 0, false, List.of(), null, null));
    store.insertSleepRun(new SleepRun("limited", p.id(), SleepTrigger.AUTO, null, t1.plusSeconds(1), null,
      "running", 25, 0, false, List.of(), null, null));

    List<SleepRun> runs = store.sleepRuns(p.id(), 10);

    assertThat(runs).extracting(SleepRun::id).containsExactly("limited", "unlimited");
    assertThat(runs.get(0).limitApplied()).isEqualTo(25);
    assertThat(runs.get(1).limitApplied()).isNull();
    assertThat(runs.get(1).taskId()).isEqualTo("task-1");
  }

  @Test
  void interruptMarksOnlyRunningRows() {
    Profile p = store.getOrCreateProfile("sleep-interrupt");
    Instant t1 = Instant.parse("2026-01-01T00:00:00Z");
    store.insertSleepRun(run("running", p.id(), t1));
    store.insertSleepRun(run("done", p.id(), t1.plusSeconds(1)));
    store.finishSleepRun("done", "succeeded", t1.plusSeconds(5), 1, false, null, null);

    Instant at = Instant.parse("2026-01-02T00:00:00Z");
    assertThat(store.interruptRunningSleepRuns(at)).isEqualTo(1);

    List<SleepRun> runs = store.sleepRuns(p.id(), 10);
    SleepRun interrupted = runs.stream().filter(r -> r.id().equals("running")).findFirst().orElseThrow();
    assertThat(interrupted.state()).isEqualTo("interrupted");
    assertThat(interrupted.finishedAt()).isEqualTo(at);
    SleepRun done = runs.stream().filter(r -> r.id().equals("done")).findFirst().orElseThrow();
    assertThat(done.state()).isEqualTo("succeeded");
    assertThat(store.interruptRunningSleepRuns(at)).isZero();
  }

  @Test
  void deletingAProfileDeletesItsSleepRuns() {
    Profile p = store.getOrCreateProfile("sleep-delete");
    store.insertSleepRun(run("r1", p.id(), Instant.parse("2026-01-01T00:00:00Z")));

    store.deleteProfile(p.id());

    assertThat(jdbc.sql("SELECT COUNT(*) FROM sleep_runs").query(Integer.class).single()).isZero();
  }

  @Test
  void triggerWireValuesRoundTrip() {
    assertThat(SleepTrigger.AUTO.wire()).isEqualTo("auto");
    assertThat(SleepTrigger.MANUAL.wire()).isEqualTo("manual");
    assertThat(SleepTrigger.fromWire("manual")).isEqualTo(SleepTrigger.MANUAL);
  }
}
