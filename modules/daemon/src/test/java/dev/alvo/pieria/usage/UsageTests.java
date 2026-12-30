package dev.alvo.pieria.usage;

import dev.alvo.pieria.api.controller.ContextController;
import dev.alvo.pieria.api.controller.UsageController;
import dev.alvo.pieria.api.error.GlobalExceptionHandler;
import dev.alvo.pieria.api.request.RecallMode;
import dev.alvo.pieria.api.request.RevisionRequest;
import dev.alvo.pieria.api.response.ContextResponse;
import dev.alvo.pieria.api.response.UsageResponse;
import dev.alvo.pieria.api.response.UsageResponse.Counts;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.ProfileConfigChanged;
import dev.alvo.pieria.config.ProfileConfigService;
import dev.alvo.pieria.config.TraceProperties;
import dev.alvo.pieria.config.VerifyMode;
import dev.alvo.pieria.config.model.DaemonOverrides;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.retrieval.ContextService;
import dev.alvo.pieria.retrieval.DeterministicQueryAnalyzer;
import dev.alvo.pieria.retrieval.RetrievalService;
import dev.alvo.pieria.storage.NoOpCodeIndexStore;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import dev.alvo.pieria.storage.SqliteUsageStore;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Usage from the request for context to the report, over real storage. */
class UsageTests {
  private static final String REPORTS = "\"usage\":{\"reports\":[\"mentioned\",\"applied\"]}";
  private static final String SILENT = "\"usage\":{}";

  private final Clock clock = mock(Clock.class);
  private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-30T10:00:00Z"));
  private final ObjectMapper json = new ObjectMapper();
  private MockMvc mvc;
  private JdbcClient jdbc;
  private SqliteMemoryStore store;
  private UsageService usage;
  private ProfileConfigService config;
  private Profile root;
  private Profile child;

  @BeforeEach
  void setUp(@TempDir Path temp) {
    when(clock.instant()).thenAnswer(_ -> now.get());
    var ds = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("usage.db") + "?busy_timeout=5000");
    Flyway.configure().dataSource(ds).load().migrate();
    jdbc = JdbcClient.create(ds);
    store = new SqliteMemoryStore(jdbc);
    root = store.createProfile("work", null);
    child = store.createProfile("project", root.id());
    var retrievalConfig = new PieriaProperties.Retrieval(true, 60, 3.0, 1.0, 1.0, 1.0, 0.5, 1.0, 2,
      20, 8, 10, 3000, 0.0, 0.0, 2, 20, 8, "heuristic", RecallMode.SYNTHESIZED, 0.60, 0.78,
      true, 0.4, true, 30, 400, 4000L, 1.0);
    var props = new PieriaProperties(null, null, null,
      new PieriaProperties.Ingestion(10000, 2, 4, VerifyMode.ALWAYS, 1, 0, 0, false, 3, 3, 32, 5, false, 5000, true, 0.70), retrievalConfig, null);
    var resolver = new EffectiveConfigResolver(props, store);
    usage = new UsageService(store, new SqliteUsageStore(jdbc), resolver, new DataSourceTransactionManager(ds), clock);
    config = new ProfileConfigService(store, resolver, event -> usage.onConfigChanged((ProfileConfigChanged) event));
    var retrieval = new RetrievalService(store, new FakeModelGateway() {
      @Override public float[] embed(String text) { throw new IllegalStateException("offline"); }
    }, new DeterministicQueryAnalyzer(), new NoOpCodeIndexStore(), resolver, TraceProperties.defaults());
    mvc = MockMvcBuilders.standaloneSetup(new UsageController(usage),
        new ContextController(new ContextService(store, new NoOpCodeIndexStore(), retrieval, usage, clock)))
      .setControllerAdvice(new GlobalExceptionHandler()).build();
  }

  @AfterEach
  void tearDown() {
    usage.close();
  }

  private void collect(String profile, Boolean on) {
    config.put(profile, new DaemonOverrides(null, null, null, null, null, new DaemonOverrides.Usage(on)));
  }

  private Memory memory(Profile owner, String content) {
    return store.insertMemory(owner.id(), Memory.of(MemoryType.FACT, content, "s", null, null));
  }

  private ResultActions send(MockHttpServletRequestBuilder request, String client) throws Exception {
    return mvc.perform(request.header("X-Pieria-Client", client).contentType("application/json"));
  }

  private ContextResponse ask(String client, String query, String more) throws Exception {
    var body = "{\"query\":\"" + query + "\"" + (more.isEmpty() ? "" : "," + more) + "}";
    return json.readValue(send(post("/v1/profiles/work/context").content(body), client).andExpect(status().isOk())
      .andReturn().getResponse().getContentAsByteArray(), ContextResponse.class);
  }

  private void ack(String client, ContextResponse answer) throws Exception {
    send(post("/v1/profiles/work/context/deliveries/" + answer.deliveryId() + "/ack"), client).andExpect(status().isNoContent());
  }

  private ContextResponse deliver(String client, String query, String more) throws Exception {
    var answer = ask(client, query, more);
    ack(client, answer);
    return answer;
  }

  private ResultActions tell(String client, String receipt, String handle, String signal) throws Exception {
    return send(post("/v1/profiles/work/usage/events").content("{\"receipt\":\"" + receipt + "\",\"events\":[{\"handle\":\"" + handle
      + "\",\"signal\":\"" + signal + "\"}]}"), client);
  }

  private void applied(String client, ContextResponse answer) throws Exception {
    tell(client, answer.deliveryId(), answer.pieces().getFirst().handle(), "applied").andExpect(status().isNoContent());
  }

  private ResultActions open(String client, String handle) throws Exception {
    return send(post("/v1/profiles/work/context/expand").content("{\"handle\":\"" + handle + "\"}"), client);
  }

  private UsageResponse report(String profile) {
    return usage.report(profile, 30);
  }

  private Counts agents(String profile) {
    return report(profile).totals().stream().filter(t -> t.actor().equals("agent")).findFirst().map(UsageResponse.Total::counts).orElse(Counts.NONE);
  }

  private int stored() {
    report("work");
    return jdbc.sql("SELECT COUNT(*) FROM usage_events").query(Integer.class).single();
  }

  @Test
  void collectsNothingUnlessSwitchedOn() throws Exception {
    memory(root, "Cobalt is blue");
    var answer = ask("cli", "cobalt", REPORTS);
    assertThat(answer.deliveryId()).isNull();
    assertThat(answer.measured()).isNull();
    open("cli", answer.pieces().getFirst().handle()).andExpect(status().isOk());

    var unseen = "\"delivery\":\"unseen\",\"sessionId\":\"s\",\"generation\":\"1\"," + REPORTS;
    var first = deliver("cli", "cobalt", unseen);
    assertThat(first.deliveryId()).isNotNull();
    assertThat(first.measured()).isNull();
    tell("cli", first.deliveryId(), first.pieces().getFirst().handle(), "applied").andExpect(status().isNotFound());
    assertThat(ask("cli", "cobalt", unseen).deliveryStatus()).isEqualTo("all_seen");
    assertThat(report("work").enabled()).isFalse();
    assertThat(jdbc.sql("SELECT COUNT(*) FROM usage_events").query(Integer.class).single()).isZero();
  }

  @Test
  void countsReportsOnlyAmongRunsThatCouldReport() throws Exception {
    collect("work", true);
    memory(root, "Cobalt is blue");
    for (int i = 0; i < 6; i++) {
      var answer = deliver("cli", "cobalt", REPORTS);
      if (i < 2) applied("cli", answer);
    }
    for (int i = 0; i < 4; i++) deliver("cli", "cobalt", SILENT);

    var counts = report("work").versions().getFirst().counts();
    assertThat(counts).isEqualTo(new Counts(10, 0, 0, 6, 0, 6, 2, 0));
    assertThat(report("work").cohorts()).singleElement().satisfies(c -> {
      assertThat(c.day()).isEqualTo("2026-12-30");
      assertThat(c.client()).isEqualTo("cli");
    });
  }

  @Test
  void onlyConfirmedHandoffsCountAndMeasuringHidesNothing() throws Exception {
    collect("work", true);
    memory(root, "Cobalt is blue");
    var plain = ask("cli", "cobalt", "");
    var answer = ask("cli", "cobalt", REPORTS);
    assertThat(plain.deliveryId()).isNull();
    assertThat(answer.measured()).isTrue();
    assertThat(answer.tokens()).isEqualTo(plain.tokens());
    tell("cli", answer.deliveryId(), answer.pieces().getFirst().handle(), "applied").andExpect(status().isNotFound());
    assertThat(agents("work").delivered()).isZero();

    send(delete("/v1/profiles/work/context/deliveries/" + answer.deliveryId()), "cli").andExpect(status().isNoContent());
    ack("cli", answer);
    assertThat(agents("work").delivered()).isZero();
    assertThat(deliver("cli", "cobalt", REPORTS).pieces()).hasSize(1);
    assertThat(agents("work").delivered()).isEqualTo(1);
  }

  @Test
  void repeatedSignalsAndDeliveriesOfOneRunCountOnce() throws Exception {
    collect("work", true);
    memory(root, "Cobalt is blue");
    String run = "\"usage\":{\"run\":\"run-number-1\",\"reports\":[\"applied\"]}";
    var first = deliver("cli", "cobalt", run);
    ack("cli", first);
    applied("cli", first);
    applied("cli", first);
    applied("cli", deliver("cli", "cobalt", run));
    assertThat(agents("work")).isEqualTo(new Counts(1, 0, 0, 0, 0, 1, 1, 0));
    assertThat(jdbc.sql("SELECT COUNT(*) FROM usage_events WHERE run LIKE '%run-number%'").query(Integer.class).single()).isZero();
  }

  @Test
  void rejectsWhatAClientMayNotReport() throws Exception {
    collect("work", true);
    memory(root, "Cobalt is blue");
    memory(root, "Nickel is grey");
    var answer = deliver("cli", "cobalt", "\"usage\":{\"reports\":[\"applied\"]}");
    String handle = answer.pieces().getFirst().handle();
    String other = ask("cli", "nickel", "").pieces().getFirst().handle();
    for (String signal : List.of("delivered", "opened", "liked", "mentioned")) {
      tell("cli", answer.deliveryId(), handle, signal).andExpect(status().isBadRequest());
    }
    tell("cli", answer.deliveryId(), other, "applied").andExpect(status().isNotFound());
    tell("cli", "nope", handle, "applied").andExpect(status().isNotFound());
    tell("console", answer.deliveryId(), handle, "applied").andExpect(status().isNotFound());
    String event = "{\"handle\":\"" + handle + "\",\"signal\":\"applied\"}";
    send(post("/v1/profiles/work/usage/events").content("{\"receipt\":\"" + answer.deliveryId() + "\",\"events\":["
      + String.join(",", java.util.Collections.nCopies(51, event)) + "]}"), "cli").andExpect(status().isBadRequest());
    for (String bad : List.of("\"usage\":{\"run\":\"a b\"}", "\"usage\":{\"reports\":[\"opened\"]}")) {
      send(post("/v1/profiles/work/context").content("{\"query\":\"cobalt\"," + bad + "}"), "cli").andExpect(status().isBadRequest());
    }
    for (String days : List.of("0", "31")) send(get("/v1/profiles/work/usage?days=" + days), "cli").andExpect(status().isBadRequest());
    assertThat(agents("work").applied()).isZero();
  }

  @Test
  void aReceiptEndsAfterADayAndALateReportKeepsTheDeliveryDay() throws Exception {
    collect("work", true);
    memory(root, "Cobalt is blue");
    var answer = deliver("cli", "cobalt", REPORTS);
    now.updateAndGet(t -> t.plus(Duration.ofHours(23)));
    applied("cli", answer);
    assertThat(report("work").cohorts()).singleElement().satisfies(c -> {
      assertThat(c.day()).isEqualTo("2026-12-30");
      assertThat(c.counts().applied()).isEqualTo(1);
    });
    now.updateAndGet(t -> t.plus(Duration.ofHours(1)));
    tell("cli", answer.deliveryId(), answer.pieces().getFirst().handle(), "mentioned").andExpect(status().isNotFound());
  }

  @Test
  void aCorrectedMemoryStartsFromZero() throws Exception {
    collect("work", true);
    Memory memory = memory(root, "Cobalt is blue");
    applied("cli", deliver("cli", "cobalt", REPORTS));
    var prior = store.revisions(root.id(), memory.id()).getLast();
    store.revise(root.id(), memory.id(), new RevisionRequest(prior.assertionId(), prior.revisionId(), "Cobalt is silver", null, null, null));
    deliver("cli", "cobalt", REPORTS);

    assertThat(report("work").versions()).hasSize(2).anySatisfy(v -> {
      assertThat(v.current()).isFalse();
      assertThat(v.counts().applied()).isEqualTo(1);
    }).anySatisfy(v -> {
      assertThat(v.current()).isTrue();
      assertThat(v.excerpt()).isEqualTo("Cobalt is silver");
      assertThat(v.counts()).isEqualTo(new Counts(1, 0, 0, 1, 0, 1, 0, 0));
    });
  }

  @Test
  void partsOfAMemoryAddUpWithinARun() throws Exception {
    collect("work", true);
    String half = "Cobalt matters here. ".repeat(60);
    memory(root, "# First\n\n" + half + "\n\n# Second\n\n" + half.replace("matters", "helps"));
    String run = "\"delivery\":\"unseen\",\"sessionId\":\"s\",\"generation\":\"1\",\"tokenBudget\":500";
    deliver("cli", "cobalt", run);
    assertThat(agents("work")).isEqualTo(new Counts(1, 1, 0, 0, 0, 0, 0, 0));
    for (int i = 0; i < 6; i++) {
      var next = ask("cli", "cobalt", run);
      if (next.deliveryId() != null) ack("cli", next);
    }
    assertThat(agents("work")).isEqualTo(new Counts(1, 0, 0, 0, 0, 0, 0, 0));
  }

  @Test
  void openingCountsWithItsDeliveryOrAsAnInspection() throws Exception {
    collect("work", true);
    memory(root, "Cobalt is blue");
    var measured = deliver("cli", "cobalt", REPORTS);
    String handle = measured.pieces().getFirst().handle();
    open("cli", handle).andExpect(status().isOk());
    open("cli", handle).andExpect(status().isOk());
    assertThat(agents("work")).isEqualTo(new Counts(1, 0, 1, 1, 0, 1, 0, 0));

    String loose = ask("gateway", "cobalt", "").pieces().getFirst().handle();
    open("gateway", loose).andExpect(status().isOk());
    open("gateway", loose).andExpect(status().isOk());
    open("gateway", "unknown").andExpect(status().isNotFound());
    assertThat(agents("work")).isEqualTo(new Counts(1, 0, 1, 1, 0, 1, 0, 1));
  }

  @Test
  void peopleAndAgentsAreCountedApartAndHeadersAreNotStored() throws Exception {
    collect("work", true);
    Memory memory = memory(root, "Cobalt is blue");
    applied("console", deliver("console", "cobalt", REPORTS));
    deliver("Jo's laptop", "cobalt", REPORTS);
    var revisions = store.revisions(root.id(), memory.id()).stream().map(r -> r.revisionId()).toList();
    usage.viewed("work", "console/null", memory.id(), revisions);
    usage.viewed("work", "console/null", memory.id(), revisions);
    usage.viewed("work", "cli/null", memory.id(), revisions);

    assertThat(report("work").totals()).containsExactly(new UsageResponse.Total("person", new Counts(1, 0, 0, 1, 0, 1, 1, 1)),
      new UsageResponse.Total("agent", new Counts(1, 0, 0, 1, 0, 1, 0, 0)));
    assertThat(report("work").cohorts()).extracting(UsageResponse.Cohort::client).containsExactlyInAnyOrder("console", "other");
  }

  @Test
  void bothTheAskingAndTheOwningSpaceMustAgree() throws Exception {
    memory(root, "Cobalt is blue");
    memory(child, "Cobalt is brittle");
    collect("project", true);
    assertThat(ask("cli", "cobalt", REPORTS).measured()).isNull();

    collect("work", true);
    collect("project", false);
    var mixed = deliver("cli", "cobalt", REPORTS);
    assertThat(mixed.pieces()).hasSize(2);
    for (var piece : mixed.pieces()) {
      tell("cli", mixed.deliveryId(), piece.handle(), "applied")
        .andExpect(piece.owner().equals("work") ? status().isNoContent() : status().isNotFound());
    }
    assertThat(agents("work").applied()).isEqualTo(1);

    collect("project", true);
    var both = deliver("cli", "cobalt", REPORTS);
    for (var piece : both.pieces()) tell("cli", both.deliveryId(), piece.handle(), "applied").andExpect(status().isNoContent());
    assertThat(agents("project")).isEqualTo(new Counts(1, 0, 0, 1, 0, 1, 1, 0));
    assertThat(agents("work").delivered()).isEqualTo(2);
  }

  @Test
  void forgettingRemovesEventsAndReceipts() throws Exception {
    collect("work", true);
    Memory memory = memory(root, "Cobalt is blue");
    var answer = deliver("cli", "cobalt", REPORTS);
    applied("cli", answer);
    assertThat(stored()).isEqualTo(2);
    store.forgetMemory(root.id(), memory.id());
    assertThat(stored()).isZero();
    assertThat(report("work").versions()).isEmpty();
    tell("cli", answer.deliveryId(), answer.pieces().getFirst().handle(), "applied").andExpect(status().isNotFound());
  }

  @Test
  void clearingKeepsTheSettingAndSwitchingOffDeletesEverything() throws Exception {
    collect("work", true);
    memory(root, "Cobalt is blue");
    var answer = deliver("cli", "cobalt", REPORTS);
    now.updateAndGet(t -> t.plusSeconds(60));
    send(delete("/v1/profiles/work/usage"), "console").andExpect(status().isNoContent());
    assertThat(stored()).isZero();
    assertThat(report("work").since()).isEqualTo(now.get());
    tell("cli", answer.deliveryId(), answer.pieces().getFirst().handle(), "applied").andExpect(status().isNotFound());

    var again = deliver("cli", "cobalt", REPORTS);
    assertThat(stored()).isEqualTo(1);
    collect("work", false);
    assertThat(jdbc.sql("SELECT (SELECT COUNT(*) FROM usage_events) + (SELECT COUNT(*) FROM usage_collection)").query(Integer.class).single()).isZero();
    tell("cli", again.deliveryId(), again.pieces().getFirst().handle(), "applied").andExpect(status().isNotFound());
  }

  @Test
  void eventsLeaveAfterThirtyDays() throws Exception {
    collect("work", true);
    memory(root, "Cobalt is blue");
    applied("cli", deliver("cli", "cobalt", REPORTS));
    now.updateAndGet(t -> t.plus(Duration.ofDays(29)));
    assertThat(agents("work").applied()).isEqualTo(1);
    assertThat(usage.report("work", 7).totals()).isEmpty();
    now.updateAndGet(t -> t.plus(Duration.ofDays(1)));
    assertThat(report("work").totals()).isEmpty();
    assertThat(stored()).isEqualTo(2);
    usage.maintain();
    assertThat(stored()).isZero();
    assertThat(report("work").enabled()).isTrue();
  }

  @Test
  void aBrokenStoreLosesTheCountAndNothingElse() throws Exception {
    memory(root, "Cobalt is blue");
    collect("work", true);
    var before = ask("cli", "cobalt", "");
    jdbc.sql("ALTER TABLE usage_events RENAME TO broken").update();
    var answer = deliver("cli", "cobalt", REPORTS);
    assertThat(answer.tokens()).isEqualTo(before.tokens());
    applied("cli", answer);
    open("cli", answer.pieces().getFirst().handle()).andExpect(status().isOk());
    usage.viewed("work", "console/null", "x", List.of("y"));
    usage.close();
    jdbc.sql("ALTER TABLE broken RENAME TO usage_events").update();
    assertThat(jdbc.sql("SELECT COUNT(*) FROM usage_events").query(Integer.class).single()).isZero();
  }

  @Test
  void droppedEventsAreCounted() throws Exception {
    memory(root, "Cobalt is blue");
    collect("work", true);
    jdbc.sql("CREATE TRIGGER refuse BEFORE INSERT ON usage_events BEGIN SELECT RAISE(ABORT, 'full'); END").update();
    applied("cli", deliver("cli", "cobalt", REPORTS));
    assertThat(report("work").dropped()).isEqualTo(2);
    assertThat(report("work").totals()).isEmpty();
  }

  @Test
  void usageStaysOutOfExportsAndLeavesWithTheSpace() throws Exception {
    collect("work", true);
    memory(root, "Cobalt is blue");
    var before = store.exportProfile(root.id()).toString();
    applied("cli", deliver("cli", "cobalt", REPORTS));
    assertThat(stored()).isEqualTo(2);
    assertThat(store.exportProfile(root.id()).toString()).isEqualTo(before);
    store.deleteProfile(root.id());
    assertThat(jdbc.sql("SELECT (SELECT COUNT(*) FROM usage_events) + (SELECT COUNT(*) FROM usage_collection)").query(Integer.class).single()).isZero();
  }
}
