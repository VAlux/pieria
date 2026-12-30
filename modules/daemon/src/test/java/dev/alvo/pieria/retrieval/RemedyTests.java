package dev.alvo.pieria.retrieval;

import dev.alvo.pieria.usage.UsageService;
import dev.alvo.pieria.api.controller.ContextController;
import dev.alvo.pieria.api.error.GlobalExceptionHandler;
import dev.alvo.pieria.api.request.RecallMode;
import dev.alvo.pieria.api.request.RevisionRequest;
import dev.alvo.pieria.api.request.TraceEventDto;
import dev.alvo.pieria.api.request.TraceStatus;
import dev.alvo.pieria.api.response.ContextResponse;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.TraceProperties;
import dev.alvo.pieria.config.VerifyMode;
import dev.alvo.pieria.domain.code.CodeModule;
import dev.alvo.pieria.domain.freshness.Dependency;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.trace.TraceApplicability;
import dev.alvo.pieria.ingestion.model.VerificationResult;
import dev.alvo.pieria.ingestion.model.VerificationVerdict;
import dev.alvo.pieria.ingestion.trace.TraceIngestionService;
import dev.alvo.pieria.ingestion.trace.TraceRecipe;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.model.ModelUnavailableException;
import dev.alvo.pieria.storage.SqliteCodeIndexStore;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;

import static org.mockito.Mockito.mock;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A remedy from the traces that taught it to the answer that offers it, over real storage. */
class RemedyTests {
  private static final Instant T = Instant.parse("2026-12-01T10:00:00Z");
  private static final String TEST_FAILED = "FooTests > works() FAILED";
  private static final String UNRESOLVED = "Could not resolve all files for configuration ':daemon:runtime'.";
  private static final String DAEMON = "./gradlew :daemon:test";
  private static final String WORK = """
    {"commandSignature":"gradlew-daemon-test","module":"modules/daemon","stack":["gradle","java"],"failure":"test.failed"}""";

  private final ObjectMapper json = new ObjectMapper();
  private List<TraceRecipe> recipes = List.of();
  private boolean offline;
  private String prompt;
  private SqliteMemoryStore store;
  private SqliteCodeIndexStore code;
  private TraceIngestionService traces;
  private MockMvc mvc;
  private String profile;

  @BeforeEach
  void setUp(@TempDir Path temp) {
    var ds = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("remedies.db"));
    Flyway.configure().dataSource(ds).load().migrate();
    var jdbc = JdbcClient.create(ds);
    var props = new PieriaProperties(null, null, null,
      new PieriaProperties.Ingestion(10000, 2, 4, VerifyMode.ALWAYS, 1, 0, 0, false, 3, 3, 32, 5, false, 5000, true, 0.70),
      new PieriaProperties.Retrieval(true, 60, 3.0, 1.0, 1.0, 1.0, 0.5, 1.0, 2, 20, 8, 10, 3000, 0.0, 0.0, 2, 20, 8,
        "heuristic", RecallMode.SYNTHESIZED, 0.60, 0.78, true, 0.4, true, 30, 400, 4000L, 1.0), null);
    var model = new FakeModelGateway() {
      @Override public float[] embed(String text) { throw new IllegalStateException("offline"); }
      @Override public List<TraceRecipe> extractTraceRecipes(String log) {
        prompt = log;
        if (offline) throw new ModelUnavailableException("offline");
        return recipes;
      }
      @Override public List<VerificationResult> verifyAll(List<String> contents, String transcript) {
        return contents.stream().map(text -> new VerificationResult(VerificationVerdict.PASS, text, "stub")).toList();
      }
    };
    // The constructor with a threshold, so that near-duplicate replacement is on as it is in production.
    store = new SqliteMemoryStore(jdbc, new dev.alvo.pieria.config.DataSourceConfig.VecCapability(), props);
    code = new SqliteCodeIndexStore(jdbc);
    profile = store.createProfile("work", null).id();
    code.upsertCodeModule(profile, CodeModule.of("daemon", "modules/daemon"));
    traces = new TraceIngestionService(store, code, model, TraceProperties.defaults(), props);
    var retrieval = new RetrievalService(store, model, new DeterministicQueryAnalyzer(), code,
      EffectiveConfigResolver.withoutOverrides(props), TraceProperties.defaults());
    mvc = MockMvcBuilders.standaloneSetup(new ContextController(new ContextService(store, code, retrieval, mock(UsageService.class), Clock.systemUTC())))
      .setControllerAdvice(new GlobalExceptionHandler()).build();
  }

  private static TraceEventDto failed(String command, String error, int minute, String role) {
    return new TraceEventDto("Bash", command, "", TraceStatus.FAILURE, 1, error, null, T.plusSeconds(60L * minute), role);
  }

  private static TraceEventDto passed(String command, int minute, String role) {
    return new TraceEventDto("Bash", command, "", TraceStatus.SUCCESS, 0, null, null, T.plusSeconds(60L * minute), role);
  }

  /** One failure that {@code statement} fixed, a minute later. */
  private void learn(String command, String error, String statement, int minute, String role) {
    recipes = List.of(new TraceRecipe(command, statement, List.of(1, 2)));
    traces.ingest("work", "s" + minute, List.of(failed(command, error, minute, role), passed(command, minute + 1, role)));
  }

  private void learn(String command, String error, String statement, int minute) {
    learn(command, error, statement, minute, null);
  }

  private ContextResponse ask(String query, String work) throws Exception {
    String body = "{\"query\":\"" + query + "\"" + (work == null ? "" : ",\"work\":" + work) + "}";
    return json.readValue(mvc.perform(post("/v1/profiles/work/context").contentType("application/json").content(body))
      .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray(), ContextResponse.class);
  }

  private List<Memory> remembered() {
    return store.listMemories(profile, MemoryType.INSTRUCTION, null);
  }

  private Memory only() {
    assertThat(remembered()).hasSize(1);
    return remembered().getFirst();
  }

  private static TraceApplicability conditions(Memory memory) {
    return TraceApplicability.parse(memory.payload()).orElseThrow();
  }

  @Test
  void leadsWithTheRemedyForThisFailureAndSaysWhy() throws Exception {
    store.insertMemory(profile, Memory.of(MemoryType.FACT, "gradlew daemon test runs the daemon build", "s", null, null));
    learn(DAEMON, TEST_FAILED, "Stop the stale emulator before the tests.", 0);
    learn(DAEMON, UNRESOLVED, "Refresh the artifact mirror token.", 10);
    learn("./gradlew :cli:test", TEST_FAILED, "Point the CLI tests at a stub.", 20);

    var answer = ask("gradlew daemon test", WORK);

    var evidence = conditions(store.listMemories(profile, MemoryType.INSTRUCTION, null).stream()
      .filter(m -> m.content().startsWith("Stop")).findFirst().orElseThrow()).evidence();
    assertThat(answer.text().lines().limit(2)).satisfiesExactly(
      line -> assertThat(line).startsWith("[own · remedy · ").endsWith("Stop the stale emulator before the tests."),
      line -> assertThat(line).isEqualTo("+ Applies here: command gradlew-daemon-test; failure test.failed; module modules/daemon;"
        + " stack gradle. It failed (" + evidence.get(0) + "), then succeeded (" + evidence.get(1) + ")."));
    assertThat(answer.text()).contains("runs the daemon build").doesNotContain("mirror token", "at a stub");
    assertThat(answer.text().split("stale emulator", -1)).hasSize(2);
    assertThat(answer.tokens()).isEqualTo(ContextUnits.count(answer.text()));
  }

  @ParameterizedTest
  @ValueSource(strings = {
    "{'commandSignature':'gradlew-daemon-test','stack':['gradle'],'failure':'test.failed'}",
    "{'commandSignature':'gradlew-daemon-test','module':'modules/cli','stack':['gradle'],'failure':'test.failed'}",
    "{'commandSignature':'gradlew-daemon-test','module':'modules/daemon','failure':'test.failed'}",
    "{'commandSignature':'gradlew-daemon-test','module':'modules/daemon','stack':['gradle']}",
    "{'commandSignature':'gradlew-daemon-test','module':'modules/daemon','stack':['gradle'],'failure':'compile.failed'}",
    "{'commandSignature':'gradlew-daemon','module':'modules/daemon','stack':['gradle'],'failure':'test.failed'}"})
  void aMissingOrDifferentConditionOffersNothingThroughAnyChannel(String work) throws Exception {
    learn(DAEMON, TEST_FAILED, "Stop the stale emulator before the tests.", 0);

    assertThat(ask("stale emulator tests", work.replace('\'', '"')).text()).doesNotContain("emulator");
    assertThat(ask("stale emulator tests", null).text()).contains("emulator").doesNotContain("remedy");
  }

  @Test
  void aShortModuleNameMeansTheIndexedOne() throws Exception {
    learn(DAEMON, TEST_FAILED, "Stop the stale emulator before the tests.", 0);

    assertThat(ask("x", WORK.replace("modules/daemon", "daemon")).text()).contains("emulator");
  }

  @Test
  void aDeclaredRoleLimitsTheRemedy() throws Exception {
    learn(DAEMON, TEST_FAILED, "Stop the stale emulator before the tests.", 0, "fix");

    assertThat(ask("x", WORK).text()).isEmpty();
    assertThat(ask("x", WORK.replace("}", ",\"role\":\"fix\"}")).text()).contains("role fix");
  }

  @Test
  void rejectsMalformedWork() throws Exception {
    for (String work : List.of("{}", "{\"commandSignature\":\"A b\"}", "{\"commandSignature\":\"a\",\"module\":\"../x\"}",
      "{\"commandSignature\":\"a\",\"module\":\"/x\"}", "{\"commandSignature\":\"a\",\"role\":\"Not one\"}",
      "{\"commandSignature\":\"a\",\"stack\":[\"\"]}")) {
      mvc.perform(post("/v1/profiles/work/context").contentType("application/json").content("{\"query\":\"q\",\"work\":" + work + "}"))
        .andExpect(status().isBadRequest());
    }
  }

  @Test
  void theSameAdviceForTwoFailuresIsKeptTwiceAndACorrectionReplacesOnlyItsOwn() {
    learn(DAEMON, TEST_FAILED, "Clear the build cache of the daemon first.", 0);
    learn(DAEMON, UNRESOLVED, "Clear the build cache of the daemon first.", 10);
    assertThat(remembered()).extracting(m -> conditions(m).failure()).containsExactlyInAnyOrder("test.failed", "dependency.unresolved");

    learn(DAEMON, TEST_FAILED, "Clear the build cache of the daemon and stop the emulator.", 20);
    assertThat(remembered()).extracting(Memory::content).containsExactlyInAnyOrder("Clear the build cache of the daemon first.",
      "Clear the build cache of the daemon and stop the emulator.");

    // The first batch arrives again, long after: it changes nothing.
    learn(DAEMON, TEST_FAILED, "Clear the build cache of the daemon first.", 0);
    learn(DAEMON, TEST_FAILED, "An older idea about the cache.", 5);
    assertThat(remembered()).hasSize(2).extracting(Memory::content)
      .contains("Clear the build cache of the daemon and stop the emulator.").doesNotContain("An older idea about the cache.");
  }

  @Test
  void ordinaryRecipesKeepTheirKeyAndPayload() throws Exception {
    recipes = List.of(new TraceRecipe("./gradlew test", "Tests here run with the wrapper."));
    traces.ingest("work", "s", List.of(failed("./gradlew test", TEST_FAILED, 0, "fix"), passed("./gradlew test", 1, "fix")));

    assertThat(only().topicKey()).isEqualTo("trace:recipe:gradlew-test");
    assertThat(only().payload()).doesNotContain("applicability");
    assertThat(ask("wrapper", WORK).text()).contains("Tests here run with the wrapper.").doesNotContain("remedy");
  }

  @Test
  void citedCallsMustShowTheFailureAndALaterSuccessOfTheSameCommand() throws Exception {
    var batch = List.of(failed(DAEMON, TEST_FAILED, 5, null), passed("./gradlew :cli:test", 6, null), passed(DAEMON, 7, null),
      passed("npm test", 8, null), failed("npm test", "1 failing", 9, null));
    int run = 0;
    for (var cited : List.of(List.of(1, 2), List.of(3, 1), List.of(1), List.of(1, 9), List.of(0, 3), List.of(-1, 3), List.of(1, 1),
      List.of(1, 2, 3))) {
      recipes = List.of(new TraceRecipe(DAEMON, "Stop the stale emulator before the tests.", cited));
      traces.ingest("work", "s" + run++, batch);
      assertThat(conditions(only()).recommendable()).as("%s", cited).isFalse();
      assertThat(only().topicKey()).isEqualTo("trace:recipe:gradlew-daemon-test:unsupported");
      assertThat(ask("stale emulator", WORK).text()).doesNotContain("emulator");
    }
    assertThat(ask("stale emulator", null).text()).contains("emulator");
    // Arrival order isn't enough either: the success must not have happened before the failure.
    recipes = List.of(new TraceRecipe("make lint", "Install the linter.", List.of(1, 2)));
    traces.ingest("work", "late", List.of(failed("make lint", TEST_FAILED, 9, null), passed("make lint", 3, null)));
    assertThat(store.listMemories(profile, MemoryType.INSTRUCTION, null)).anyMatch(m -> m.topicKey().equals("trace:recipe:make-lint:unsupported"));
  }

  @Test
  void anUnclassifiedFailureTeachesNoAutomaticAdvice() throws Exception {
    learn(DAEMON, "Something odd happened", "Stop the stale emulator before the tests.", 0);

    assertThat(conditions(only()).evidence()).hasSize(2);
    assertThat(ask("emulator", WORK).text()).doesNotContain("emulator");
  }

  @Test
  void aModelOutageLosesNoOutcome() {
    offline = true;
    learn(DAEMON, TEST_FAILED, "unused", 0);

    assertThat(remembered()).isEmpty();
    assertThat(store.listMemories(profile, MemoryType.EVENT, null, true)).hasSize(2);
  }

  @Test
  void hookInputIsUnwrappedAndSecretsStayOut() throws Exception {
    String secret = "abcd1234efgh5678";
    recipes = List.of(new TraceRecipe(DAEMON, "Stop the stale emulator before the tests.", List.of(1, 2)));
    traces.ingest("work", "s", List.of(
      failed("{\"command\":\"" + DAEMON + "\",\"description\":\"first\"}", TEST_FAILED + "\nTOKEN=" + secret, 0, null),
      passed("{\"command\":\"" + DAEMON + " --token=" + secret + "\",\"description\":\"again\"}", 1, null)));

    assertThat(prompt).contains("1. " + DAEMON + "\n").doesNotContain(secret, "description");
    assertThat(store.listMemories(profile, null, null, true)).allSatisfy(m -> assertThat(m.payload() + m.content()).doesNotContain(secret));
    assertThat(ask("x", WORK).text()).contains("emulator");
  }

  @Test
  void aSuccessTheStoreAlreadyKnowsStillProvesAFix() throws Exception {
    traces.ingest("work", "before", List.of(passed(DAEMON, 0, null)));
    learn(DAEMON, TEST_FAILED, "Stop the stale emulator before the tests.", 10);

    assertThat(ask("x", WORK).text()).contains("emulator");
    assertThat(store.listMemories(profile, MemoryType.EVENT, null)).singleElement()
      .satisfies(m -> assertThat(m.content()).contains("succeeded"));
  }

  @Test
  void forgettingEitherOutcomeStopsTheAdvice() throws Exception {
    for (int which : List.of(0, 1)) {
      learn(DAEMON, TEST_FAILED + which, "Stop the stale emulator before the tests.", 10 * which);
      learn(DAEMON, "FooTests > works() FAILED", "Stop the stale emulator before the tests " + which + ".", 100 + 10 * which);
      var newest = store.remedies(profile, "gradlew-daemon-test", store.temporalSnapshot(null, null)).stream()
        .filter(m -> m.content().endsWith(which + ".")).findFirst().orElseThrow();
      assertThat(ask("x", WORK).text()).contains("tests " + which);
      if (which == 1) {
        store.forgetMemory(profile, conditions(newest).evidence().get(0));
        assertThat(ask("emulator", WORK).text()).doesNotContain("emulator");
        assertThat(ask("emulator", null).text()).contains("emulator");
      }
    }
  }

  @Test
  void aCorrectedOutcomeIsNoSupport() throws Exception {
    learn(DAEMON, TEST_FAILED, "Stop the stale emulator before the tests.", 0);
    String success = conditions(only()).evidence().get(1);
    var revision = store.revisions(profile, success).getFirst();
    store.revise(profile, success, new RevisionRequest(revision.assertionId(), revision.revisionId(), "It never passed", null, null, null));

    assertThat(ask("emulator", WORK).text()).doesNotContain("Stop the stale emulator");
  }

  @Test
  void aCutoffBeforeTheRunKnowsNoRemedy() throws Exception {
    learn(DAEMON, TEST_FAILED, "Stop the stale emulator before the tests.", 0);
    String body = "{\"query\":\"x\",\"asOf\":\"2026-11-01T00:00:00Z\",\"work\":" + WORK + "}";

    mvc.perform(post("/v1/profiles/work/context").contentType("application/json").content(body)).andExpect(status().isOk())
      .andExpect(result -> assertThat(result.getResponse().getContentAsString()).doesNotContain("emulator"));
  }

  @Test
  void aDisputedOrOutdatedRemedyWaitsForAPerson() throws Exception {
    learn(DAEMON, TEST_FAILED, "Stop the stale emulator before the tests.", 0);
    Memory remedy = only();
    String revision = store.revisions(profile, remedy.id()).getFirst().revisionId();
    var build = store.insertMemory(profile, Memory.of(MemoryType.FACT, "The build file pins the emulator", "s", "build", null));
    var pinned = store.revisions(profile, build.id()).getFirst();
    store.attachDependency(profile, remedy.id(), revision,
      new Dependency.Target(Dependency.Kind.ASSERTION, pinned.assertionId(), "", "", null));
    assertThat(ask("x", WORK).text()).contains("Stop the stale");
    store.revise(profile, build.id(), new RevisionRequest(pinned.assertionId(), pinned.revisionId(), "The build file dropped it", null, null, null));
    assertThat(ask("stale tests", WORK).text()).doesNotContain("Stop the stale");
    assertThat(ask("stale tests", null).text()).contains("Stop the stale", "needs review");

    learn("make test", TEST_FAILED, "Seed the database.", 50);
    String work = "{\"commandSignature\":\"make-test\",\"stack\":[\"make\"],\"failure\":\"test.failed\"}";
    assertThat(ask("x", work).text()).contains("Seed the database.");
    Memory seed = store.remedies(profile, "make-test", store.temporalSnapshot(null, null)).getFirst();
    store.openDispute(profile, store.revisions(profile, seed.id()).getFirst().revisionId(),
      store.revisions(profile, remedy.id()).getFirst().revisionId(), "it wipes data");
    assertThat(ask("seed database", work).text()).doesNotContain("Seed the database.");
  }

  @Test
  void offersAtMostTwoAndTheMostSpecificFirst() throws Exception {
    learn("make test", TEST_FAILED, "General advice.", 0);
    learn("make test", TEST_FAILED, "Advice for a fix.", 10, "fix");
    learn("FOO=1 make test", TEST_FAILED, "Unrelated.", 20);
    String work = "{\"commandSignature\":\"make-test\",\"stack\":[\"make\"],\"failure\":\"test.failed\",\"role\":\"fix\"}";

    var pieces = ask("x", work);
    assertThat(pieces.pieces()).hasSize(2).allMatch(piece -> piece.reason().equals("remedy"));
    assertThat(pieces.text()).containsSubsequence("Advice for a fix.", "General advice.");
  }

  @Test
  void similarRemediesAreNeverMergedByConflictDetection() {
    learn(DAEMON, TEST_FAILED, "Clear the build cache of the daemon first.", 0);
    learn(DAEMON, UNRESOLVED, "Clear the build cache of the daemon first.", 10);

    assertThat(store.conflictCandidates(profile, remembered().getFirst(), 12)).isEmpty();
    assertThat(store.conflictCandidates(profile, Memory.of(MemoryType.INSTRUCTION, "Clear the build cache of the daemon", "s", null, null), 12))
      .isEmpty();
  }
}
