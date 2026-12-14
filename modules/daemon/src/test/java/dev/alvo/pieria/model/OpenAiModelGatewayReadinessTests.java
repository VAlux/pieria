package dev.alvo.pieria.model;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpExchange;
import com.openai.core.http.Headers;
import com.openai.errors.RateLimitException;
import com.sun.net.httpserver.HttpServer;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.model.provider.AzureModelProviderAdapter;
import dev.alvo.pieria.model.provider.ModelProviderAdapter;
import dev.alvo.pieria.model.provider.OllamaModelProviderAdapter;
import dev.alvo.pieria.model.slots.ModelSlots;
import dev.alvo.pieria.model.slots.ProviderConnection;
import dev.alvo.pieria.model.slots.ProviderDialect;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.model.slots.SlotSnapshot;
import dev.alvo.pieria.model.slots.TestSlots;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link OpenAiModelGateway#isExtractionModelUsable()} against a throwaway local OpenAI-compatible
 * server: a provider that answers is not enough, it must also list the configured extraction model.
 * Nothing leaves the machine and no model is invoked.
 */
class OpenAiModelGatewayReadinessTests {

  private HttpServer server;
  private String baseUrl;
  private volatile int modelsStatus = 200;
  private volatile List<String> served = List.of("small", "large");
  private final Map<String, String> seenAuthorization = new ConcurrentHashMap<>();

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/v1/models", exchange -> {
      seenAuthorization.put("models", String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
      String data = String.join(",", served.stream().map(id -> "{\"id\":\"" + id + "\",\"object\":\"model\"}").toList());
      respond(exchange, modelsStatus, modelsStatus == 200
        ? "{\"object\":\"list\",\"data\":[" + data + "]}"
        : "{\"error\":{\"message\":\"no\"}}");
    });
    // Any other path, as Ollama's root does: the server is up.
    server.createContext("/", exchange -> respond(exchange, 200, "Ollama is running"));
    server.start();
    baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private static void respond(HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }

  private static OpenAiModelGateway gateway(String baseUrl, String type, ModelProviderAdapter adapter) {
    PieriaProperties properties = new PieriaProperties(null, null,
      new PieriaProperties.Model(null, null, null),
      null, null, null);
    ProviderConnection provider = new ProviderConnection("local", "local",
      ProviderDialect.fromWire(type), baseUrl, "the-key", "2024-10-21", 4);
    ModelSlots slots = TestSlots.slots(properties);
    slots.install(new SlotSnapshot(Slot.SMALL, TestSlots.member(Slot.SMALL, SlotRole.PRIMARY, provider, adapter,
      "small", "none", "", null, null), null));
    return new OpenAiModelGateway(slots, properties);
  }

  private OpenAiModelGateway openAi() {
    return gateway(baseUrl, "openai", new OllamaModelProviderAdapter());
  }

  @Test
  void aServedExtractionModelIsUsable() {
    assertThat(openAi().isExtractionModelUsable()).isTrue();
    assertThat(seenAuthorization.get("models")).isEqualTo("Bearer the-key");
  }

  @Test
  void anUntaggedModelMatchesTheLatestTagOllamaListsItUnder() {
    served = List.of("small:latest", "large:latest");

    assertThat(openAi().isExtractionModelUsable()).isTrue();
  }

  @Test
  void aModelTheProviderDoesNotServeIsUnusableThoughTheProviderIsReachable() {
    served = List.of("large", "small:8b");
    OpenAiModelGateway gateway = openAi();

    assertThat(gateway.isModelProviderReachable()).isTrue();
    assertThat(gateway.isExtractionModelUsable()).isFalse();
  }

  @Test
  void aRejectedKeyIsUnusable() {
    modelsStatus = 401;
    OpenAiModelGateway gateway = openAi();

    assertThat(gateway.isModelProviderReachable()).isTrue();
    assertThat(gateway.isExtractionModelUsable()).isFalse();
  }

  @Test
  void aBaseUrlThatAlreadyEndsInV1ListsTheSameModels() {
    assertThat(gateway(baseUrl + "/v1/", "openai", new OllamaModelProviderAdapter()).isExtractionModelUsable()).isTrue();
  }

  @Test
  void anUnreachableProviderIsUnusable() {
    server.stop(0);

    assertThat(openAi().isExtractionModelUsable()).isFalse();
  }

  @Test
  void aMissingModelIsWarnedOnceNamingTheModelsTheProviderLists() {
    served = List.of("large", "small:8b");
    OpenAiModelGateway gateway = openAi();

    List<ILoggingEvent> events = captured(() -> {
      gateway.isExtractionModelUsable();
      gateway.isExtractionModelUsable();
    });

    assertThat(events).filteredOn(e -> e.getLevel() == Level.WARN).singleElement().satisfies(e ->
      assertThat(e.getFormattedMessage())
        .contains("'small'").contains("the small slot").contains("large, small:8b")
        .doesNotContain(baseUrl));
  }

  @Test
  void anEmptyOrUnreadableModelListIsNamedAsSuch() {
    modelsStatus = 401;
    OpenAiModelGateway gateway = openAi();

    List<ILoggingEvent> events = captured(gateway::isExtractionModelUsable);

    assertThat(events).filteredOn(e -> e.getLevel() == Level.WARN).singleElement().satisfies(e ->
      assertThat(e.getFormattedMessage()).contains("'small'").contains("no models"));
  }

  @Test
  void theModelComingBackIsLoggedAndALaterLossIsWarnedAgain() {
    served = List.of("large");
    OpenAiModelGateway gateway = openAi();

    List<ILoggingEvent> events = captured(() -> {
      gateway.isExtractionModelUsable();
      served = List.of("small", "large");
      gateway.isExtractionModelUsable();
      gateway.isExtractionModelUsable();
      served = List.of("large");
      gateway.isExtractionModelUsable();
    });

    assertThat(events).extracting(ILoggingEvent::getLevel).containsExactly(Level.WARN, Level.INFO, Level.WARN);
    assertThat(events.get(1).getFormattedMessage()).contains("'small'").contains("available again");
  }

  @Test
  void aServedModelLogsNothing() {
    assertThat(captured(() -> openAi().isExtractionModelUsable())).isEmpty();
  }

  /** Readiness log lines (INFO and up) emitted by the gateway while {@code work} runs. */
  private static List<ILoggingEvent> captured(Runnable work) {
    Logger logger = (Logger) LoggerFactory.getLogger(OpenAiModelGateway.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      work.run();
    } finally {
      logger.detachAppender(appender);
    }
    return appender.list.stream()
      .filter(e -> e.getLevel().isGreaterOrEqual(Level.INFO))
      .filter(e -> e.getFormattedMessage().contains("extraction model"))
      .toList();
  }

  @Test
  void azureCannotListItsDeploymentsSoReachabilityDecides() {
    served = List.of();
    OpenAiModelGateway azure = gateway(baseUrl, "azure", new AzureModelProviderAdapter());

    assertThat(azure.isExtractionModelUsable()).as("no model list, but the endpoint answers").isTrue();

    server.stop(0);
    assertThat(azure.isExtractionModelUsable()).isFalse();
  }

  @Test
  void primaryReachableButModelMissingIsNotUsableEvenWithFallback() throws IOException {
    served = List.of("large");
    HttpServer fallbackServer = modelServer(List.of("small-fallback"));
    try {
      Gateway g = withFallback(fallbackServer);

      List<ILoggingEvent> events = captured(() ->
        assertThat(g.gateway().isExtractionModelUsable()).as("the router would 404 on the primary").isFalse());

      assertThat(events).filteredOn(e -> e.getLevel() == Level.WARN).singleElement().satisfies(e ->
        assertThat(e.getFormattedMessage()).contains("'small'").contains("large"));
    } finally {
      fallbackServer.stop(0);
    }
  }

  @Test
  void primaryUnreachableFallbackListingIsUsable() throws IOException {
    HttpServer fallbackServer = modelServer(List.of("small-fallback"));
    try {
      Gateway g = withFallback(fallbackServer);
      server.stop(0);

      List<ILoggingEvent> events = captured(() ->
        assertThat(g.gateway().isExtractionModelUsable()).isTrue());

      assertThat(events).filteredOn(e -> e.getLevel() == Level.WARN).singleElement().satisfies(e ->
        assertThat(e.getFormattedMessage()).as("the primary's missing model is still reported").contains("'small'"));
    } finally {
      fallbackServer.stop(0);
    }
  }

  @Test
  void coolingDownOnFallbackJudgesFallback() throws IOException {
    HttpServer fallbackServer = modelServer(List.of("something-else"));
    try {
      Gateway g = withFallback(fallbackServer);
      assertThat(g.gateway().isExtractionModelUsable()).as("on its primary, which lists its model").isTrue();

      g.slots().call(Slot.SMALL, "extract", member -> member.chat().prompt().user("q").call().content());
      assertThat(g.slots().states().getFirst().serving()).isEqualTo(SlotRole.FALLBACK);

      assertThat(g.gateway().isExtractionModelUsable()).as("the fallback no longer lists its model").isFalse();
    } finally {
      fallbackServer.stop(0);
    }
  }

  @Test
  void theCooldownIsJudgedOnTheRoutersClock() throws IOException {
    HttpServer fallbackServer = modelServer(List.of("something-else"));
    try {
      // The router's clock is years behind the wall clock: its cooldown has not run out on it.
      Gateway g = withFallback(fallbackServer,
        java.time.Clock.fixed(java.time.Instant.parse("2020-01-01T00:00:00Z"), java.time.ZoneOffset.UTC));
      g.slots().call(Slot.SMALL, "extract", member -> member.chat().prompt().user("q").call().content());

      assertThat(g.gateway().isExtractionModelUsable()).as("still cooling down on the router's clock").isFalse();
    } finally {
      fallbackServer.stop(0);
    }
  }

  private record Gateway(OpenAiModelGateway gateway, ModelSlots slots) {
  }

  /**
   * The stub server as the small slot's primary (model {@code small}, rate-limited when called) and
   * {@code fallbackServer} as its fallback (model {@code small-fallback}, answering when called). One
   * attempt per member, so the first call moves the slot to its fallback.
   */
  private Gateway withFallback(HttpServer fallbackServer) {
    return withFallback(fallbackServer, java.time.Clock.systemUTC());
  }

  private Gateway withFallback(HttpServer fallbackServer, java.time.Clock clock) {
    PieriaProperties properties = new PieriaProperties(null, null,
      new PieriaProperties.Model(null,
        new PieriaProperties.Model.Retry(1, 0, 0, 1.0, 0), null),
      null, null, null);
    ProviderConnection primaryProvider = new ProviderConnection("p1", "primary", ProviderDialect.OPENAI, baseUrl,
      "the-key", "2024-10-21", 4);
    ProviderConnection fallbackProvider = new ProviderConnection("p2", "fallback", ProviderDialect.OPENAI,
      "http://127.0.0.1:" + fallbackServer.getAddress().getPort(), "the-key", "2024-10-21", 4);
    ChatModel rateLimited = prompt -> {
      throw RateLimitException.builder().headers(Headers.builder().build()).build();
    };
    ChatModel answering = prompt -> new ChatResponse(List.of(new Generation(new AssistantMessage("ok"))));
    ModelSlots slots = new ModelSlots(properties, clock);
    slots.install(new SlotSnapshot(Slot.SMALL,
      TestSlots.member(Slot.SMALL, SlotRole.PRIMARY, primaryProvider, new OllamaModelProviderAdapter(), "small",
        "none", "", TestSlots.chat(rateLimited, "small"), null),
      TestSlots.member(Slot.SMALL, SlotRole.FALLBACK, fallbackProvider, new OllamaModelProviderAdapter(),
        "small-fallback", "none", "", TestSlots.chat(answering, "small-fallback"), null)));
    return new Gateway(new OpenAiModelGateway(slots, properties), slots);
  }

  /** A second local provider that lists {@code models} and answers any other path. */
  private static HttpServer modelServer(List<String> models) throws IOException {
    HttpServer other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    String data = String.join(",", models.stream().map(id -> "{\"id\":\"" + id + "\",\"object\":\"model\"}").toList());
    other.createContext("/v1/models", exchange -> respond(exchange, 200, "{\"object\":\"list\",\"data\":[" + data + "]}"));
    other.createContext("/", exchange -> respond(exchange, 200, "Ollama is running"));
    other.start();
    return other;
  }
}
