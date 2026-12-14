package dev.alvo.pieria.evaluation;

import com.sun.net.httpserver.HttpServer;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.model.ProviderProbeService;
import dev.alvo.pieria.model.slots.DefaultProviderSeeder;
import dev.alvo.pieria.model.slots.ModelAssignment;
import dev.alvo.pieria.model.slots.ModelSlotRegistry;
import dev.alvo.pieria.model.slots.ModelSlots;
import dev.alvo.pieria.model.slots.ModelSlotsService;
import dev.alvo.pieria.model.slots.ProviderConnection;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotMemberFactory;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.model.slots.StoredAssignment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.StringJoiner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EvalModelsTests {

  @TempDir
  Path dir;

  private HttpServer server;
  private String stubUrl;
  private ModelSlotRegistry registry;
  private ModelSlotsService service;

  @BeforeEach
  void setUp() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/v1/embeddings", exchange -> {
      StringJoiner vector = new StringJoiner(",", "[", "]");
      for (int i = 0; i < 768; i++) {
        vector.add("0.1");
      }
      byte[] body = ("{\"object\":\"list\",\"model\":\"e\",\"data\":[{\"object\":\"embedding\",\"index\":0,"
        + "\"embedding\":" + vector + "}],\"usage\":{\"prompt_tokens\":1,\"total_tokens\":1}}")
        .getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(200, body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
    });
    server.start();
    stubUrl = "http://127.0.0.1:" + server.getAddress().getPort();

    MapProviderRepository repo = new MapProviderRepository();
    ModelSlots slots = new ModelSlots(new PieriaProperties(null, null, null, null, null, null), Clock.systemUTC());
    ProviderProbeService probe = new ProviderProbeService(repo);
    registry = new ModelSlotRegistry(repo, new SlotMemberFactory(WikiProperties.DEFAULT), slots,
      new DefaultProviderSeeder(repo, stubUrl), probe);
    registry.start();
    service = new ModelSlotsService(registry, slots, probe, Clock.systemUTC());
  }

  @AfterEach
  void tearDown() {
    server.stop(0);
  }

  @Test
  void appliesProvidersAndSlotsByName() throws IOException {
    Path file = dir.resolve("models.json");
    Files.writeString(file, """
      {"providers": [
         {"name": "remote", "dialect": "openai", "baseUrl": "%s", "apiKey": "remote-key", "maxConcurrentCalls": 3}],
       "slots": {
         "small": {"primary": {"provider": "remote", "model": "remote-small"},
                   "fallback": {"provider": "ollama", "model": "local-small", "inputPricePerMillion": 0.5}},
         "big": {"primary": {"provider": "remote", "model": "remote-big", "disabledEffort": "low"}},
         "embedding": {"primary": {"provider": "remote", "model": "remote-embed"}}}}
      """.formatted(stubUrl));

    EvalModels.read(file).apply(service);

    ProviderConnection remote = registry.providers().stream().filter(p -> p.name().equals("remote")).findFirst()
      .orElseThrow();
    assertThat(remote.maxConcurrentCalls()).isEqualTo(3);
    ProviderConnection ollama = registry.providers().stream().filter(p -> p.name().equals("ollama")).findFirst()
      .orElseThrow();

    assertThat(running(Slot.SMALL, SlotRole.PRIMARY).providerId()).isEqualTo(remote.id());
    assertThat(running(Slot.SMALL, SlotRole.PRIMARY).model()).isEqualTo("remote-small");
    assertThat(running(Slot.SMALL, SlotRole.FALLBACK).providerId()).isEqualTo(ollama.id());
    assertThat(running(Slot.SMALL, SlotRole.FALLBACK).inputPricePerMillion()).isEqualTo(0.5);
    assertThat(running(Slot.BIG, SlotRole.PRIMARY).model()).isEqualTo("remote-big");
    assertThat(running(Slot.BIG, SlotRole.PRIMARY).disabledEffort()).isEqualTo("low");
    // A different embedding model is saved for the next start, acknowledged by the file.
    StoredAssignment embedding = registry.assignments().stream()
      .filter(s -> s.pending() && s.assignment().slot() == Slot.EMBEDDING).findFirst().orElseThrow();
    assertThat(embedding.assignment().model()).isEqualTo("remote-embed");
    assertThat(embedding.assignment().embeddingDimension()).isEqualTo(768);
  }

  @Test
  void leftOutLimitsEffortsAndPricesTakeTheServicesDefaults() throws IOException {
    Path file = dir.resolve("models.json");
    Files.writeString(file, """
      {"providers": [{"name": "plain", "dialect": "openai", "baseUrl": "%s", "apiKey": "k"}],
       "slots": {"big": {"primary": {"provider": "plain", "model": "plain-big"}}}}
      """.formatted(stubUrl));

    EvalModels.read(file).apply(service);

    assertThat(registry.providers().stream().filter(p -> p.name().equals("plain")).findFirst().orElseThrow()
      .maxConcurrentCalls()).isEqualTo(8);
    ModelAssignment big = running(Slot.BIG, SlotRole.PRIMARY);
    assertThat(big.disabledEffort()).isEqualTo("none");
    assertThat(big.enabledEffort()).isEmpty();
    assertThat(big.inputPricePerMillion()).isZero();
    assertThat(big.outputPricePerMillion()).isZero();
  }

  @Test
  void unknownProviderNameFails() throws IOException {
    Path file = dir.resolve("models.json");
    Files.writeString(file, """
      {"slots": {"small": {"primary": {"provider": "nowhere", "model": "m"}}}}
      """);

    assertThatThrownBy(() -> EvalModels.read(file).apply(service))
      .isInstanceOf(IllegalArgumentException.class)
      .hasMessageContaining("nowhere");
  }

  @Test
  void unknownFieldFailsTheRead() throws IOException {
    Path file = dir.resolve("models.json");
    Files.writeString(file, """
      {"slot": {}}
      """);

    assertThatThrownBy(() -> EvalModels.read(file)).isInstanceOf(IllegalArgumentException.class);
  }

  private ModelAssignment running(Slot slot, SlotRole role) {
    return registry.assignments().stream()
      .filter(s -> !s.pending() && s.assignment().slot() == slot && s.assignment().role() == role)
      .map(StoredAssignment::assignment).findFirst().orElseThrow();
  }
}
