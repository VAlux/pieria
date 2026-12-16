package dev.alvo.pieria.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.model.slots.ModelAssignment;
import dev.alvo.pieria.model.slots.ProviderConnection;
import dev.alvo.pieria.model.slots.ProviderDialect;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotMemberFactory;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.model.slots.SlotSnapshot;
import dev.alvo.pieria.model.slots.TestSlots;
import dev.alvo.pieria.model.usage.InferenceUsageAccumulator;
import dev.alvo.pieria.model.usage.InferenceUsageSink;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class WikiModelGatewayTests {
  private static final String COMPLETION = """
    {"id":"c1","object":"chat.completion","created":1,"model":"large","choices":[{"index":0,
    "message":{"role":"assistant","content":"hello"},"finish_reason":"stop"}],
    "usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}""";

  private static HttpServer server(int status, String body, AtomicInteger calls) throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/v1/chat/completions", exchange -> {
      calls.incrementAndGet();
      byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(status, bytes.length);
      try (var output = exchange.getResponseBody()) { output.write(bytes); }
    });
    server.start();
    return server;
  }

  private static OpenAiModelGateway gateway(HttpServer server) {
    var properties = new PieriaProperties(null, null, new PieriaProperties.Model(null, null, null), null, null, null);
    var connection = new ProviderConnection("fixture", "fixture", ProviderDialect.OPENAI,
      "http://127.0.0.1:" + server.getAddress().getPort(), "fixture", "", 1);
    var assignment = new ModelAssignment(Slot.BIG, SlotRole.PRIMARY, connection.id(), "large", "none", "", 0.0, 0.0, null);
    var slots = TestSlots.slots(properties);
    slots.install(new SlotSnapshot(Slot.BIG, new SlotMemberFactory(WikiProperties.DEFAULT).build(assignment, connection), null));
    return new OpenAiModelGateway(slots, properties);
  }

  @Test void outlineAndArticleCallsUseTheBigSlotAndReportTheServingMember() throws Exception {
    var calls = new AtomicInteger();
    var server = server(200, COMPLETION, calls);
    try {
      var gateway = gateway(server);
      var usage = new InferenceUsageAccumulator();
      try (var ignored = InferenceUsageSink.bind(usage)) {
        assertThat(gateway.writeWikiOutline("outline prompt")).isEqualTo("hello");
        assertThat(gateway.writeWikiArticle("article prompt", 100)).isEqualTo("hello");
      }
      assertThat(calls.get()).isEqualTo(2);
      assertThat(usage.servedBy(Slot.BIG)).hasSize(1)
        .allSatisfy(s -> {
          assertThat(s.role()).isEqualTo(SlotRole.PRIMARY);
          assertThat(s.model()).isEqualTo("large");
        });
    } finally {
      server.stop(0);
    }
  }

  @Test void providerFailureMakesOneAttemptAndSurfacesAsModelUnavailable() throws Exception {
    var calls = new AtomicInteger();
    var server = server(500, "{\"error\":{\"message\":\"down\",\"type\":\"server_error\"}}", calls);
    try {
      var gateway = gateway(server);
      assertThrows(ModelUnavailableException.class, () -> gateway.writeWikiOutline("p"));
      assertThat(calls.get()).isEqualTo(1);
      assertThrows(ModelUnavailableException.class, () -> gateway.writeWikiArticle("p", 50));
      assertThat(calls.get()).isEqualTo(2);
    } finally {
      server.stop(0);
    }
  }
}
