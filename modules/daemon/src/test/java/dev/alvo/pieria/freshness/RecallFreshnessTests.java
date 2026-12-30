package dev.alvo.pieria.freshness;

import dev.alvo.pieria.usage.UsageService;
import dev.alvo.pieria.api.controller.ProfileController;
import dev.alvo.pieria.api.conversion.MemoryResponseConverter;
import dev.alvo.pieria.code.CodeIndexingService;
import dev.alvo.pieria.code.CodeIndexingService.SourceFile;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.TraceProperties;
import dev.alvo.pieria.config.VerifyMode;
import dev.alvo.pieria.dispute.DisputeFixture;
import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.domain.freshness.Dependency.Kind;
import dev.alvo.pieria.domain.memory.SourceFilter;
import dev.alvo.pieria.importance.AttentionService;
import dev.alvo.pieria.ingestion.IngestProgressListener;
import dev.alvo.pieria.ingestion.IngestionService;
import dev.alvo.pieria.ingestion.trace.TraceIngestionService;
import dev.alvo.pieria.ingestion.transcript.TranscriptParserRegistry;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.profile.ProfileService;
import dev.alvo.pieria.profile.ProfileStatsService;
import dev.alvo.pieria.retrieval.DeterministicQueryAnalyzer;
import dev.alvo.pieria.retrieval.RetrievalService;
import dev.alvo.pieria.retrieval.model.GraphEvidence;
import dev.alvo.pieria.retrieval.model.RecallCandidate;
import dev.alvo.pieria.retrieval.model.TemporalFact;
import dev.alvo.pieria.storage.NoOpCodeIndexStore;
import dev.alvo.pieria.storage.SqliteCodeIndexStore;
import dev.alvo.pieria.task.TaskRegistry;
import dev.alvo.pieria.wiki.WikiTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Recall, its hook text and the model: who is told that something a memory rests on changed. */
class RecallFreshnessTests {
  private final ObjectMapper json = new ObjectMapper();
  private final TaskRegistry tasks = new TaskRegistry();
  private final List<List<Object>> shown = new ArrayList<>();
  @TempDir Path temp;
  private Path root;
  private DisputeFixture fx;
  private FreshnessService service;
  private CodeIndexingService indexing;
  private MockMvc mvc;

  @BeforeEach @SuppressWarnings("unchecked") void setUp() throws Exception {
    fx = new DisputeFixture(temp);
    root = Files.createDirectory(temp.resolve("repo"));
    service = new FreshnessService(fx.store);
    indexing = new CodeIndexingService(fx.store, new SqliteCodeIndexStore(fx.jdbc), List.of(), fx.transactions);
    scan("one");
    var props = new PieriaProperties(null, null, null, new PieriaProperties.Ingestion(10000, 2, 4, VerifyMode.ALWAYS,
      1, 0, 0, false, 3, 3, 32, 5, false, 5000, true, 0.70), WikiTestSupport.retrieval(), null);
    var model = new FakeModelGateway() {
      @Override public String synthesizeRecall(String query, List<RecallCandidate> candidates, List<TemporalFact> facts,
                                               List<GraphEvidence> graph, List<Dispute> disputes) {
        shown.add(List.of(query, candidates, facts.stream().filter(f -> !f.description().startsWith("Query ")).toList(), graph, disputes));
        return super.synthesizeRecall(query, candidates, facts, graph, disputes);
      }
    };
    var retrieval = new RetrievalService(fx.store, model, new DeterministicQueryAnalyzer(), new NoOpCodeIndexStore(),
      EffectiveConfigResolver.withoutOverrides(props), TraceProperties.defaults());
    mvc = MockMvcBuilders.standaloneSetup(new ProfileController(mock(IngestionService.class),
      mock(TraceIngestionService.class), retrieval, mock(ProfileService.class), mock(ProfileStatsService.class), json, tasks,
      new MemoryResponseConverter(), mock(org.springframework.core.convert.converter.Converter.class),
      new TranscriptParserRegistry(List.of()), mock(AttentionService.class), mock(UsageService.class))).build();
  }

  @AfterEach void tearDown() {
    tasks.shutdown();
    fx.close();
  }

  private void scan(String body) {
    List<SourceFile> files = List.of("A.java", "B.java", "C.java", "D.java", "E.java").stream()
      .map(name -> new SourceFile(name, "java", null, name + " " + body)).toList();
    indexing.indexRepository("work", root, null, files, false, IngestProgressListener.noop());
  }

  private void link(String memory, String file) {
    var target = service.targets("work", file, null, SourceFilter.NONE).stream().filter(t -> t.kind() == Kind.CODE_FILE).findFirst().orElseThrow();
    service.attach("work", memory, fx.revision(memory), target.ref());
  }

  private String recall(String profile, MediaType accept, String extra) throws Exception {
    return mvc.perform(post("/v1/profiles/" + profile + "/recall").contentType("application/json").accept(accept)
      .content("{\"query\":\"quartz\"" + extra + "}")).andReturn().getResponse().getContentAsString();
  }

  private JsonNode recall(String extra) throws Exception {
    return json.readTree(recall("work", MediaType.APPLICATION_JSON, extra));
  }

  private List<String> hook() throws Exception {
    return recall("work", MediaType.TEXT_PLAIN, "").lines().toList();
  }

  @Test void aChangedDependencyIsReportedWithoutChangingOrderOrScores() throws Exception {
    String one = fx.own("Quartz stops the workers");
    fx.own("Quartz is a scheduler");
    link(one, "A.java");
    JsonNode before = recall(",\"debug\":true");
    assertThat(before.has("freshness")).isFalse();
    scan("two");
    JsonNode after = recall(",\"debug\":true");
    assertThat(after.path("memories").findValuesAsString("id")).isEqualTo(before.path("memories").findValuesAsString("id"));
    assertThat(after.path("debug").path("candidates")).isEqualTo(before.path("debug").path("candidates"));
    assertThat(after.path("freshness").size()).isEqualTo(1);
    JsonNode notice = after.path("freshness").get(0);
    assertThat(notice.path("memoryId").asString()).isEqualTo(one);
    assertThat(notice.path("profile").asString()).isEqualTo("work");
    assertThat(notice.path("state").asString()).isEqualTo("needs_review");
    assertThat(notice.path("target").path("label").asString()).isEqualTo("A.java");
  }

  @Test void theModelNeverSeesAWarning() throws Exception {
    String memory = fx.own("Quartz stops the workers");
    recall(",\"mode\":\"synthesized\"");
    link(memory, "A.java");
    scan("two");
    assertThat(recall(",\"mode\":\"synthesized\"").path("freshness").size()).isEqualTo(1);
    assertThat(shown).hasSize(2);
    assertThat(shown.get(1)).isEqualTo(shown.get(0));
  }

  @Test void theHookBlockPrintsTheWarningUnderItsMemoryAndCountsTheRest() throws Exception {
    String memory = fx.own("Quartz stops the workers");
    List<String> without = hook();
    for (String file : List.of("A.java", "B.java", "C.java", "D.java", "E.java")) link(memory, file);
    assertThat(hook()).isEqualTo(without);
    scan("two");
    List<String> lines = hook();
    int at = lines.indexOf("- (fact) Quartz stops the workers");
    assertThat(at).isPositive();
    assertThat(lines.get(at + 1)).startsWith("  ! Needs review: it depends on file \"A.java\", which changed (checked ");
    assertThat(lines.subList(at + 1, lines.size())).filteredOn(line -> line.startsWith("  ! Needs review")).hasSize(3);
    assertThat(lines.get(at + 4)).isEqualTo("  ! And 2 more of what it depends on.");
  }

  @Test void aPastDateSaysThatCodeCannotBeChecked() throws Exception {
    String memory = fx.own("Quartz stops the workers");
    String stated = Instant.now().toString();
    link(memory, "A.java");
    scan("two");
    JsonNode past = recall(",\"asOf\":\"" + stated + "\"");
    assertThat(past.path("memories").size()).isEqualTo(1);
    assertThat(past.has("freshness")).isFalse();
    assertThat(past.path("temporal").path("limitations").toString()).contains("cannot be checked for that date");
    assertThat(recall("").path("temporal").path("limitations").size()).isZero();
  }

  @Test void aParentRecallNamesTheChildThatOwnsTheLink() throws Exception {
    link(fx.own("Quartz stops the workers"), "A.java");
    scan("two");
    var parent = fx.store.getOrCreateProfile("parent");
    fx.jdbc.sql("UPDATE profiles SET parent_id = ? WHERE id = ?").params(parent.id(), fx.profile).update();
    JsonNode answer = json.readTree(recall("parent", MediaType.APPLICATION_JSON, ""));
    assertThat(answer.path("freshness").get(0).path("profile").asString()).isEqualTo("work");
  }
}
