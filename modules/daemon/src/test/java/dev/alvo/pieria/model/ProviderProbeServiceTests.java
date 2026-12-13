package dev.alvo.pieria.model;

import com.sun.net.httpserver.HttpServer;
import dev.alvo.pieria.model.slots.InMemoryProviderRepository;
import dev.alvo.pieria.model.slots.ProviderConnection;
import dev.alvo.pieria.model.slots.ProviderDialect;
import dev.alvo.pieria.model.slots.Slot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/** Probes run against a throwaway local OpenAI-compatible server; nothing leaves the machine. */
class ProviderProbeServiceTests {

  private HttpServer server;
  private String baseUrl;
  private final Map<String, String> seenKeys = new ConcurrentHashMap<>();
  private volatile int chatStatus = 200;
  private final InMemoryProviderRepository repo = new InMemoryProviderRepository();
  private final ProviderProbeService probes = new ProviderProbeService(repo);

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/v1/chat/completions", exchange -> {
      seenKeys.put("chat", String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
      String body = chatStatus == 200
        ? "{\"id\":\"c\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"OK\"}}]}"
        : "{\"error\":{\"message\":\"bad key\",\"type\":\"invalid_request_error\"}}";
      respond(exchange, chatStatus, body);
    });
    server.createContext("/v1/embeddings", exchange -> {
      seenKeys.put("embedding", String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
      respond(exchange, 200,
        "{\"object\":\"list\",\"model\":\"e\",\"data\":[{\"object\":\"embedding\",\"index\":0,\"embedding\":[0.1,0.2,0.3]}],\"usage\":{\"prompt_tokens\":1,\"total_tokens\":1}}");
    });
    server.start();
    baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private ProviderConnection saved(String url) {
    return saved("local", url, "saved-key");
  }

  private ProviderConnection saved(String name, String url, String key) {
    return repo.insertProvider(new ProviderConnection(null, name, ProviderDialect.OPENAI, url, key, "2024-10-21", 4));
  }

  private static ProviderConnection draft(String id, String url, String key) {
    return new ProviderConnection(id, "local", ProviderDialect.OPENAI, url, key, "2024-10-21", 1);
  }

  @Test
  void chatProbeReportsReachableWithLatency() {
    ProviderProbeService.TierResult result = probes.probe(saved(baseUrl), Slot.SMALL, "small");

    assertThat(result.tier()).isEqualTo("small");
    assertThat(result.model()).isEqualTo("small");
    assertThat(result.reachable()).isTrue();
    assertThat(result.embeddingDimensions()).isNull();
    assertThat(seenKeys.get("chat")).isEqualTo("Bearer saved-key");
  }

  @Test
  void embeddingProbeReportsWidth() {
    ProviderProbeService.TierResult result = probes.probe(saved(baseUrl), Slot.EMBEDDING, "embed");

    assertThat(result.tier()).isEqualTo("embedding");
    assertThat(result.reachable()).isTrue();
    assertThat(result.embeddingDimensions()).isEqualTo(3);
  }

  @Test
  void savedKeyOnlyGoesToItsOwnHost() {
    ProviderConnection saved = saved("http://saved.example:11434");

    ProviderProbeService.TierResult elsewhere = probes.probe(draft(saved.id(), baseUrl, null), Slot.SMALL, "small");

    assertThat(elsewhere.reachable()).isFalse();
    assertThat(elsewhere.errorKind()).isEqualTo("api_key_required");
    assertThat(seenKeys).isEmpty();

    ProviderConnection home = saved("home", baseUrl, "home-key");
    ProviderProbeService.TierResult own = probes.probe(draft(home.id(), baseUrl + "/v1/", ""), Slot.SMALL, "small");

    assertThat(own.reachable()).isTrue();
    assertThat(seenKeys.get("chat")).isEqualTo("Bearer home-key");
  }

  @Test
  void authFailuresAreClassifiedWithoutEchoingTheKey() {
    chatStatus = 401;
    ProviderProbeService.TierResult chat = probes.probe(draft(null, baseUrl, "typed-key"), Slot.BIG, "big");

    assertThat(chat.reachable()).isFalse();
    assertThat(chat.errorKind()).isEqualTo("unauthorized");
    assertThat(chat.error()).doesNotContain("typed-key");
    assertThat(seenKeys.get("chat")).isEqualTo("Bearer typed-key");
  }

  @Test
  void unreachableHostsAreClassified() {
    server.stop(0);
    assertThat(probes.probe(draft(null, baseUrl, "k"), Slot.SMALL, "small").errorKind()).isEqualTo("unreachable");
  }
}
