package dev.alvo.pieria.retrieval;

import dev.alvo.pieria.api.controller.ContextController;
import dev.alvo.pieria.api.error.GlobalExceptionHandler;
import dev.alvo.pieria.api.request.RecallMode;
import dev.alvo.pieria.api.request.RevisionRequest;
import dev.alvo.pieria.api.response.ContextResponse;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.TraceProperties;
import dev.alvo.pieria.config.VerifyMode;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.retrieval.model.QueryAnalysis;
import dev.alvo.pieria.storage.NoOpCodeIndexStore;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ContextApiTests {
  private final Clock clock = mock(Clock.class);
  private final ObjectMapper json = new ObjectMapper();
  private MockMvc mvc;
  private SqliteMemoryStore store;
  private Profile root;
  private Profile child;

  @BeforeEach
  void setUp(@TempDir Path temp) {
    var ds = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("context.db"));
    Flyway.configure().dataSource(ds).load().migrate();
    store = new SqliteMemoryStore(JdbcClient.create(ds));
    root = store.createProfile("work", null);
    child = store.createProfile("project", root.id());
    var config = new PieriaProperties.Retrieval(true, 60, 3.0, 1.0, 1.0, 1.0, 0.5, 1.0, 2,
      20, 8, 10, 3000, 0.0, 0.0, 2, 20, 8, "heuristic", RecallMode.SYNTHESIZED, 0.60, 0.78,
      true, 0.4, true, 30, 400, 4000L, 1.0);
    var props = new PieriaProperties(null, null, null,
      new PieriaProperties.Ingestion(10000, 2, 4, VerifyMode.ALWAYS,
        1, 0, 0, false, 3, 3, 32, 5, false, 5000, true, 0.70), config, null);
    var model = new FakeModelGateway() {
      @Override public float[] embed(String text) { throw new IllegalStateException("offline"); }
      @Override public QueryAnalysis analyzeQuery(String query) { throw new AssertionError("chat"); }
    };
    var retrieval = new RetrievalService(store, model, new DeterministicQueryAnalyzer(),
      new NoOpCodeIndexStore(), EffectiveConfigResolver.withoutOverrides(props), TraceProperties.defaults());
    when(clock.instant()).thenReturn(Instant.EPOCH);
    mvc = MockMvcBuilders.standaloneSetup(new ContextController(new ContextService(store, retrieval, clock)))
      .setControllerAdvice(new GlobalExceptionHandler()).build();
  }

  private ResultActions request(String route, String body) throws Exception {
    return mvc.perform(post("/v1/profiles/" + route).contentType("application/json").content(body));
  }

  private ContextResponse read(String body) throws Exception {
    var response = request("work/context", body).andExpect(status().isOk()).andReturn().getResponse();
    var answer = json.readValue(response.getContentAsByteArray(), ContextResponse.class);
    assertThat(answer.tokens()).isEqualTo(ContextUnits.count(answer.text())).isLessThanOrEqualTo(answer.tokenBudget());
    return answer;
  }

  private ResultActions expand(String handle) throws Exception {
    return request("work/context/expand", "{\"handle\":\"" + handle + "\"}");
  }

  @Test
  void validatesInputAndReturnsAnEmptyResponseForNoMatches() throws Exception {
    for (String body : List.of("{}", "{\"query\":\" \"}", "{\"query\":\"x\",\"tokenBudget\":0}",
      "{\"query\":\"x\",\"tokenBudget\":16385}", "{\"query\":\"x\",\"tokenBudget\":4.5}",
      "{\"query\":\"x\",\"includeSources\":[\"!\"]}", "{\"query\":\"x\",\"asOf\":\"oops\"}")) {
      request("work/context", body).andExpect(status().isBadRequest());
    }
    request("work/context/expand", "{}").andExpect(status().isBadRequest());
    request("work/context/expand", "{\"handle\":\"h\",\"tokenBudget\":1.5}").andExpect(status().isBadRequest());
    expand("unknown").andExpect(status().isNotFound());
    var result = read("{\"query\":\"unseen\"}");
    assertThat(result.text()).isEmpty();
    assertThat(result.tokenBudget()).isEqualTo(1500);
    assertThat(result.tokenizer()).isEqualTo("o200k_base");
  }

  @Test
  void keepsTheOriginalSnapshotAcrossCorrectionsButHonorsForgetting() throws Exception {
    Memory m = store.insertMemory(root.id(), Memory.of(MemoryType.FACT, "Cobalt is blue", "s", "color", null));
    var result = read("{\"query\":\"cobalt\",\"asOf\":\"2099-01-01T00:00:00Z\"}");
    assertThat(result.text()).contains("Unversioned", "Cobalt is blue");
    var handle = result.pieces().getFirst().handle();
    var prior = store.revisions(root.id(), m.id()).getFirst();
    store.revise(root.id(), m.id(), new RevisionRequest(prior.assertionId(), prior.revisionId(),
      "Cobalt is silver", null, null, null));
    expand(handle).andExpect(status().isOk()).andExpect(jsonPath("$.text").value(result.text()));
    store.forgetMemory(root.id(), m.id());
    expand(handle).andExpect(status().isNotFound());
  }

  @Test
  void bindsHandlesToRootAndCurrentSubtreeAndExpiresAtFifteenMinutes() throws Exception {
    for (var profile : List.of(root, child)) {
      store.insertMemory(profile.id(), Memory.of(MemoryType.FACT, "Orchid is violet", "s", null, null));
    }
    var result = read("{\"query\":\"orchid\"}");
    assertThat(result.pieces()).extracting("owner").containsExactlyInAnyOrder("work", "project");
    var piece = result.pieces().stream().filter(p -> p.owner().equals("project")).findFirst().orElseThrow();
    request("project/context/expand", "{\"handle\":\"" + piece.handle() + "\"}").andExpect(status().isNotFound());
    store.setProfileParent(child.id(), null);
    expand(piece.handle()).andExpect(status().isNotFound());
    when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(900));
    var own = result.pieces().stream().filter(p -> p.owner().equals("work")).findFirst().orElseThrow();
    expand(own.handle()).andExpect(status().isGone());
  }

  @Test
  void filtersOutsideEvidenceAndPreservesItsCitation() throws Exception {
    String payload = """
      {"origin":{"source_id":"feed","harvester":"document","external_id":"1","trust":"untrusted"},
       "citation":{"document_id":"doc","title":"Contract","format":"pdf","part":2,"label":"page 3"}}
      """;
    store.insertMemory(root.id(), Memory.of(MemoryType.FACT, "Topaz contract expires", "s", null, payload));
    var result = read("{\"query\":\"topaz\",\"includeSources\":[\"feed\"]}");
    assertThat(result.text()).contains("untrusted", "Contract", "page 3");
    var piece = result.pieces().getFirst();
    assertThat(piece.citation().documentId()).isEqualTo("doc");
    expand(piece.handle()).andExpect(status().isOk()).andExpect(jsonPath("$.text").value(result.text()));
    assertThat(read("{\"query\":\"topaz\",\"excludeSources\":[\"feed\"]}").pieces()).isEmpty();
  }

  @Test
  void findsLateParagraphAndCanOpenAdjacentOmittedTextWithExactMinimum() throws Exception {
    String body = "Large introduction. ".repeat(200) + "\n\n# Policy\nAmethyst expires tomorrow.";
    store.insertMemory(root.id(), Memory.of(MemoryType.FACT, body, "s", null, null));
    var result = read("{\"query\":\"amethyst\",\"tokenBudget\":90}");
    assertThat(result.text()).contains("partial", "Amethyst", "memory_get").doesNotContain("introduction");
    var omitted = result.omissions().getFirst();
    String small = "{\"handle\":\"" + omitted.handle() + "\",\"tokenBudget\":1}";
    var error = request("work/context/expand", small).andExpect(status().is(422))
      .andExpect(jsonPath("$.error").value("budget_too_small")).andReturn().getResponse();
    int minimum = json.readTree(error.getContentAsByteArray()).path("minimumBudget").asInt();
    assertThat(minimum).isGreaterThan(omitted.tokens());
    request("work/context/expand", small.replace(":1}", ":" + minimum + "}"))
      .andExpect(status().isOk()).andExpect(jsonPath("$.tokens").value(minimum))
      .andExpect(jsonPath("$.omissions[0].reason").value("next"));
  }
}
