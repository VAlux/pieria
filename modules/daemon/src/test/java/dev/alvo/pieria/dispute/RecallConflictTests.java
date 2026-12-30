package dev.alvo.pieria.dispute;

import dev.alvo.pieria.usage.UsageService;
import dev.alvo.pieria.api.controller.ProfileController;
import dev.alvo.pieria.api.conversion.MemoryResponseConverter;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.TraceProperties;
import dev.alvo.pieria.config.VerifyMode;
import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.importance.AttentionService;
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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class RecallConflictTests {
  private final ObjectMapper json = new ObjectMapper();
  private final TaskRegistry tasks = new TaskRegistry();
  private final List<List<Dispute>> shown = new ArrayList<>();
  @TempDir Path temp;
  private DisputeFixture fx;
  private MockMvc mvc;

  @BeforeEach @SuppressWarnings("unchecked") void setUp() {
    fx = new DisputeFixture(temp);
    var props = new PieriaProperties(null, null, null, new PieriaProperties.Ingestion(10000, 2, 4, VerifyMode.ALWAYS,
      1, 0, 0, false, 3, 3, 32, 5, false, 5000, true, 0.70), WikiTestSupport.retrieval(), null);
    var model = new FakeModelGateway() {
      @Override public String synthesizeRecall(String query, List<RecallCandidate> candidates, List<TemporalFact> facts,
                                               List<GraphEvidence> graph, List<Dispute> disputes) {
        shown.add(disputes);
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

  private String recall(MediaType accept, String extra) throws Exception {
    return mvc.perform(post("/v1/profiles/work/recall").contentType("application/json").accept(accept)
      .content("{\"query\":\"quartz\"" + extra + "}")).andReturn().getResponse().getContentAsString();
  }

  private JsonNode recall(String extra) throws Exception {
    return json.readTree(recall(MediaType.APPLICATION_JSON, extra));
  }

  @Test void recallWarnsOfAConflictWhoseOtherSideItDidNotReturn() throws Exception {
    String recalled = fx.own("Quartz ships in May");
    assertThat(recall("").has("conflicts")).isFalse();
    fx.dispute(recalled, fx.own("The release moved to July"), "Two dates");

    JsonNode answer = recall("");

    assertThat(answer.path("memories").size()).isEqualTo(1);
    assertThat(answer.path("conflicts").size()).isEqualTo(1);
    JsonNode notice = answer.path("conflicts").get(0);
    assertThat(notice.path("memoryIds").get(0).asString()).isEqualTo(recalled);
    assertThat(notice.path("conflict").path("profile").asString()).isEqualTo("work");
    assertThat(notice.path("conflict").toString()).contains("moved to July", "Two dates");
    assertThat(shown.getLast()).hasSize(1);
  }

  @Test void theHookBlockWarnsUnderTheMemory() throws Exception {
    fx.dispute(fx.own("Quartz ships in May"), fx.own("The release moved to July"), "Two dates");

    assertThat(recall(MediaType.TEXT_PLAIN, "").lines().filter(line -> line.startsWith("  ! Disputed"))).singleElement()
      .asString().contains("\"The release moved to July\"", "Reported reason: \"Two dates\"");
  }

  @Test void anExcludedCounterpartIsNeitherReturnedNorShownToTheModel() throws Exception {
    fx.dispute(fx.own("Quartz ships in May"), fx.outside("Quartz ships in July"), "Secret reason");

    JsonNode answer = recall(",\"excludeSources\":[\"jira-a\"]");

    assertThat(answer.has("conflicts")).isFalse();
    assertThat(answer.toString()).doesNotContain("Secret", "July");
    assertThat(shown.getLast()).isEmpty();
  }

  @Test void aChildsConflictNamesTheChild() throws Exception {
    String child = fx.store.createProfile("child", fx.profile).id();
    fx.dispute(fx.own(child, "Quartz ships in May"), fx.own(child, "The release moved to July"), "Two dates");

    assertThat(recall("").path("conflicts").get(0).path("conflict").path("profile").asString()).isEqualTo("child");
  }
}
