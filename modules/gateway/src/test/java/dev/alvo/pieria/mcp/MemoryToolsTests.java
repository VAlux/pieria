package dev.alvo.pieria.mcp;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.alvo.pieria.client.ProfileClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Exercises the shared daemon client and {@link MemoryTools} directly against a
 * fake daemon ({@link HttpServer} on an ephemeral port) — no Spring AI MCP transport involved. Each
 * test asserts the forwarded method/path/body and that the daemon's response is passed through. The
 * last test covers the daemon-down path (closed port ⇒ concise error, no stack trace).
 */
class MemoryToolsTests {

  private HttpServer server;
  private MemoryTools tools;
  private final AtomicReference<String> lastMethod = new AtomicReference<>();
  private final AtomicReference<String> lastPath = new AtomicReference<>();
  private final AtomicReference<String> lastQuery = new AtomicReference<>();
  private final AtomicReference<String> lastBody = new AtomicReference<>();
  private volatile int responseStatus = 200;
  private volatile String responseBody = "{}";
  private final ObjectMapper json = new ObjectMapper();

  @BeforeEach
  void startFakeDaemon() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", this::handle);
    server.start();
    String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    tools = new MemoryTools(new ProfileClient(baseUrl), "myproj");
  }

  @AfterEach
  void stopFakeDaemon() {
    if (server != null) {
      server.stop(0);
    }
  }

  private void handle(HttpExchange exchange) throws IOException {
    lastMethod.set(exchange.getRequestMethod());
    lastPath.set(exchange.getRequestURI().getPath());
    lastQuery.set(exchange.getRequestURI().getQuery());
    lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(responseStatus, bytes.length == 0 ? -1 : bytes.length);
    try (var os = exchange.getResponseBody()) {
      os.write(bytes);
    }
  }

  @Test
  void contextCallbacksReturnTheCountedTextWithoutJsonEscapes() {
    String text = "[own · 123456789012345678901234567890] Пам’ять 👋";
    responseBody = json.writeValueAsString(java.util.Map.of("text", text, "tokens", 21));
    var callbacks = org.springframework.ai.tool.method.MethodToolCallbackProvider.builder()
      .toolObjects(tools).build().getToolCallbacks();
    var context = java.util.Arrays.stream(callbacks)
      .filter(t -> t.getToolDefinition().name().equals("context")).findFirst().orElseThrow();
    assertThat(context.call("{\"query\":\"memory\",\"tokenBudget\":21}")).isEqualTo(text);
    assertThat(lastPath.get()).isEqualTo("/v1/profiles/myproj/context");
    assertThat(lastBody.get()).contains("\"tokenBudget\":21");
    var expand = java.util.Arrays.stream(callbacks)
      .filter(t -> t.getToolDefinition().name().equals("memory_get")).findFirst().orElseThrow();
    assertThat(expand.call("{\"handle\":\"h\",\"profile\":\"other\"}")).isEqualTo(text);
    assertThat(lastPath.get()).isEqualTo("/v1/profiles/other/context/expand");
    assertThat(lastBody.get()).contains("\"handle\":\"h\"");
  }

  // The context evaluation scores the daemon's text. It holds for agents only if the tool prints exactly that text.
  @Test
  void contextPrintsWarningsQuotesAndLineBreaksAsTheDaemonCountedThem() {
    String text = "[own · disputed · 123456789012345678901234567890] # Rule\n\n```\n\tsay \"yes\" \\n\n```\n"
      + "! Unresolved conflict with memory_get(\"098765432109876543210987654321\") [own]. Reported reason: \"Two \\\"rules\\\"\"\n"
      + "2 more · memory_get(\"111111111122222222223333333333\")";
    responseBody = json.writeValueAsString(java.util.Map.of("text", text, "tokens", 90));
    var context = java.util.Arrays.stream(org.springframework.ai.tool.method.MethodToolCallbackProvider.builder()
        .toolObjects(tools).build().getToolCallbacks())
      .filter(t -> t.getToolDefinition().name().equals("context")).findFirst().orElseThrow();

    assertThat(context.call("{\"query\":\"rule\",\"tokenBudget\":1500}")).isEqualTo(text);
  }

  @Test
  void recallForwardsPostWithQueryAndLimit() {
    responseBody = "{\"answer\":\"hi\",\"memories\":[]}";

    String out = tools.recall("what is the db?", 5, null, null);

    assertThat(lastMethod.get()).isEqualTo("POST");
    assertThat(lastPath.get()).isEqualTo("/v1/profiles/myproj/recall");
    assertThat(lastBody.get()).contains("\"query\":\"what is the db?\"").contains("\"limit\":5");
    assertThat(json.readTree(out)).isEqualTo(json.readTree(responseBody));
  }

  // The tool pins its own tier rather than sending null and inheriting the profile's configured
  // default. A model reads the latency in the description and weighs it against calling at all, so
  // the agent-facing surface must be the cheap one; a human running `pieria profile recall` still
  // gets the profile default, because they asked for an answer and are waiting for it.
  @Test
  void recallDefaultsToTheEvidenceTierWhenTheModelPicksNoMode() {
    String out = tools.recall("q", null, null, null);

    assertThat(lastBody.get()).contains("\"query\":\"q\"").contains("\"mode\":\"EVIDENCE\"");
    assertThat(out).isNotNull();
  }

  @Test
  void recallPassesSourceFilters() {
    tools.recall("q", null, null, null, null, null, java.util.List.of("jira"), java.util.List.of("wiki"));

    assertThat(lastBody.get()).contains("\"includeSources\":[\"jira\"]").contains("\"excludeSources\":[\"wiki\"]");
  }

  @Test
  void recallFiltersDefaultToEmpty() {
    tools.recall("q", null, null, null, null, null, null, null);

    assertThat(lastBody.get()).contains("\"includeSources\":[]").contains("\"excludeSources\":[]");
  }

  @Test
  void recallOmitsLimitWhenNull() {
    tools.recall("q", null, null, null);

    assertThat(lastBody.get()).doesNotContain("limit");
  }

  @Test
  void recallForwardsModeCaseInsensitively() {
    tools.recall("q", null, "evidence", null);

    assertThat(lastBody.get()).contains("\"mode\":\"EVIDENCE\"");
  }

  // A typo must not silently buy the expensive tier.
  @Test
  void recallFallsBackToEvidenceWhenTheModeIsUnrecognized() {
    tools.recall("q", null, "nonsense", null);

    assertThat(lastBody.get()).contains("\"mode\":\"EVIDENCE\"");
  }

  // Opting up still works — that is the whole point of leaving the parameter exposed.
  @Test
  void recallForwardsAnExplicitlyRequestedRicherTier() {
    tools.recall("q", null, "synthesized", null);

    assertThat(lastBody.get()).contains("\"mode\":\"SYNTHESIZED\"");
  }

  @Test
  void rememberForwardsPostWithAllFields() {
    responseBody = "{\"id\":\"abc\",\"type\":\"fact\",\"content\":\"the sky is blue\",\"superseded\":false}";

    String out = tools.remember("fact", "the sky is blue", "sess-1", "sky", "p", null);

    assertThat(lastMethod.get()).isEqualTo("POST");
    assertThat(lastPath.get()).isEqualTo("/v1/profiles/myproj/memories");
    assertThat(lastBody.get())
      .contains("\"type\":\"fact\"")
      .contains("\"content\":\"the sky is blue\"")
      .contains("\"sessionId\":\"sess-1\"")
      .contains("\"topicKey\":\"sky\"")
      .contains("\"payload\":\"p\"");
    assertThat(json.readTree(out)).isEqualTo(json.readTree(responseBody));
  }

  @Test
  void rememberOmitsOptionalNulls() {
    tools.remember("fact", "c", null, null, null, null);

    assertThat(lastBody.get())
      .contains("\"type\":\"fact\"").contains("\"content\":\"c\"")
      .doesNotContain("sessionId").doesNotContain("topicKey").doesNotContain("payload");
  }

  @Test
  void listForwardsGetWithFilters() {
    responseBody = "{\"memories\":[]}";

    String out = tools.list("fact", "sess-9", null);

    assertThat(lastMethod.get()).isEqualTo("GET");
    assertThat(lastPath.get()).isEqualTo("/v1/profiles/myproj/memories");
    assertThat(lastQuery.get()).isEqualTo("type=fact&session=sess-9");
    assertThat(json.readTree(out)).isEqualTo(json.readTree(responseBody));
  }

  @Test
  void listOmitsAbsentFilters() {
    tools.list(null, null, null);

    assertThat(lastMethod.get()).isEqualTo("GET");
    assertThat(lastPath.get()).isEqualTo("/v1/profiles/myproj/memories");
    assertThat(lastQuery.get()).isNull();
  }

  private String context(String arguments) {
    return java.util.Arrays.stream(org.springframework.ai.tool.method.MethodToolCallbackProvider.builder()
        .toolObjects(tools).build().getToolCallbacks())
      .filter(t -> t.getToolDefinition().name().equals("context")).findFirst().orElseThrow().call(arguments);
  }

  @Test
  void contextSendsWhatTheFailedCommandSaysButNotTheCommand() {
    responseBody = "{\"text\":\"fix\"}";

    assertThat(context("""
      {"query":"why","command":"./gradlew :daemon:test --token=abcd1234","failure":"test.failed","module":"","stack":["java"]}"""))
      .isEqualTo("fix");

    assertThat(json.readTree(lastBody.get()).path("work")).isEqualTo(json.readTree("""
      {"commandSignature":"gradlew-daemon-test","module":"daemon","stack":["gradle","java"],"failure":"test.failed"}"""));
    assertThat(lastBody.get()).doesNotContain("abcd1234");
  }

  @Test
  void contextWithoutACommandDescribesNoWork() {
    responseBody = "{\"text\":\"\"}";
    context("{\"query\":\"why\",\"command\":\"\",\"failure\":\"\",\"stack\":[]}");
    assertThat(json.readTree(lastBody.get()).path("work").isObject()).isFalse();

    lastPath.set(null);
    assertThat(context("{\"query\":\"why\",\"failure\":\"test.failed\"}")).contains("Pass 'command' too");
    assertThat(lastPath.get()).isNull();
  }

  @Test
  void forgetForwardsDeleteWithId() {
    responseStatus = 204;
    responseBody = "";

    String out = tools.forget("mem-123", null);

    assertThat(lastMethod.get()).isEqualTo("DELETE");
    assertThat(lastPath.get()).isEqualTo("/v1/profiles/myproj/memories/mem-123");
    assertThat(out).contains("204");
  }

  @Test
  void profileOverrideTakesPrecedenceOverDefault() {
    tools.list(null, null, "other-proj");

    assertThat(lastPath.get()).isEqualTo("/v1/profiles/other-proj/memories");
  }

  @Test
  void daemonErrorBodyIsReturnedAsToolOutput() {
    responseStatus = 404;
    responseBody = "{\"error\":\"not_found\",\"message\":\"No such profile\"}";

    String out = tools.list(null, null, null);

    assertThat(json.readTree(out)).isEqualTo(json.readTree(responseBody));
  }

  @Test
  void daemonDownReturnsConciseErrorNotStackTrace() {
    // Point at a closed port — connection refused.
    MemoryTools offline = new MemoryTools(new ProfileClient("http://127.0.0.1:1"), "myproj");

    String out = offline.recall("anything", null, null, null);

    assertThat(out).isEqualTo("Pieria daemon is not reachable at http://127.0.0.1:1.");
    assertThat(out).doesNotContain("Exception").doesNotContain("\tat ");
  }
}
