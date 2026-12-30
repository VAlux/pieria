package dev.alvo.pieria.api;

import dev.alvo.pieria.usage.UsageService;
import dev.alvo.pieria.api.controller.NowController;
import dev.alvo.pieria.api.controller.ProfileController;
import dev.alvo.pieria.api.conversion.ExportLineResponseConverter;
import dev.alvo.pieria.api.conversion.MemoryResponseConverter;
import dev.alvo.pieria.api.conversion.NowResponseConverter;
import dev.alvo.pieria.api.error.GlobalExceptionHandler;
import dev.alvo.pieria.documents.DocumentFiles;
import dev.alvo.pieria.documents.DocumentWorker;
import dev.alvo.pieria.domain.importance.Anchor;
import dev.alvo.pieria.domain.importance.Importance;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.harvest.HarvestSourceService;
import dev.alvo.pieria.importance.NowFixture;
import dev.alvo.pieria.ingestion.IngestionService;
import dev.alvo.pieria.ingestion.trace.TraceIngestionService;
import dev.alvo.pieria.ingestion.transcript.TranscriptParserRegistry;
import dev.alvo.pieria.profile.ProfileService;
import dev.alvo.pieria.profile.ProfileStatsService;
import dev.alvo.pieria.retrieval.RetrievalService;
import dev.alvo.pieria.task.TaskRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static dev.alvo.pieria.importance.NowFixture.AS_OF;
import static dev.alvo.pieria.importance.NowFixture.deadline;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The Now and attention endpoints and the export, over the real services and a temp SQLite store. */
class NowApiTests {

  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  private NowFixture fx;
  private TaskRegistry tasks;
  private MockMvc mvc;
  private Profile p;

  @BeforeEach
  void setUp() throws Exception {
    fx = new NowFixture();
    tasks = new TaskRegistry();
    p = fx.profile("x");
    ProfileService profiles = new ProfileService(fx.store,
      new StaticListableBeanFactory().getBeanProvider(HarvestSourceService.class),
      new DocumentWorker(null, null, new TaskRegistry()), mock(DocumentFiles.class));
    ProfileController profileController = new ProfileController(mock(IngestionService.class),
      mock(TraceIngestionService.class), mock(RetrievalService.class), profiles, mock(ProfileStatsService.class),
      MAPPER, tasks, new MemoryResponseConverter(), new ExportLineResponseConverter(),
      new TranscriptParserRegistry(List.of()), fx.attention, mock(UsageService.class));
    mvc = MockMvcBuilders
      .standaloneSetup(new NowController(fx.now, fx.attention, new NowResponseConverter()), profileController)
      .setControllerAdvice(new GlobalExceptionHandler())
      .build();
  }

  @AfterEach
  void tearDown() throws Exception {
    tasks.shutdown();
    fx.close();
  }

  @Test
  void nowReturnsTheFourGroupsAsJson() throws Exception {
    fx.assess(p, fx.fact(p, "tax return"), Importance.HIGH, deadline("2030-06-16"));
    fx.fact(p, "not yet judged");

    mvc.perform(get("/v1/profiles/x/now").param("asOf", AS_OF))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.asOf", is("2030-06-15T12:00:00Z")))
      .andExpect(jsonPath("$.multiSpace", is(false)))
      .andExpect(jsonPath("$.waiting", is(1)))
      .andExpect(jsonPath("$.failed", is(0)))
      .andExpect(jsonPath("$.groups", hasSize(4)))
      .andExpect(jsonPath("$.groups[0].group", is(1)))
      .andExpect(jsonPath("$.groups[0].title", is("Important and urgent")))
      .andExpect(jsonPath("$.groups[0].count", is(1)))
      .andExpect(jsonPath("$.groups[0].nextCursor", nullValue()))
      .andExpect(jsonPath("$.groups[0].items[0].content", is("tax return")))
      .andExpect(jsonPath("$.groups[0].items[0].type", is("fact")))
      .andExpect(jsonPath("$.groups[0].items[0].profile", nullValue()))
      .andExpect(jsonPath("$.groups[0].items[0].importance", is("high")))
      .andExpect(jsonPath("$.groups[0].items[0].importanceSetBy", is("model")))
      .andExpect(jsonPath("$.groups[0].items[0].urgency", is("due tomorrow")))
      .andExpect(jsonPath("$.groups[0].items[0].urgent", is(true)))
      .andExpect(jsonPath("$.groups[0].items[0].days", is(1)))
      .andExpect(jsonPath("$.groups[0].items[0].anchor.kind", is("deadline")))
      .andExpect(jsonPath("$.groups[0].items[0].anchor.status", is("resolved")))
      .andExpect(jsonPath("$.groups[0].items[0].anchor.value", is("2030-06-16")))
      .andExpect(jsonPath("$.groups[0].items[0].anchor.precision", is("day")))
      .andExpect(jsonPath("$.groups[0].items[0].anchor.setBy", is("model")))
      .andExpect(jsonPath("$.groups[0].items[0].reason", is("because")))
      .andExpect(jsonPath("$.groups[0].items[0].pinned", is(false)))
      .andExpect(jsonPath("$.groups[0].items[0].dismissed", is(false)));
  }

  @Test
  void anItemFromADocumentCarriesItsCitation() throws Exception {
    String payload = "{\"citation\":{\"document_id\":\"doc-1\",\"format\":\"pdf\",\"title\":\"Q3 report.pdf\","
      + "\"part\":2,\"label\":\"page 3\",\"locator\":{\"page\":3},\"url\":null}}";
    String cited = fx.store.store(p.id(), Memory.of(MemoryType.FACT, "the figure is 14", "doc:doc-1", null, payload))
      .stored().id();
    fx.assess(p, cited, Importance.HIGH, Anchor.NONE);
    fx.assess(p, fx.fact(p, "tea is nice"), Importance.LOW, Anchor.NONE);

    mvc.perform(get("/v1/profiles/x/now").param("asOf", AS_OF))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.groups[1].items[0].citation.documentId", is("doc-1")))
      .andExpect(jsonPath("$.groups[1].items[0].citation.format", is("pdf")))
      .andExpect(jsonPath("$.groups[1].items[0].citation.title", is("Q3 report.pdf")))
      .andExpect(jsonPath("$.groups[1].items[0].citation.part", is(2)))
      .andExpect(jsonPath("$.groups[1].items[0].citation.label", is("page 3")))
      .andExpect(jsonPath("$.groups[1].items[0].citation.locator.page", is(3)))
      .andExpect(jsonPath("$.groups[1].items[0].citation.url").doesNotExist())
      .andExpect(jsonPath("$.groups[3].items[0].content", is("tea is nice")))
      .andExpect(jsonPath("$.groups[3].items[0].citation").doesNotExist());
  }

  @Test
  void anItemNamesTheModelThatAssessedItAndARuleNamesNone() throws Exception {
    fx.assess(p, fx.fact(p, "tax return"), Importance.HIGH, deadline("2030-06-16"));
    fx.store.saveAssessment(new dev.alvo.pieria.domain.importance.Assessment(fx.fact(p, "tea is nice"), p.id(),
      Importance.LOW, Anchor.NONE, null, "rule", null, null, null, null, java.time.Instant.parse("2030-06-01T00:00:00Z")));

    mvc.perform(get("/v1/profiles/x/now").param("asOf", AS_OF))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.groups[0].items[0].generatedBy.slot", is("small")))
      .andExpect(jsonPath("$.groups[0].items[0].generatedBy.role", is("primary")))
      .andExpect(jsonPath("$.groups[0].items[0].generatedBy.provider", is("ollama")))
      .andExpect(jsonPath("$.groups[0].items[0].generatedBy.model", is("qwen")))
      .andExpect(jsonPath("$.groups[3].items[0].content", is("tea is nice")))
      .andExpect(jsonPath("$.groups[3].items[0].generatedBy", nullValue()));
  }

  @Test
  void anItemWithoutADateHasNoAnchor() throws Exception {
    fx.assess(p, fx.fact(p, "tea is nice"), Importance.NORMAL, Anchor.NONE);

    mvc.perform(get("/v1/profiles/x/now").param("asOf", AS_OF))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.groups[3].items[0].anchor", nullValue()))
      .andExpect(jsonPath("$.groups[3].items[0].urgency", nullValue()))
      .andExpect(jsonPath("$.groups[3].items[0].days", nullValue()));
  }

  @Test
  void nowPagesOneGroupWithTheDefaultLimit() throws Exception {
    for (int i = 0; i < 25; i++) {
      fx.assess(p, fx.fact(p, "note " + i), Importance.NORMAL, Anchor.NONE);
    }

    mvc.perform(get("/v1/profiles/x/now").param("asOf", AS_OF))
      .andExpect(jsonPath("$.groups[3].items", hasSize(20)))
      .andExpect(jsonPath("$.groups[3].nextCursor", is("20")));
    mvc.perform(get("/v1/profiles/x/now").param("asOf", AS_OF).param("group", "4").param("cursor", "20"))
      .andExpect(jsonPath("$.groups", hasSize(1)))
      .andExpect(jsonPath("$.groups[0].items", hasSize(5)))
      .andExpect(jsonPath("$.groups[0].nextCursor", nullValue()));
  }

  @Test
  void nowRejectsBadArgumentsAndUnknownSpaces() throws Exception {
    mvc.perform(get("/v1/profiles/x/now").param("group", "5")).andExpect(status().isBadRequest());
    mvc.perform(get("/v1/profiles/x/now").param("limit", "0")).andExpect(status().isBadRequest());
    mvc.perform(get("/v1/profiles/x/now").param("cursor", "-3").param("group", "1")).andExpect(status().isBadRequest());
    mvc.perform(get("/v1/profiles/x/now").param("asOf", "yesterday")).andExpect(status().isBadRequest());
    mvc.perform(get("/v1/profiles/nobody/now")).andExpect(status().isNotFound());
  }

  @Test
  void correctingAMemoryReturnsItAsNowShowsIt() throws Exception {
    String id = fx.fact(p, "learn piano");
    fx.assess(p, id, Importance.HIGH, Anchor.NONE);

    mvc.perform(put("/v1/profiles/x/memories/" + id + "/attention").contentType(MediaType.APPLICATION_JSON)
        .content("{\"pinned\":true}"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.memoryId", is(id)))
      .andExpect(jsonPath("$.pinned", is(true)))
      .andExpect(jsonPath("$.importance", is("high")));
    mvc.perform(put("/v1/profiles/x/memories/" + id + "/attention").contentType(MediaType.APPLICATION_JSON)
        .content("{\"importance\":\"low\",\"anchor\":{\"kind\":\"deadline\",\"value\":\"2099-01-01\"}}"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.pinned", is(true)))
      .andExpect(jsonPath("$.importance", is("low")))
      .andExpect(jsonPath("$.importanceSetBy", is("person")))
      .andExpect(jsonPath("$.anchor.setBy", is("person")))
      .andExpect(jsonPath("$.anchor.precision", is("day")));
  }

  @Test
  void correctionsRejectBadBodiesAndMissingMemories() throws Exception {
    String id = fx.fact(p, "learn piano");

    mvc.perform(put("/v1/profiles/x/memories/" + id + "/attention").contentType(MediaType.APPLICATION_JSON)
        .content("{\"colour\":\"red\"}"))
      .andExpect(status().isBadRequest());
    mvc.perform(put("/v1/profiles/x/memories/" + id + "/attention").contentType(MediaType.APPLICATION_JSON)
        .content("{\"anchor\":{\"kind\":\"deadline\",\"value\":\"next week\"}}"))
      .andExpect(status().isBadRequest());
    mvc.perform(put("/v1/profiles/x/memories/nope/attention").contentType(MediaType.APPLICATION_JSON)
        .content("{\"pinned\":true}"))
      .andExpect(status().isNotFound());
    mvc.perform(put("/v1/profiles/nobody/memories/" + id + "/attention").contentType(MediaType.APPLICATION_JSON)
        .content("{\"pinned\":true}"))
      .andExpect(status().isNotFound());
  }

  @Test
  void exportLinesCarryAttentionOnlyForJudgedMemories() throws Exception {
    String assessed = fx.fact(p, "assessed note");
    fx.assess(p, assessed, Importance.HIGH, Anchor.NONE);
    fx.fact(p, "unassessed note");

    String body = mvc.perform(get("/v1/profiles/x/export")).andExpect(status().isOk())
      .andReturn().getResponse().getContentAsString();

    List<JsonNode> memories = body.lines().map(line -> MAPPER.readTree(line).get("memory")).toList();
    assertThat(memories).hasSize(2);
    JsonNode judged = memories.stream().filter(m -> m.get("id").asString().equals(assessed)).findFirst().orElseThrow();
    assertThat(judged.get("attention").get("importance").asString()).isEqualTo("high");
    assertThat(judged.get("attention").get("importanceSetBy").asString()).isEqualTo("model");
    assertThat(judged.get("attention").get("reason").asString()).isEqualTo("because");
    assertThat(judged.get("attention").get("pinned").asBoolean()).isFalse();
    JsonNode unjudged = memories.stream().filter(m -> !m.get("id").asString().equals(assessed)).findFirst().orElseThrow();
    assertThat(unjudged.has("attention")).isFalse();
  }
}
