package dev.alvo.pieria.api;

import dev.alvo.pieria.config.VerifyMode;

import dev.alvo.pieria.api.controller.ProfileController;
import dev.alvo.pieria.api.controller.ProfilesController;
import dev.alvo.pieria.api.error.GlobalExceptionHandler;
import dev.alvo.pieria.api.request.RecallMode;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.TraceProperties;
import dev.alvo.pieria.ingestion.Chunker;
import dev.alvo.pieria.ingestion.IngestionService;
import dev.alvo.pieria.ingestion.TranscriptNormalizer;
import dev.alvo.pieria.ingestion.trace.TraceIngestionService;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.model.ModelGateway;
import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.model.usage.UsageLine;
import dev.alvo.pieria.model.usage.InferenceTier;
import dev.alvo.pieria.model.usage.TierUsage;
import dev.alvo.pieria.retrieval.RetrievalService;
import dev.alvo.pieria.storage.CodeIndexStore;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.storage.NoOpCodeIndexStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {ProfileController.class, ProfilesController.class, GlobalExceptionHandler.class})
@Import({dev.alvo.pieria.importance.AttentionService.class, dev.alvo.pieria.importance.NowService.class,
  ProfileApiTests.Wiring.class, IngestionService.class, RetrievalService.class,
  dev.alvo.pieria.retrieval.DeterministicQueryAnalyzer.class,
  TranscriptNormalizer.class, Chunker.class,
  dev.alvo.pieria.ingestion.transcript.TranscriptParserRegistry.class,
  dev.alvo.pieria.ingestion.transcript.ClaudeCodeTranscriptParser.class,
  dev.alvo.pieria.ingestion.transcript.CodexTranscriptParser.class,
  TraceIngestionService.class})
class ProfileApiTests {

  @org.springframework.test.context.bean.override.mockito.MockitoBean
  private dev.alvo.pieria.usage.UsageService usageService;

  @Autowired
  MockMvc mvc;
  @Autowired
  ModelGateway modelGateway;
  @Autowired
  MemoryStore store;

  StubModelGateway stubModel() {
    return (StubModelGateway) modelGateway;
  }

  @Test
  void rememberThenListThenRecallThenForgetThenExport() throws Exception {
    // remember -> 201
    String id = remember();

    // list -> contains it
    mvc.perform(get("/v1/profiles/alice/memories"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.memories[0].content", is("Bob likes tea")))
      .andExpect(jsonPath("$.memories[0].type", is("fact")))
      .andExpect(jsonPath("$.memories[0].validity").isEmpty())
      .andExpect(jsonPath("$.memories[0].assertions").isEmpty());

    // list filtered by type
    mvc.perform(get("/v1/profiles/alice/memories").param("type", "instruction"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.memories", org.hamcrest.Matchers.hasSize(0)));

    // recall -> synthesized answer + memories
    mvc.perform(post("/v1/profiles/alice/recall")
        .contentType("application/json")
        .content("{\"query\":\"tea\"}"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.answer", containsString("Bob likes tea")))
      .andExpect(jsonPath("$.memories[0].content", is("Bob likes tea")))
      // Timings, per-memory channels and channel hits come without asking for debug.
      .andExpect(jsonPath("$.debug").doesNotExist())
      .andExpect(jsonPath("$.timings.totalMs", org.hamcrest.Matchers.greaterThanOrEqualTo(0)))
      .andExpect(jsonPath("$.sources[0].memoryId", is(id)))
      .andExpect(jsonPath("$.sources[0].rank", is(1)))
      .andExpect(jsonPath("$.sources[0].channels", org.hamcrest.Matchers.hasItem("fts_memory")))
      .andExpect(jsonPath("$.channels[?(@.channel=='fts_memory')].hits", org.hamcrest.Matchers.contains(org.hamcrest.Matchers.greaterThanOrEqualTo(1))));

    // export -> ndjson
    mvc.perform(get("/v1/profiles/alice/export"))
      .andExpect(status().isOk())
      .andExpect(content().contentTypeCompatibleWith("application/x-ndjson"))
      .andExpect(content().string(containsString("Bob likes tea")));

    // forget -> 204
    mvc.perform(delete("/v1/profiles/alice/memories/" + id))
      .andExpect(status().isNoContent());

    // now list is empty (superseded)
    mvc.perform(get("/v1/profiles/alice/memories"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.memories", org.hamcrest.Matchers.hasSize(0)));
  }

  @Test
  void listIncludesSupersededOnlyWhenRequested() throws Exception {
    // Use a dedicated profile + content so superseding it cannot pollute the shared "alice"
    // fixture that the recall tests rely on (the stub store is a singleton across test methods,
    // and content-addressed ids make re-inserts a no-op once a memory is superseded).
    String body = mvc.perform(post("/v1/profiles/supq/memories")
        .contentType("application/json")
        .content("{\"type\":\"fact\",\"content\":\"Superseded probe\",\"sessionId\":\"sup1\"}"))
      .andExpect(status().isCreated())
      .andReturn().getResponse().getContentAsString();
    int idx = body.indexOf("\"id\":\"") + 6;
    String id = body.substring(idx, body.indexOf('"', idx));

    // forget it -> now superseded
    mvc.perform(delete("/v1/profiles/supq/memories/" + id))
      .andExpect(status().isNoContent());

    // default list omits the superseded memory
    mvc.perform(get("/v1/profiles/supq/memories"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.memories", org.hamcrest.Matchers.hasSize(0)));

    // includeSuperseded=true surfaces it, flagged
    mvc.perform(get("/v1/profiles/supq/memories").param("includeSuperseded", "true"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.memories", org.hamcrest.Matchers.hasSize(1)))
      .andExpect(jsonPath("$.memories[0].content", is("Superseded probe")))
      .andExpect(jsonPath("$.memories[0].superseded", is(true)));
  }

  @Test
  void ingestExtractsMemories() throws Exception {
    mvc.perform(post("/v1/profiles/bob/ingest")
        .contentType("application/json")
        .content("{\"sessionId\":\"s1\",\"messages\":[{\"role\":\"user\",\"content\":\"I love coffee\"},{\"role\":\"assistant\",\"content\":\"noted\"}]}"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.count", is(1)))
      .andExpect(jsonPath("$.memories[0].content", containsString("I love coffee")));
  }

  @Test
  void asyncTranscriptIngestIsAcceptedForBackgroundProcessing() throws Exception {
    String transcript = "{\"type\":\"response_item\",\"payload\":{\"type\":\"message\","
      + "\"role\":\"user\",\"content\":[{\"type\":\"input_text\",\"text\":\"remember tea\"}]}}";

    mvc.perform(post("/v1/profiles/hook-async/ingest/transcript/async")
        .param("sessionId", "codex-thread-1")
        .param("harness", "codex")
        .param("partial", "true")
        .contentType("application/x-ndjson")
        .content(transcript))
      .andExpect(status().isAccepted())
      .andExpect(jsonPath("$.taskId", is(org.hamcrest.Matchers.notNullValue())));
  }

  @Test
  void blankQueryIsBadRequest() throws Exception {
    mvc.perform(post("/v1/profiles/alice/recall")
        .contentType("application/json")
        .content("{\"query\":\"\"}"))
      .andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.error", is("bad_request")));
  }

  @Test
  void invalidMemoryTypeIsBadRequest() throws Exception {
    mvc.perform(post("/v1/profiles/alice/memories")
        .contentType("application/json")
        .content("{\"type\":\"nonsense\",\"content\":\"x\"}"))
      .andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.error", is("bad_request")));
  }

  @Test
  void forgetMissingMemoryIsNotFound() throws Exception {
    // ensure profile exists
    remember();
    mvc.perform(delete("/v1/profiles/alice/memories/does-not-exist"))
      .andExpect(status().isNotFound())
      .andExpect(jsonPath("$.error", is("not_found")));
  }

  @Test
  void createProfileThenDeleteRemovesItAndItsMemories() throws Exception {
    // create -> 201 with an empty memory count
    mvc.perform(put("/v1/profiles/crd1"))
      .andExpect(status().isCreated())
      .andExpect(jsonPath("$.name", is("crd1")))
      .andExpect(jsonPath("$.memoryCount", is(0)));

    // give it a memory, then delete the whole profile
    mvc.perform(post("/v1/profiles/crd1/memories")
        .contentType("application/json")
        .content("{\"type\":\"fact\",\"content\":\"disposable fact\",\"sessionId\":\"s1\"}"))
      .andExpect(status().isCreated());

    mvc.perform(delete("/v1/profiles/crd1"))
      .andExpect(status().isNoContent());

    // the profile no longer exists: listing its memories is a 404
    mvc.perform(get("/v1/profiles/crd1/memories"))
      .andExpect(status().isNotFound())
      .andExpect(jsonPath("$.error", is("not_found")));
  }

  @Test
  void createDuplicateProfileIsConflict() throws Exception {
    mvc.perform(put("/v1/profiles/dupe")).andExpect(status().isCreated());
    mvc.perform(put("/v1/profiles/dupe"))
      .andExpect(status().isConflict())
      .andExpect(jsonPath("$.error", is("conflict")));
  }

  @Test
  void createUnderAParentThenListShowsTheParent() throws Exception {
    mvc.perform(put("/v1/profiles/tree-root")).andExpect(status().isCreated());
    mvc.perform(put("/v1/profiles/tree-leaf").contentType("application/json").content("{\"parent\":\"tree-root\"}"))
      .andExpect(status().isCreated())
      .andExpect(jsonPath("$.parent", is("tree-root")));

    mvc.perform(get("/v1/profiles"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.profiles[?(@.name == 'tree-leaf')].parent", org.hamcrest.Matchers.contains("tree-root")))
      .andExpect(jsonPath("$.profiles[?(@.name == 'tree-root')].parent", org.hamcrest.Matchers.contains(org.hamcrest.Matchers.nullValue())));
  }

  @Test
  void createUnderAnUnknownParentIsNotFoundAndCreatesNothing() throws Exception {
    mvc.perform(put("/v1/profiles/orphan").contentType("application/json").content("{\"parent\":\"nobody\"}"))
      .andExpect(status().isNotFound());
    mvc.perform(get("/v1/profiles/orphan/memories")).andExpect(status().isNotFound());
  }

  @Test
  void patchMovesAProfileAndRefusesACycle() throws Exception {
    mvc.perform(put("/v1/profiles/mv-a")).andExpect(status().isCreated());
    mvc.perform(put("/v1/profiles/mv-b")).andExpect(status().isCreated());

    mvc.perform(patch("/v1/profiles/mv-b").contentType("application/json").content("{\"parent\":\"mv-a\"}"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.name", is("mv-b")))
      .andExpect(jsonPath("$.parent", is("mv-a")));

    mvc.perform(patch("/v1/profiles/mv-a").contentType("application/json").content("{\"parent\":\"mv-b\"}"))
      .andExpect(status().isConflict())
      .andExpect(jsonPath("$.error", is("conflict")));
    mvc.perform(patch("/v1/profiles/mv-a").contentType("application/json").content("{\"parent\":\"mv-a\"}"))
      .andExpect(status().isConflict());

    mvc.perform(patch("/v1/profiles/mv-b").contentType("application/json").content("{\"parent\":null}"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.parent").doesNotExist());
  }

  @Test
  void patchAnUnknownProfileOrParentIsNotFound() throws Exception {
    mvc.perform(put("/v1/profiles/known")).andExpect(status().isCreated());
    mvc.perform(patch("/v1/profiles/unknown").contentType("application/json").content("{\"parent\":null}"))
      .andExpect(status().isNotFound());
    mvc.perform(patch("/v1/profiles/known").contentType("application/json").content("{\"parent\":\"unknown\"}"))
      .andExpect(status().isNotFound());
  }

  @Test
  void deletingAParentKeepsItsChildAtTopLevel() throws Exception {
    mvc.perform(put("/v1/profiles/del-root")).andExpect(status().isCreated());
    mvc.perform(put("/v1/profiles/del-child").contentType("application/json").content("{\"parent\":\"del-root\"}"))
      .andExpect(status().isCreated());

    mvc.perform(delete("/v1/profiles/del-root")).andExpect(status().isNoContent());

    mvc.perform(get("/v1/profiles"))
      .andExpect(jsonPath("$.profiles[?(@.name == 'del-child')].parent", org.hamcrest.Matchers.contains(org.hamcrest.Matchers.nullValue())));
  }

  @Test
  void statsReportTheSubtree() throws Exception {
    mvc.perform(put("/v1/profiles/st-root")).andExpect(status().isCreated());
    mvc.perform(put("/v1/profiles/st-child").contentType("application/json").content("{\"parent\":\"st-root\"}"))
      .andExpect(status().isCreated());
    mvc.perform(post("/v1/profiles/st-child/memories").contentType("application/json")
        .content("{\"type\":\"fact\",\"content\":\"child fact\",\"sessionId\":\"s1\"}"))
      .andExpect(status().isCreated());

    mvc.perform(get("/v1/profiles/st-root/stats"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.totalActive", is(0)))
      .andExpect(jsonPath("$.subProfiles", is(1)))
      .andExpect(jsonPath("$.subtreeActive", is(1)));
    mvc.perform(get("/v1/profiles/st-child/stats"))
      .andExpect(jsonPath("$.parent", is("st-root")))
      .andExpect(jsonPath("$.subProfiles", is(0)))
      .andExpect(jsonPath("$.subtreeActive", is(1)));
  }

  @Test
  void deleteMissingProfileIsNotFound() throws Exception {
    mvc.perform(delete("/v1/profiles/never-existed"))
      .andExpect(status().isNotFound())
      .andExpect(jsonPath("$.error", is("not_found")));
  }

  @Test
  void recallOnMissingProfileReturnsEmptyResult() throws Exception {
    // A profile is created lazily on first ingest; recalling one that does not exist yet is not an
    // error — there is simply nothing to recall, so the daemon returns an empty result rather than 404.
    mvc.perform(post("/v1/profiles/ghost/recall")
        .contentType("application/json")
        .content("{\"query\":\"hi\"}"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.memories", org.hamcrest.Matchers.hasSize(0)));
  }

  @Test
  void recallTextPlainOnMissingProfileIsNoContent() throws Exception {
    mvc.perform(post("/v1/profiles/ghost/recall")
        .accept(MediaType.TEXT_PLAIN)
        .contentType("application/json")
        .content("{\"query\":\"hi\"}"))
      .andExpect(status().isNoContent());
  }

  @Test
  void modelUnavailableDuringRecallIsServiceUnavailable() throws Exception {
    remember();
    stubModel().setUnavailable(true);
    try {
      mvc.perform(post("/v1/profiles/alice/recall")
          .contentType("application/json")
          .content("{\"query\":\"tea\"}"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.error", is("model_unavailable")));
    } finally {
      stubModel().setUnavailable(false);
    }
  }

  @Test
  void recallResponseNamesTheAnsweringModel() throws Exception {
    remember();
    stubModel().setServing(new dev.alvo.pieria.model.slots.ServedBy(dev.alvo.pieria.model.slots.Slot.BIG,
      dev.alvo.pieria.model.slots.SlotRole.FALLBACK, "cloud", "gpt-big"));
    try {
      mvc.perform(post("/v1/profiles/alice/recall")
          .contentType("application/json")
          .content("{\"query\":\"tea\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.answeredBy.slot", is("big")))
        .andExpect(jsonPath("$.answeredBy.role", is("fallback")))
        .andExpect(jsonPath("$.answeredBy.provider", is("cloud")))
        .andExpect(jsonPath("$.answeredBy.model", is("gpt-big")));
    } finally {
      stubModel().setServing(null);
    }
  }

  @Test
  void recallWithDebugReturnsProvenanceAndChannels() throws Exception {
    remember();
    mvc.perform(post("/v1/profiles/alice/recall")
        .contentType("application/json")
        .content("{\"query\":\"tea\",\"debug\":true}"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.memories[0].content", is("Bob likes tea")))
      .andExpect(jsonPath("$.debug.candidates[0].source", containsString("fts_memory")))
      .andExpect(jsonPath("$.debug.candidates[0].id", is(org.hamcrest.Matchers.notNullValue())))
      .andExpect(jsonPath("$.debug.channels", org.hamcrest.Matchers.hasSize(6)))
      .andExpect(jsonPath("$.debug.selection").isArray());
  }

  @Test
  void recallWithoutDebugOmitsDebugBlock() throws Exception {
    remember();
    mvc.perform(post("/v1/profiles/alice/recall")
        .contentType("application/json")
        .content("{\"query\":\"tea\"}"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.debug").doesNotExist());
  }

  @Test
  void recallDebugCarriesRerankStageDiagnostics() throws Exception {
    // Dedicated profile (not "alice", a singleton shared across test methods) seeded with two
    // distinct memories that both match "tea", so fusion yields 2+ candidates: RetrievalService
    // .rerank() short-circuits below that, and a single-memory fixture would make this test pass
    // against a controller that never read result.diagnostics() at all.
    storeFact("reranktest", "Bob likes tea");
    storeFact("reranktest", "Carol drinks oolong tea after dinner");
    mvc.perform(post("/v1/profiles/reranktest/recall")
        .contentType("application/json")
        .content("{\"query\":\"tea\",\"debug\":true}"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.debug.rerank").isArray())
      .andExpect(jsonPath("$.debug.rerank[0]").exists())
      .andExpect(jsonPath("$.debug.rerank[0].stage", org.hamcrest.Matchers.isOneOf("semantic", "model")))
      .andExpect(jsonPath("$.debug.rerank[0].fellBack").exists());
  }

  @Test
  void recallWithNoMatchesReportsInsufficientEvidence() throws Exception {
    remember();
    mvc.perform(post("/v1/profiles/alice/recall")
        .contentType("application/json")
        .content("{\"query\":\"quantumchromodynamics\"}"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.memories", org.hamcrest.Matchers.hasSize(0)))
      .andExpect(jsonPath("$.answer", is("No relevant memories.")));
  }

  @Test
  void listProfilesReportsActiveCounts() throws Exception {
    // Dedicated profile so the count is stable regardless of sibling-test ordering.
    storeFact("listtest", "only fact in listtest");

    mvc.perform(get("/v1/profiles"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.profiles[?(@.name=='listtest')].memoryCount",
        org.hamcrest.Matchers.contains(1)))
      .andExpect(jsonPath("$.profiles[?(@.name=='listtest')].sessionCount",
        org.hamcrest.Matchers.contains(1)))
      .andExpect(jsonPath("$.profiles[?(@.name=='listtest')].lastMemoryAt",
        org.hamcrest.Matchers.hasSize(1)));
  }

  @Test
  void browsesMemoriesForTheConsole() throws Exception {
    mvc.perform(post("/v1/profiles/browse/memories").contentType("application/json")
        .content("{\"type\":\"fact\",\"content\":\"the console lives at /console/\",\"sessionId\":\"s-browse\",\"topicKey\":\"web.console.serving\"}"))
      .andExpect(status().isCreated());
    mvc.perform(post("/v1/profiles/browse/memories").contentType("application/json")
        .content("{\"type\":\"task\",\"content\":\"port the graph\",\"sessionId\":\"s-browse\"}"))
      .andExpect(status().isCreated());

    String id = com.jayway.jsonpath.JsonPath.read(mvc.perform(get("/v1/profiles/browse/memories/search").param("type", "fact"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.items", org.hamcrest.Matchers.hasSize(1)))
      .andExpect(jsonPath("$.items[0].kind", is("memory")))
      .andExpect(jsonPath("$.items[0].group").doesNotExist())
      .andExpect(jsonPath("$.typeCounts.fact", is(1)))
      .andExpect(jsonPath("$.typeCounts.task", is(1)))
      .andExpect(jsonPath("$.total", is(1)))
      .andReturn().getResponse().getContentAsString(), "$.items[0].memory.id");

    mvc.perform(get("/v1/profiles/browse/memories/" + id))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.topicKey", is("web.console.serving")))
      .andExpect(jsonPath("$.assertions").isArray());
    mvc.perform(get("/v1/profiles/browse/memories/nope")).andExpect(status().isNotFound());

    mvc.perform(get("/v1/profiles/browse/topic-keys").param("q", "console"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.keys[0].topicKey", is("web.console.serving")))
      .andExpect(jsonPath("$.keys[0].type", is("fact")));
  }

  @Test
  void sleptMemoriesCarryTheirStampAndUnsleptOnesOmitIt() throws Exception {
    String slept = rememberIn("sleepy", "Slept fact");
    String fresh = rememberIn("sleepy", "Fresh fact");
    store.stampSlept(store.findProfile("sleepy").orElseThrow().id(), java.util.List.of(slept),
      java.time.Instant.parse("2026-11-30T03:12:00Z"), "run-7");

    mvc.perform(get("/v1/profiles/sleepy/memories/" + slept))
      .andExpect(jsonPath("$.sleptAt", is("2026-11-30T03:12:00Z")))
      .andExpect(jsonPath("$.sleepRunId", is("run-7")));
    mvc.perform(get("/v1/profiles/sleepy/memories/" + fresh))
      .andExpect(jsonPath("$.sleptAt").doesNotExist())
      .andExpect(jsonPath("$.sleepRunId").doesNotExist());

    mvc.perform(get("/v1/profiles/sleepy/memories"))
      .andExpect(jsonPath("$.memories[?(@.id=='" + slept + "')].sleptAt", org.hamcrest.Matchers.contains("2026-11-30T03:12:00Z")))
      .andExpect(jsonPath("$.memories[?(@.id=='" + fresh + "')].sleptAt", org.hamcrest.Matchers.empty()));
    mvc.perform(get("/v1/profiles/sleepy/memories/search"))
      .andExpect(jsonPath("$.items[?(@.memory.id=='" + slept + "')].memory.sleepRunId", org.hamcrest.Matchers.contains("run-7")))
      .andExpect(jsonPath("$.items[?(@.memory.id=='" + fresh + "')].memory.sleepRunId", org.hamcrest.Matchers.empty()));
    mvc.perform(get("/v1/profiles/sleepy/export"))
      .andExpect(content().string(containsString("\"sleptAt\":\"2026-11-30T03:12:00Z\"")))
      .andExpect(content().string(containsString("\"sleepRunId\":\"run-7\"")));
  }

  @Test
  void recalledMemoriesCarryTheirSleepStamp() throws Exception {
    String slept = rememberIn("recallsleep", "Kiwi grows in orchards");
    store.stampSlept(store.findProfile("recallsleep").orElseThrow().id(), java.util.List.of(slept),
      java.time.Instant.parse("2026-11-30T03:12:00Z"), "run-3");

    mvc.perform(post("/v1/profiles/recallsleep/recall").contentType("application/json")
        .content("{\"query\":\"kiwi\"}"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.memories[0].id", is(slept)))
      .andExpect(jsonPath("$.memories[0].sleptAt", is("2026-11-30T03:12:00Z")))
      .andExpect(jsonPath("$.memories[0].sleepRunId", is("run-3")));
  }

  private String rememberIn(String profile, String content) throws Exception {
    String body = mvc.perform(post("/v1/profiles/" + profile + "/memories")
        .contentType("application/json")
        .content("{\"type\":\"fact\",\"content\":\"" + content + "\",\"sessionId\":\"sl1\"}"))
      .andExpect(status().isCreated())
      .andReturn().getResponse().getContentAsString();
    return com.jayway.jsonpath.JsonPath.read(body, "$.id");
  }

  @Test
  void rejectsBadMemoryPaging() throws Exception {
    storeFact("paging", "a fact");
    mvc.perform(get("/v1/profiles/paging/memories/search").param("limit", "0")).andExpect(status().isBadRequest());
    mvc.perform(get("/v1/profiles/paging/memories/search").param("cursor", "%%%")).andExpect(status().isBadRequest());
    mvc.perform(get("/v1/profiles/paging/memories/search").param("sort", "sideways")).andExpect(status().isBadRequest());
    mvc.perform(get("/v1/profiles/ghost/memories/search")).andExpect(status().isNotFound());
  }

  @Test
  void statsReportsCountsForProfile() throws Exception {
    // Dedicated profile (never forgotten elsewhere) keeps the counts deterministic.
    storeFact("statstest", "only fact in statstest");

    mvc.perform(get("/v1/profiles/statstest/stats"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.name", is("statstest")))
      .andExpect(jsonPath("$.totalActive", is(1)))
      .andExpect(jsonPath("$.byType.fact", is(1)))
      .andExpect(jsonPath("$.byType.event", is(0)))
      .andExpect(jsonPath("$.sessions", is(1)))
      .andExpect(jsonPath("$.firstMemoryAt", is(org.hamcrest.Matchers.notNullValue())))
      // The impact block is always present; explicit POST /memories does not record usage,
      // so the counters are zero, but the display knobs fall back to their defaults.
      .andExpect(jsonPath("$.impact.recalls", is(0)))
      .andExpect(jsonPath("$.impact.tokensSaved", is(0)))
      .andExpect(jsonPath("$.impact.contextWindowTokens", is(200000)))
      // No inference spend recorded for this profile, so the spend block is omitted.
      .andExpect(jsonPath("$.spend").value(org.hamcrest.Matchers.nullValue()));
  }

  @Test
  void statsReportsInferenceSpendPricedWhenRecorded() throws Exception {
    Profile p = store.getOrCreateProfile("spendtest");
    store.recordInferenceUsage(p.id(), java.util.List.of(
      new UsageLine(InferenceTier.EXTRACTION,
        new ServedBy(Slot.SMALL, SlotRole.PRIMARY, "main", "small-a"), new TierUsage(10, 1_000_000, 200_000), 0.42),
      new UsageLine(InferenceTier.SYNTHESIS,
        new ServedBy(Slot.BIG, SlotRole.PRIMARY, "main", "big-a"), new TierUsage(2, 500_000, 100_000), 6.0)));

    mvc.perform(get("/v1/profiles/spendtest/stats"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.spend.costAvailable", is(true)))
      .andExpect(jsonPath("$.spend.totalPromptTokens", is(1500000)))
      .andExpect(jsonPath("$.spend.totalCompletionTokens", is(300000)))
      .andExpect(jsonPath("$.spend.totalCostUsd", org.hamcrest.Matchers.closeTo(6.42, 1e-6)))
      .andExpect(jsonPath("$.spend.tiers[?(@.tier=='synthesis')].costUsd",
        org.hamcrest.Matchers.contains(org.hamcrest.Matchers.closeTo(6.0, 1e-6))))
      .andExpect(jsonPath("$.spend.tiers[?(@.tier=='synthesis')].calls",
        org.hamcrest.Matchers.contains(2)))
      .andExpect(jsonPath("$.spend.tiers[?(@.tier=='synthesis')].models[0].provider",
        org.hamcrest.Matchers.contains("main")))
      .andExpect(jsonPath("$.spend.tiers[?(@.tier=='synthesis')].models[0].model",
        org.hamcrest.Matchers.contains("big-a")));
  }

  private void storeFact(String profile, String content) throws Exception {
    mvc.perform(post("/v1/profiles/" + profile + "/memories")
        .contentType("application/json")
        .content("{\"type\":\"fact\",\"content\":\"" + content + "\",\"sessionId\":\"s1\"}"))
      .andExpect(status().isCreated());
  }

  @Test
  void statsOnMissingProfileIsNotFound() throws Exception {
    mvc.perform(get("/v1/profiles/ghost/stats"))
      .andExpect(status().isNotFound())
      .andExpect(jsonPath("$.error", is("not_found")));
  }

  @Test
  void malformedSourceIdIsRejected() throws Exception {
    mvc.perform(post("/v1/profiles/alice/recall")
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"query\":\"tea\",\"includeSources\":[\"bad id!\"]}"))
      .andExpect(status().isBadRequest());
  }

  // Its own profile: the stub store is shared across tests, and alice must stay free of harvested memories.
  private void rememberHarvested() throws Exception {
    String payload = "{\\\"origin\\\":{\\\"source_id\\\":\\\"jira-acme\\\",\\\"harvester\\\":\\\"jira\\\","
      + "\\\"external_id\\\":\\\"ACME-12\\\",\\\"trust\\\":\\\"untrusted\\\"}}";
    mvc.perform(post("/v1/profiles/harvested/memories")
        .contentType("application/json")
        .content("{\"type\":\"fact\",\"content\":\"Bob likes tea\",\"sessionId\":\"s1\",\"payload\":\"" + payload + "\"}"))
      .andExpect(status().isCreated());
  }

  @Test
  void recallJsonCarriesOriginForHarvestedMemories() throws Exception {
    rememberHarvested();

    mvc.perform(post("/v1/profiles/harvested/recall")
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"query\":\"tea\"}"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.memories[0].origin.harvester", is("jira")))
      .andExpect(jsonPath("$.memories[0].origin.trust", is("untrusted")));
  }

  @Test
  void recallJsonOmitsOriginForOwnMemories() throws Exception {
    remember();

    mvc.perform(post("/v1/profiles/alice/recall")
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"query\":\"tea\"}"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.memories[0].origin").doesNotExist());
  }

  @Test
  void recallTextLabelsHarvestedMemories() throws Exception {
    rememberHarvested();

    mvc.perform(post("/v1/profiles/harvested/recall")
        .contentType(MediaType.APPLICATION_JSON)
        .accept(MediaType.TEXT_PLAIN)
        .content("{\"query\":\"tea\"}"))
      .andExpect(status().isOk())
      .andExpect(content().string(containsString("- (fact) [untrusted · jira · ACME-12] Bob likes tea")));
  }

  @Test
  void recallTextLabelsMemoriesDerivedFromOutsideSources() throws Exception {
    String profileId = store.getOrCreateProfile("derivedtext").id();
    store.insertMemory(profileId, new dev.alvo.pieria.domain.memory.Memory(null, "c1",
      dev.alvo.pieria.domain.memory.MemoryType.FACT, "Quince ships weekly", null, null, false,
      "{\"derivedFrom\":[{\"sourceId\":\"jira-a\",\"harvester\":\"jira\",\"trust\":\"untrusted\"}]}", null, null));

    mvc.perform(post("/v1/profiles/derivedtext/recall")
        .contentType(MediaType.APPLICATION_JSON)
        .accept(MediaType.TEXT_PLAIN)
        .content("{\"query\":\"quince\"}"))
      .andExpect(status().isOk())
      .andExpect(content().string(containsString(
        "- (fact) [derived from: untrusted · jira · jira-a] Quince ships weekly")));
  }

  @Test
  void recallTextForOwnMemoriesCarriesNoLabel() throws Exception {
    rememberIn("owntext", "Medlar ripens late");

    mvc.perform(post("/v1/profiles/owntext/recall")
        .contentType(MediaType.APPLICATION_JSON)
        .accept(MediaType.TEXT_PLAIN)
        .content("{\"query\":\"medlar\"}"))
      .andExpect(status().isOk())
      .andExpect(content().string(
        "[pieria] Relevant prior context for profile \"owntext\"\n"
          + "(recalled memories — verify against current code before relying on them):\n"
          + "- (fact) Medlar ripens late\n"));
  }

  @Test
  void recallTextPlainReturnsInjectableBlock() throws Exception {
    remember(); // stores "Bob likes tea" in profile alice

    mvc.perform(post("/v1/profiles/alice/recall")
        .contentType(MediaType.APPLICATION_JSON)
        .accept(MediaType.TEXT_PLAIN)
        .content("{\"query\":\"tea\"}"))
      .andExpect(status().isOk())
      .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_PLAIN))
      .andExpect(content().string(containsString("[pieria] Relevant prior context")))
      .andExpect(content().string(containsString("Bob likes tea")));
  }

  @Test
  void recallTextPlainIsNoContentWhenNothingRecalled() throws Exception {
    remember(); // alice has memories, but none match the query below

    mvc.perform(post("/v1/profiles/alice/recall")
        .contentType(MediaType.APPLICATION_JSON)
        .accept(MediaType.TEXT_PLAIN)
        .content("{\"query\":\"zzzznomatchwhatsoever\"}"))
      .andExpect(status().isNoContent());
  }

  private String remember() throws Exception {
    String response = mvc.perform(post("/v1/profiles/alice/memories")
        .contentType("application/json")
        .content("{\"type\":\"fact\",\"content\":\"Bob likes tea\",\"sessionId\":\"s1\"}"))
      .andExpect(status().isCreated())
      .andExpect(jsonPath("$.type", is("fact")))
      .andExpect(jsonPath("$.content", is("Bob likes tea")))
      .andReturn().getResponse().getContentAsString();
    int idx = response.indexOf("\"id\":\"") + 6;
    return response.substring(idx, response.indexOf('"', idx));
  }

  @TestConfiguration
  static class Wiring {
    private final StubMemoryStore store = new StubMemoryStore();
    private final StubModelGateway model = new StubModelGateway();

    @Bean("profileApiMemoryStore")
    MemoryStore memoryStore() {
      return store;
    }

    @Bean("profileApiModelGateway")
    @org.springframework.context.annotation.Primary
    ModelGateway modelGateway() {
      return model;
    }

    @Bean("profileApiCodeIndexStore")
    CodeIndexStore codeIndexStore() {
      return new NoOpCodeIndexStore();
    }

    @Bean("profileApiTraceProperties")
    TraceProperties traceProperties() {
      return TraceProperties.defaults();
    }

    @Bean("profileApiPieriaProperties")
    PieriaProperties pieriaProperties() {
      return new PieriaProperties(null, null, null,
        new PieriaProperties.Ingestion(10000, 2, 4, VerifyMode.ALWAYS, 1, 0, 0, false, 3, 3, 32, 5, false, 5000, true, 0.70),
        new PieriaProperties.Retrieval(false, 60, 3.0, 1.0, 1.0, 1.0, 0.5, 1.0, 2, 20, 8, 10, 3000, 0.0, 0.0, 2, 20, 8, "heuristic", RecallMode.SYNTHESIZED, 0.60, 0.78,
          true, 0.4, true, 30, 400, 4000L, 1.0),
        new PieriaProperties.Stats(0.0, 200000));
    }

    @Bean("profileApiEffectiveConfigResolver")
    dev.alvo.pieria.config.EffectiveConfigResolver effectiveConfigResolver() {
      return dev.alvo.pieria.config.EffectiveConfigResolver.withoutOverrides(pieriaProperties());
    }

    @Bean("profileApiTaskRegistry")
    dev.alvo.pieria.task.TaskRegistry taskRegistry() {
      return new dev.alvo.pieria.task.TaskRegistry();
    }

    @Bean("profileApiObjectMapper")
    com.fasterxml.jackson.databind.ObjectMapper objectMapper() {
      return new com.fasterxml.jackson.databind.ObjectMapper()
        .findAndRegisterModules();
    }

    @Bean("profileApiProfileService")
    dev.alvo.pieria.profile.ProfileService profileService(MemoryStore store) {
      return new dev.alvo.pieria.profile.ProfileService(store, new org.springframework.beans.factory.support.StaticListableBeanFactory().getBeanProvider(dev.alvo.pieria.harvest.HarvestSourceService.class),
        new dev.alvo.pieria.documents.DocumentWorker(null, null, new dev.alvo.pieria.task.TaskRegistry()),
        org.mockito.Mockito.mock(dev.alvo.pieria.documents.DocumentFiles.class));
    }

    @Bean("profileApiProfileStatsService")
    dev.alvo.pieria.profile.ProfileStatsService profileStatsService(MemoryStore store, PieriaProperties properties) {
      return new dev.alvo.pieria.profile.ProfileStatsService(store, properties);
    }
  }
}
