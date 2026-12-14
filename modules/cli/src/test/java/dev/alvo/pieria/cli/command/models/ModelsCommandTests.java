package dev.alvo.pieria.cli.command.models;

import dev.alvo.pieria.cli.testsupport.StubDaemon;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** Exercises {@code pieria models} against a {@link StubDaemon}, through the real {@code ModelsClient}. */
class ModelsCommandTests {

  private static final String PROVIDERS = "[{\"id\":\"p-local\",\"name\":\"local\",\"dialect\":\"openai\","
    + "\"baseUrl\":\"http://127.0.0.1:11434/v1\",\"hasApiKey\":false,\"maxConcurrentCalls\":2,\"usedBy\":[\"small primary\"]},"
    + "{\"id\":\"p-or\",\"name\":\"openrouter\",\"dialect\":\"openai\",\"baseUrl\":\"https://openrouter.ai/api/v1\","
    + "\"hasApiKey\":true,\"maxConcurrentCalls\":4,\"usedBy\":[]}]";

  private static String assignment(String id, String name, String model, String disabled, String enabled,
                                   double in, double out) {
    return "{\"providerId\":\"" + id + "\",\"providerName\":\"" + name + "\",\"model\":\"" + model
      + "\",\"disabledEffort\":\"" + disabled + "\",\"enabledEffort\":" + (enabled == null ? "null" : "\"" + enabled + "\"")
      + ",\"inputPricePerMillion\":" + in + ",\"outputPricePerMillion\":" + out + "}";
  }

  private static final String SLOTS = "{\"slots\":["
    + "{\"slot\":\"small\",\"primary\":" + assignment("p-local", "local", "qwen3.5:9b-mlx", "none", null, 0, 0)
    + ",\"fallback\":" + assignment("p-or", "openrouter", "meta/llama-3", "none", null, 1, 2)
    + ",\"serving\":\"fallback\",\"cooldownUntil\":\"2026-12-14T10:05:00Z\",\"lastSwitchReason\":\"unreachable\"},"
    + "{\"slot\":\"big\",\"primary\":" + assignment("p-or", "openrouter", "big-one", "low", "high", 3, 15)
    + ",\"fallback\":" + assignment("p-local", "local", "big-fb", "none", "medium", 0.5, 1.5)
    + ",\"serving\":\"primary\"},"
    + "{\"slot\":\"embedding\",\"primary\":" + assignment("p-local", "local", "embed-a", "none", null, 0, 0)
    + ",\"pendingPrimary\":" + assignment("p-local", "local", "embed-b", "none", null, 0, 0)
    + ",\"serving\":\"primary\"}]}";

  @Test
  void listPrintsServingMarker() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/providers", 200, PROVIDERS).stub("/slots", 200, SLOTS);

      Captured out = run(daemon, "", "list");

      assertThat(out.code).isEqualTo(0);
      assertThat(out.stdout)
        .contains("local  openai  http://127.0.0.1:11434/v1  key: none")
        .contains("openrouter  openai  https://openrouter.ai/api/v1  key: saved")
        .contains("primary:  local/qwen3.5:9b-mlx\n")
        .contains("fallback: openrouter/meta/llama-3  [serving]")
        .contains("primary:  openrouter/big-one  [serving]")
        .contains("local/embed-b  (pending restart)")
        .contains("last switch: unreachable");
    }
  }

  @Test
  void addReadsKeyFromStdinAndNeverEchoesIt() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/providers", 201, "{\"id\":\"p1\",\"name\":\"openrouter\",\"dialect\":\"openai\","
        + "\"baseUrl\":\"https://openrouter.ai/api/v1\",\"hasApiKey\":true,\"maxConcurrentCalls\":4,\"usedBy\":[]}");

      Captured out = run(daemon, "sk-secret-123\n", "provider", "add", "--name", "openrouter", "--dialect", "openai",
        "--base-url", "https://openrouter.ai/api/v1", "--api-key-stdin");

      assertThat(out.code).isEqualTo(0);
      assertThat(out.stdout + out.stderr).doesNotContain("sk-secret-123");
      StubDaemon.Recorded sent = daemon.lastRequestTo("/providers");
      assertThat(sent.method()).isEqualTo("POST");
      JsonNode body = json(sent.body());
      assertThat(body.path("apiKey").asString()).isEqualTo("sk-secret-123");
      assertThat(body.path("name").asString()).isEqualTo("openrouter");
    }
  }

  @Test
  void slotSetParsesProviderSlashModel() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/providers", 200, PROVIDERS).stub("/slots", 200, SLOTS)
        .stub("/slots/small", 200, "{\"slot\":" + assignmentSlot() + ",\"restartRequired\":false}");

      Captured first = run(daemon, "", "slot", "set", "small", "--primary", "local/qwen3.5:9b-mlx");
      assertThat(first.code).isEqualTo(0);
      JsonNode primary = json(daemon.lastRequestTo("/slots/small").body()).path("primary");
      assertThat(primary.path("providerId").asString()).isEqualTo("p-local");
      assertThat(primary.path("model").asString()).isEqualTo("qwen3.5:9b-mlx");

      Captured second = run(daemon, "", "slot", "set", "small", "--primary", "openrouter/meta/llama-3");
      assertThat(second.code).isEqualTo(0);
      primary = json(daemon.lastRequestTo("/slots/small").body()).path("primary");
      assertThat(primary.path("providerId").asString()).isEqualTo("p-or");
      assertThat(primary.path("model").asString()).isEqualTo("meta/llama-3");
    }
  }

  @Test
  void slotSetKeepsUnspecifiedValues() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/providers", 200, PROVIDERS).stub("/slots", 200, SLOTS)
        .stub("/slots/big", 200, "{\"slot\":" + assignmentSlot() + ",\"restartRequired\":false}");

      Captured out = run(daemon, "", "slot", "set", "big", "--primary", "openrouter/new-big", "--output-price", "20");

      assertThat(out.code).isEqualTo(0);
      JsonNode body = json(daemon.lastRequestTo("/slots/big").body());
      JsonNode primary = body.path("primary");
      assertThat(primary.path("model").asString()).isEqualTo("new-big");
      assertThat(primary.path("disabledEffort").asString()).isEqualTo("low");
      assertThat(primary.path("enabledEffort").asString()).isEqualTo("high");
      assertThat(primary.path("inputPricePerMillion").asDouble()).isEqualTo(3.0);
      assertThat(primary.path("outputPricePerMillion").asDouble()).isEqualTo(20.0);
      // The fallback is neither sent nor cleared, so the daemon keeps it.
      assertThat(body.has("fallback")).isFalse();
      assertThat(body.has("clearFallback")).isFalse();
    }
  }

  @Test
  void clearFallbackSendsTheFlag() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/slots/big", 200, "{\"slot\":" + assignmentSlot() + ",\"restartRequired\":false}");

      Captured out = run(daemon, "", "slot", "clear-fallback", "big");

      assertThat(out.code).isEqualTo(0);
      JsonNode body = json(daemon.lastRequestTo("/slots/big").body());
      assertThat(body.path("clearFallback").asBoolean()).isTrue();
      assertThat(body.has("primary")).isFalse();
    }
  }

  @Test
  void embeddingChangeWithoutAcknowledgeShowsServerMessage() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/providers", 200, PROVIDERS).stub("/slots", 200, SLOTS)
        .stub("/slots/embedding", 400, "{\"code\":\"reembed_required\",\"message\":\"changing the embedding model re-embeds"
          + " every memory; confirm with acknowledgeReembed\"}");

      Captured out = run(daemon, "", "slot", "set", "embedding", "--primary", "local/embed-c");

      assertThat(out.code).isNotEqualTo(0);
      assertThat(out.stderr).contains("re-embeds every memory");
      assertThat(json(daemon.lastRequestTo("/slots/embedding").body()).has("acknowledgeReembed")).isFalse();

      run(daemon, "", "slot", "set", "embedding", "--primary", "local/embed-c", "--acknowledge-reembed");
      assertThat(json(daemon.lastRequestTo("/slots/embedding").body()).path("acknowledgeReembed").asBoolean()).isTrue();
    }
  }

  @Test
  void removeInUseShowsSlots() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/providers", 200, PROVIDERS)
        .stub("/providers/p-local", 409, "{\"code\":\"provider_in_use\","
          + "\"message\":\"the provider is still used by small primary, embedding primary\","
          + "\"slots\":[\"small primary\",\"embedding primary\"]}");

      Captured out = run(daemon, "", "provider", "remove", "local");

      assertThat(out.code).isEqualTo(1);
      assertThat(out.stderr).contains("small primary").contains("embedding primary");
      assertThat(daemon.lastRequestTo("/providers/p-local").method()).isEqualTo("DELETE");
    }
  }

  @Test
  void updateWithoutKeyStdinSendsBlankKeyAndKeepsOtherValues() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/providers", 200, PROVIDERS)
        .stub("/providers/p-or", 400, "{\"code\":\"api_key_required\",\"message\":\"enter an API key for the new URL\"}");

      Captured out = run(daemon, "", "provider", "update", "openrouter", "--base-url", "https://other.example/v1");

      assertThat(out.code).isEqualTo(1);
      assertThat(out.stderr).contains("enter an API key");
      JsonNode body = json(daemon.lastRequestTo("/providers/p-or").body());
      assertThat(body.path("apiKey").asString()).isEmpty();
      assertThat(body.path("baseUrl").asString()).isEqualTo("https://other.example/v1");
      assertThat(body.path("name").asString()).isEqualTo("openrouter");
      assertThat(body.path("maxConcurrentCalls").asInt()).isEqualTo(4);
    }
  }

  @Test
  void testSendsProviderIdAndReportsResult() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/providers", 200, PROVIDERS).stub("/test", 200,
        "{\"tier\":\"small\",\"model\":\"m\",\"reachable\":true,\"latencyMs\":120}");

      Captured out = run(daemon, "", "test", "local", "small", "m");

      assertThat(out.code).isEqualTo(0);
      assertThat(out.stdout).contains("local/m answered in 120 ms");
      JsonNode body = json(daemon.lastRequestTo("/test").body());
      assertThat(body.path("providerId").asString()).isEqualTo("p-local");
      assertThat(body.path("slot").asString()).isEqualTo("small");
      assertThat(body.has("draft")).isFalse();
    }
  }

  private static String assignmentSlot() {
    return "{\"slot\":\"x\",\"serving\":\"primary\"}";
  }

  private static JsonNode json(String text) {
    return JsonMapper.builder().build().readTree(text);
  }

  private Captured run(StubDaemon daemon, String stdin, String... args) {
    String[] full = new String[args.length + 2];
    System.arraycopy(args, 0, full, 0, args.length);
    full[args.length] = "--daemon-url";
    full[args.length + 1] = daemon.baseUrl();
    PrintStream originalOut = System.out;
    PrintStream originalErr = System.err;
    InputStream originalIn = System.in;
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int code;
    try {
      System.setOut(new PrintStream(out));
      System.setErr(new PrintStream(err));
      System.setIn(new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)));
      code = new CommandLine(new ModelsCommand()).execute(full);
    } finally {
      System.setOut(originalOut);
      System.setErr(originalErr);
      System.setIn(originalIn);
    }
    return new Captured(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  private record Captured(int code, String stdout, String stderr) {
  }
}
