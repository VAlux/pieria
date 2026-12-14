package dev.alvo.pieria.api;

import com.openai.core.http.Headers;
import com.openai.errors.InternalServerException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.alvo.pieria.api.request.ModelTestRequest;
import dev.alvo.pieria.api.request.ProviderRequest;
import dev.alvo.pieria.api.request.SlotAssignmentRequest;
import dev.alvo.pieria.api.request.SlotUpdateRequest;
import dev.alvo.pieria.model.slots.ModelSlots;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The providers, slots and model-test endpoints, and the slot view in the status, over the real
 * daemon context. Model calls and embedding probes go to a local OpenAI-compatible stub. Every test
 * gets a fresh context, with its own store and router, because the tests change the slots and the
 * router's in-memory fallback state, and no test may depend on which ran before it.
 */
@ActiveProfiles("test")
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_EACH_TEST_METHOD)
class ModelSlotsApiTests {

  private static final String SECRET = "sk-secret";
  private static final int WIDTH = 1024;

  private static HttpServer server;
  private static String stubUrl;
  private static final AtomicReference<String> lastAuthorization = new AtomicReference<>();
  private static final AtomicReference<String> otherRequest = new AtomicReference<>();

  @Autowired
  MockMvc mvc;
  @Autowired
  ObjectMapper json;
  @Autowired
  ModelSlots slots;

  @BeforeAll
  static void startStub() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      otherRequest.set(exchange.getRequestURI().getPath());
      respond(exchange, 404, "{}");
    });
    server.createContext("/v1/embeddings", exchange -> {
      lastAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
      respond(exchange, embeddingBody());
    });
    server.createContext("/v1/chat/completions", exchange -> {
      String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      if (request.contains("\"limited\"")) {
        respond(exchange, 429, "{\"error\":{\"message\":\"Rate limit exceeded. See "
          + "https://aka.ms/oai/quotaincrease or HTTP://PROXY.example for key sk-leakedkey123\","
          + "\"type\":\"rate_limit_exceeded\",\"code\":\"429\"}}");
      } else {
        respond(exchange, 200, "{\"id\":\"c\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"ok\","
          + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"fine\"},"
          + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,"
          + "\"total_tokens\":2}}");
      }
    });
    server.createContext("/v1/models", exchange -> respond(exchange,
      "{\"object\":\"list\",\"data\":[{\"id\":\"stub-small\",\"object\":\"model\"},"
        + "{\"id\":\"stub-embed\",\"object\":\"model\"}]}"));
    server.start();
    stubUrl = "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @AfterAll
  static void stopStub() {
    server.stop(0);
  }

  @Test
  void providerResponsesNeverContainTheKey() throws Exception {
    String created = mvc.perform(json(post("/v1/models/providers"),
        new ProviderRequest(unique("remote"), "openai", "https://api.example.com", SECRET, null, 4)))
      .andExpect(status().isCreated())
      .andExpect(jsonPath("$.hasApiKey", is(true)))
      .andExpect(jsonPath("$.maxConcurrentCalls", is(4)))
      .andExpect(jsonPath("$.usedBy", hasSize(0)))
      .andReturn().getResponse().getContentAsString();
    assertThat(created).doesNotContain(SECRET);
    String id = json.readTree(created).get("id").asString();

    String listed = mvc.perform(get("/v1/models/providers"))
      .andExpect(status().isOk())
      .andReturn().getResponse().getContentAsString();
    assertThat(listed).doesNotContain(SECRET).contains(id);

    String updated = mvc.perform(json(put("/v1/models/providers/" + id),
        new ProviderRequest("renamed-" + id, "openai", "https://api.example.com", "", null, null)))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.hasApiKey", is(true)))
      .andExpect(jsonPath("$.maxConcurrentCalls", is(4)))
      .andReturn().getResponse().getContentAsString();
    assertThat(updated).doesNotContain(SECRET);
  }

  @Test
  void changingTheBaseUrlWithoutTheKeyIs400() throws Exception {
    String id = createStubProvider(unique("moving"), SECRET, "https://api.example.com");

    mvc.perform(json(put("/v1/models/providers/" + id),
        new ProviderRequest("moved-" + id, "openai", "https://other.example.com", "", null, null)))
      .andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.code", is("api_key_required")))
      .andExpect(jsonPath("$.message", notNullValue()));
  }

  @Test
  void deletingInUseProviderIs409WithSlots() throws Exception {
    String seeded = providerId("ollama");

    mvc.perform(delete("/v1/models/providers/" + seeded))
      .andExpect(status().isConflict())
      .andExpect(jsonPath("$.code", is("provider_in_use")))
      .andExpect(jsonPath("$.slots", hasItem("small primary")))
      .andExpect(jsonPath("$.slots", hasItem("embedding primary")));

    String unused = createStubProvider(unique("unused"), "k", stubUrl);
    mvc.perform(delete("/v1/models/providers/" + unused)).andExpect(status().isNoContent());
    mvc.perform(delete("/v1/models/providers/" + unused)).andExpect(status().isNotFound());
  }

  @Test
  void providerModelsListsWhatTheProviderReports() throws Exception {
    String id = createStubProvider(unique("lister"), "k", stubUrl);

    mvc.perform(get("/v1/models/providers/" + id + "/models"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$", contains("stub-embed", "stub-small")));
  }

  @Test
  void invalidEmbeddingFallbackIs400() throws Exception {
    String stub = createStubProvider(unique("embed-fallback"), "k", stubUrl);

    mvc.perform(json(put("/v1/models/slots/embedding"), new SlotUpdateRequest(null,
        assignment(stub, "a-different-embedding-model"), null, null)))
      .andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.code", is("invalid_slot")))
      .andExpect(jsonPath("$.message", notNullValue()));
  }

  @Test
  void unknownSlotIs400() throws Exception {
    mvc.perform(json(put("/v1/models/slots/huge"), new SlotUpdateRequest(null, null, true, null)))
      .andExpect(status().isBadRequest());
  }

  @Test
  void embeddingModelChangeReportsRestartRequired() throws Exception {
    String stub = createStubProvider(unique("embed-primary"), "k", stubUrl);

    mvc.perform(json(put("/v1/models/slots/embedding"),
        new SlotUpdateRequest(assignment(stub, "stub-embed"), null, null, null)))
      .andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.code", is("reembed_required")));

    mvc.perform(json(put("/v1/models/slots/embedding"),
        new SlotUpdateRequest(assignment(stub, "stub-embed"), null, null, true)))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.restartRequired", is(true)))
      .andExpect(jsonPath("$.slot.slot", is("embedding")))
      .andExpect(jsonPath("$.slot.primary.model", is("mxbai-embed-large")))
      .andExpect(jsonPath("$.slot.pendingPrimary.model", is("stub-embed")))
      .andExpect(jsonPath("$.slot.pendingPrimary.embeddingDimension", is(WIDTH)));
  }

  @Test
  void chatSlotChangeIsLive() throws Exception {
    String stub = createStubProvider(unique("big"), "k", stubUrl);

    mvc.perform(json(put("/v1/models/slots/big"), new SlotUpdateRequest(null, assignment(stub, "big-fb"), null, null)))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.restartRequired", is(false)))
      .andExpect(jsonPath("$.slot.fallback.model", is("big-fb")))
      .andExpect(jsonPath("$.slot.fallback.disabledEffort", is("none")))
      .andExpect(jsonPath("$.slot.fallback.inputPricePerMillion", is(0.0)));

    mvc.perform(json(put("/v1/models/slots/big"), new SlotUpdateRequest(null, null, true, null)))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.slot.fallback", nullValue()));
  }

  @Test
  void slotsShowServingAndPending() throws Exception {
    String stub = createStubProvider(unique("small-fallback"), "k", stubUrl);
    mvc.perform(json(put("/v1/models/slots/small"),
        new SlotUpdateRequest(null, assignment(stub, "small-fb"), null, null)))
      .andExpect(status().isOk());
    mvc.perform(json(put("/v1/models/slots/embedding"),
        new SlotUpdateRequest(assignment(stub, "stub-embed"), null, null, true)))
      .andExpect(status().isOk());

    String served = slots.callOnce(Slot.SMALL, "test", member -> {
      if (member.servedBy().role() == SlotRole.PRIMARY) {
        throw InternalServerException.builder().statusCode(503).headers(Headers.builder().build()).build();
      }
      return member.servedBy().model();
    });
    assertThat(served).isEqualTo("small-fb");

    mvc.perform(get("/v1/models/slots"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.slots[*].slot", contains("small", "big", "embedding")))
      .andExpect(jsonPath("$.slots[0].serving", is("fallback")))
      .andExpect(jsonPath("$.slots[0].fallback.model", is("small-fb")))
      .andExpect(jsonPath("$.slots[0].fallback.providerName", startsWith("small-fallback")))
      .andExpect(jsonPath("$.slots[0].cooldownUntil", notNullValue()))
      .andExpect(jsonPath("$.slots[0].since", notNullValue()))
      .andExpect(jsonPath("$.slots[0].lastSwitchReason", notNullValue()))
      .andExpect(jsonPath("$.slots[1].serving", is("primary")))
      .andExpect(jsonPath("$.slots[2].pendingPrimary.model", is("stub-embed")))
      .andExpect(jsonPath("$.slots[2].primary.model", is("mxbai-embed-large")));
  }

  @Test
  void statusCarriesSlotsAndNoUrls() throws Exception {
    String body = mvc.perform(get("/pieria-status"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.slots[*].slot", contains("small", "big", "embedding")))
      .andExpect(jsonPath("$.slots[0].primary.providerName", is("ollama")))
      .andExpect(jsonPath("$.slots[0].serving", notNullValue()))
      .andExpect(jsonPath("$.apiVersion", is(dev.alvo.pieria.api.ApiVersion.CURRENT)))
      .andReturn().getResponse().getContentAsString();

    assertThat(body.toLowerCase(Locale.ROOT)).doesNotContain("http://", "https://");
    JsonNode status = json.readTree(body);
    assertThat(status.has("modelProvider")).isFalse();
    assertThat(status.has("extractionModel")).isFalse();
    assertThat(status.has("providerLabel")).isFalse();
    assertThat(status.has("providerType")).isFalse();
  }

  @Test
  void switchReasonCarriesNoProviderText() throws Exception {
    String stub = createStubProvider(unique("limited"), "k", stubUrl);
    mvc.perform(json(put("/v1/models/slots/big"), new SlotUpdateRequest(assignment(stub, "limited"),
        assignment(stub, "ok"), null, null)))
      .andExpect(status().isOk());

    String answer = slots.callOnce(Slot.BIG, "test", member -> member.wikiChat().prompt().user("q").call().content());
    assertThat(answer).isEqualTo("fine");

    String slotsJson = mvc.perform(get("/v1/models/slots"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.slots[1].serving", is("fallback")))
      .andExpect(jsonPath("$.slots[1].lastSwitchReason", is("rate limited (HTTP 429)")))
      .andReturn().getResponse().getContentAsString();
    String statusJson = mvc.perform(get("/pieria-status"))
      .andExpect(status().isOk())
      .andReturn().getResponse().getContentAsString();

    for (String body : new String[]{slotsJson, statusJson}) {
      assertThat(body.toLowerCase(Locale.ROOT)).doesNotContain("http://", "https://", "sk-leaked", "aka.ms");
    }
  }

  @Test
  void azureDraftWithoutKeyIs400ApiKeyRequired() throws Exception {
    lastAuthorization.set(null);
    otherRequest.set(null);
    ProviderRequest draft = new ProviderRequest("azure-draft", "azure", stubUrl, "", "2024-10-21", null);

    mvc.perform(json(post("/v1/models/test"), new ModelTestRequest(null, draft, "embedding", "stub-embed")))
      .andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.code", is("api_key_required")));

    assertThat(lastAuthorization.get()).isNull();
    assertThat(otherRequest.get()).isNull();
  }

  @Test
  void testProbesASavedProviderOrADraft() throws Exception {
    String stub = createStubProvider(unique("probe"), "k", stubUrl);

    mvc.perform(json(post("/v1/models/test"), new ModelTestRequest(stub, null, "embedding", "stub-embed")))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.tier", is("embedding")))
      .andExpect(jsonPath("$.reachable", is(true)))
      .andExpect(jsonPath("$.embeddingDimensions", is(WIDTH)))
      .andExpect(jsonPath("$.dimensionMatches", is(true)));

    ProviderRequest draft = new ProviderRequest("draft", "openai", stubUrl, "k", null, null);
    mvc.perform(json(post("/v1/models/test"), new ModelTestRequest(null, draft, "embedding", "stub-embed")))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.reachable", is(true)));

    mvc.perform(json(post("/v1/models/test"), new ModelTestRequest(null, null, "embedding", "stub-embed")))
      .andExpect(status().isBadRequest());
  }

  @Test
  void editedDraftOfSavedProviderUsesSavedKeyOnSameUrl() throws Exception {
    String saved = createStubProvider(unique("edited"), "saved-key", stubUrl);
    lastAuthorization.set(null);

    ProviderRequest edit = new ProviderRequest(null, "openai", stubUrl + "/", "", null, null);
    mvc.perform(json(post("/v1/models/test"), new ModelTestRequest(saved, edit, "embedding", "stub-embed")))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.reachable", is(true)));

    assertThat(lastAuthorization.get()).isEqualTo("Bearer saved-key");
  }

  @Test
  void editedDraftWithNewUrlAndNoKeyIs400ApiKeyRequired() throws Exception {
    String saved = createStubProvider(unique("edited-elsewhere"), "saved-key", "https://api.example.com");
    lastAuthorization.set(null);

    ProviderRequest edit = new ProviderRequest(null, "openai", "https://other.example.com", "", null, null);
    mvc.perform(json(post("/v1/models/test"), new ModelTestRequest(saved, edit, "embedding", "stub-embed")))
      .andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.code", is("api_key_required")));

    assertThat(lastAuthorization.get()).isNull();
  }

  @Test
  void oldProviderTestEndpointIsGone() throws Exception {
    mvc.perform(post("/v1/config/provider/test").contentType(MediaType.APPLICATION_JSON).content("{}"))
      .andExpect(status().isNotFound());
  }

  private String createStubProvider(String name, String key, String baseUrl) throws Exception {
    String body = mvc.perform(json(post("/v1/models/providers"),
        new ProviderRequest(name, "openai", baseUrl, key, null, 4)))
      .andExpect(status().isCreated())
      .andReturn().getResponse().getContentAsString();
    return json.readTree(body).get("id").asString();
  }

  private String providerId(String name) throws Exception {
    String body = mvc.perform(get("/v1/models/providers")).andReturn().getResponse().getContentAsString();
    for (JsonNode provider : json.readTree(body)) {
      if (name.equals(provider.get("name").asString())) {
        return provider.get("id").asString();
      }
    }
    throw new AssertionError("no provider named " + name);
  }

  private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Object body) {
    return request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
  }

  private static SlotAssignmentRequest assignment(String providerId, String model) {
    return new SlotAssignmentRequest(providerId, model, null, null, null, null);
  }

  private static String unique(String prefix) {
    return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
  }

  private static String embeddingBody() {
    StringJoiner vector = new StringJoiner(",", "[", "]");
    for (int i = 0; i < WIDTH; i++) {
      vector.add("0.1");
    }
    return "{\"object\":\"list\",\"model\":\"e\",\"data\":[{\"object\":\"embedding\",\"index\":0,\"embedding\":"
      + vector + "}],\"usage\":{\"prompt_tokens\":1,\"total_tokens\":1}}";
  }

  private static void respond(HttpExchange exchange, String body) throws IOException {
    respond(exchange, 200, body);
  }

  private static void respond(HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }
}
