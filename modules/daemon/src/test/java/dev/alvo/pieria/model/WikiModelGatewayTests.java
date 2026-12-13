package dev.alvo.pieria.model;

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
import dev.alvo.pieria.wiki.WikiData.Bundle;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class WikiModelGatewayTests {
  @Test void providerFailureMakesOneTransportAttemptSoTheQueueOwnsRetryBudget() throws Exception {
    var calls = new AtomicInteger();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/v1/chat/completions", exchange -> {
      calls.incrementAndGet();
      byte[] body = "{\"error\":{\"message\":\"fixture unavailable\",\"type\":\"server_error\"}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(500, body.length);
      try (var output = exchange.getResponseBody()) { output.write(body); }
    });
    server.start();
    try {
      var properties = new PieriaProperties(null, null,
        new PieriaProperties.Model(null, null, null), null, null, null);
      var connection = new ProviderConnection("fixture", "fixture", ProviderDialect.OPENAI,
        "http://127.0.0.1:" + server.getAddress().getPort(), "fixture", "", 1);
      var assignment = new ModelAssignment(Slot.BIG, SlotRole.PRIMARY, connection.id(), "large", "none", "",
        0.0, 0.0, null);
      var slots = TestSlots.slots(properties);
      slots.install(new SlotSnapshot(Slot.BIG,
        new SlotMemberFactory(WikiProperties.DEFAULT).build(assignment, connection), null));
      var gateway = new OpenAiModelGateway(slots, properties);
      var bundle = new Bundle("page", "Topic", 1, 1, "fingerprint", "rendering", null, 0,
        List.of(), List.of(), List.of(), 0, 0, 100, null);
      assertThrows(RuntimeException.class, () -> gateway.synthesizeWiki(bundle));
      assertEquals(1, calls.get());
    } finally {
      server.stop(0);
    }
  }
}
