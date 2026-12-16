package dev.alvo.pieria.api.controller;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.api.conversion.SleepRunResponseConverter;
import dev.alvo.pieria.api.error.GlobalExceptionHandler;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.SleepProperties;
import dev.alvo.pieria.config.VerifyMode;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.wiki.WikiTestSupport;
import dev.alvo.pieria.domain.graph.GraphFragment;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.graph.GraphAdoptionService;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.sleep.ClusterStage;
import dev.alvo.pieria.sleep.ContradictionStage;
import dev.alvo.pieria.sleep.SleepActivityTracker;
import dev.alvo.pieria.sleep.SleepRunner;
import dev.alvo.pieria.sleep.SleepService;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import dev.alvo.pieria.task.TaskRegistry;
import dev.alvo.pieria.task.TaskStatus;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@link SleepController} over the real {@link SleepService}, a temp SQLite store and a real task
 * registry: routing, status codes and the response shapes.
 */
class SleepControllerTests {
  private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");

  /** Holds graph extraction open so a sleep stays running until released. */
  private static final class HeldGateway extends FakeModelGateway {
    volatile CountDownLatch hold;

    @Override
    public List<GraphFragment> extractGraphAll(List<String> contents) {
      CountDownLatch latch = hold;
      if (latch != null) {
        try {
          latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      return super.extractGraphAll(contents);
    }
  }

  private Path dbFile;
  private HikariDataSource dataSource;
  private SqliteMemoryStore store;
  private TaskRegistry tasks;
  private HeldGateway model;
  private MockMvc mvc;
  private String pid;

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-sleepctl-test-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    store = new SqliteMemoryStore(JdbcClient.create(dataSource));
    tasks = new TaskRegistry();
    model = new HeldGateway();
    pid = store.getOrCreateProfile("p").id();

    // Clusters off: a run would otherwise follow a cluster run for the configured half hour.
    SleepProperties sleep = new SleepProperties(true, 500, 20, 25, false, 15, 300_000L, 8, 6000, 500, 8, 0);
    PieriaProperties props = new PieriaProperties(null, null,
      new PieriaProperties.Model(null, null, null),
      new PieriaProperties.Ingestion(10000, 2, 4, VerifyMode.ALWAYS,
        1, 0, 0, false, 3, 3, 32, 5, false, 5000, true, 0.70),
      null, null);
    EffectiveConfigResolver config = new EffectiveConfigResolver(props, store, WikiProperties.DEFAULT, sleep);
    SleepRunner runner = new SleepRunner(store, new GraphAdoptionService(store, model, sleep),
      new ContradictionStage(store, model, sleep), new ClusterStage(store), WikiTestSupport.stage(store, model, config), config);
    JsonMapper mapper = JsonMapper.builder().build();
    SleepService service = new SleepService(store, tasks, runner, model, config, new SleepActivityTracker(), mapper);
    mvc = MockMvcBuilders.standaloneSetup(new SleepController(service, new SleepRunResponseConverter(mapper)))
      .setControllerAdvice(new GlobalExceptionHandler())
      .build();
  }

  @AfterEach
  void tearDown() throws Exception {
    dataSource.close();
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-wal"));
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-shm"));
  }

  private void seed(int count) {
    for (int i = 0; i < count; i++) {
      store.insertMemory(pid, new Memory(null, "s", MemoryType.FACT, "alpha" + i + " beta" + i + " gamma", null,
        null, false, "{}", null, BASE.plusSeconds(i)));
    }
  }

  private void awaitSucceeded(String taskId) throws InterruptedException {
    UUID id = UUID.fromString(taskId);
    for (int i = 0; i < 200; i++) {
      if (tasks.find(id).orElseThrow().status() != TaskStatus.RUNNING) {
        assertThat(tasks.find(id).orElseThrow().status()).isEqualTo(TaskStatus.SUCCEEDED);
        return;
      }
      Thread.sleep(50);
    }
    throw new AssertionError("task did not finish in time");
  }

  private String start(String query) throws Exception {
    String body = mvc.perform(post("/v1/profiles/p/sleep/async" + query))
      .andExpect(status().isAccepted())
      .andExpect(jsonPath("$.taskId").isNotEmpty())
      .andExpect(jsonPath("$.alreadyRunning", is(false)))
      .andReturn().getResponse().getContentAsString();
    return JsonMapper.builder().build().readTree(body).get("taskId").asString();
  }

  @Test
  void postStartsASleepAndReturnsItsTaskId() throws Exception {
    seed(3);

    String taskId = start("");
    awaitSucceeded(taskId);

    assertThat(tasks.find(UUID.fromString(taskId)).orElseThrow().result().get("memoriesSlept").asInt()).isEqualTo(3);
    assertThat(store.countUnslept(pid, false)).isZero();
  }

  @Test
  void limitIsPassedThrough() throws Exception {
    seed(3);

    awaitSucceeded(start("?limit=1"));

    assertThat(store.countUnslept(pid, false)).isEqualTo(2);
  }

  @Test
  void aSecondPostWhileSleepingIsConflictWithTheRunningTask() throws Exception {
    seed(3);
    model.hold = new CountDownLatch(1);
    String taskId = start("");

    mvc.perform(post("/v1/profiles/p/sleep/async"))
      .andExpect(status().isConflict())
      .andExpect(jsonPath("$.taskId", is(taskId)))
      .andExpect(jsonPath("$.alreadyRunning", is(true)));

    model.hold.countDown();
    awaitSucceeded(taskId);
  }

  @Test
  void anUnknownProfileIsNotFound() throws Exception {
    mvc.perform(post("/v1/profiles/nope/sleep/async")).andExpect(status().isNotFound());
    mvc.perform(get("/v1/profiles/nope/sleep")).andExpect(status().isNotFound());
    mvc.perform(get("/v1/profiles/nope/sleep/runs")).andExpect(status().isNotFound());
  }

  @Test
  void aBadLimitIsABadRequest() throws Exception {
    mvc.perform(post("/v1/profiles/p/sleep/async?limit=0")).andExpect(status().isBadRequest());
  }

  @Test
  void statusShowsCountsAndSettingsAndTheLastRun() throws Exception {
    seed(3);
    mvc.perform(get("/v1/profiles/p/sleep"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.neverSlept", is(3)))
      .andExpect(jsonPath("$.neverSleptCounted", is(3)))
      .andExpect(jsonPath("$.autoEnabled", is(true)))
      .andExpect(jsonPath("$.budget", is(500)))
      .andExpect(jsonPath("$.due", is(false)))
      .andExpect(jsonPath("$.notDueReason", is("below-min-new")))
      .andExpect(jsonPath("$.lastRun").doesNotExist());

    awaitSucceeded(start(""));

    mvc.perform(get("/v1/profiles/p/sleep"))
      .andExpect(jsonPath("$.neverSlept", is(0)))
      .andExpect(jsonPath("$.lastRun.state", is("succeeded")))
      .andExpect(jsonPath("$.lastRun.trigger", is("manual")))
      .andExpect(jsonPath("$.lastRun.result.memoriesSlept", is(3)));
  }

  @Test
  void runsListNewestFirst() throws Exception {
    seed(1);
    awaitSucceeded(start(""));
    seed(2);
    awaitSucceeded(start(""));

    String body = mvc.perform(get("/v1/profiles/p/sleep/runs"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.runs", hasSize(2)))
      .andReturn().getResponse().getContentAsString();
    JsonNode runs = JsonMapper.builder().build().readTree(body).get("runs");
    assertThat(Instant.parse(runs.get(0).get("startedAt").asString()))
      .isAfterOrEqualTo(Instant.parse(runs.get(1).get("startedAt").asString()));

    mvc.perform(get("/v1/profiles/p/sleep/runs?limit=1")).andExpect(jsonPath("$.runs", hasSize(1)));
  }
}
