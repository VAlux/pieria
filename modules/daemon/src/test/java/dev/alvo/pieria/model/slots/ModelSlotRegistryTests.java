package dev.alvo.pieria.model.slots;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.model.ProviderProbeService;
import dev.alvo.pieria.storage.SqliteProviderRepository;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.StringJoiner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The registry over a real temp-file SQLite database, with embedding probes answered by a local
 * OpenAI-compatible stub whose vector width each test sets.
 */
class ModelSlotRegistryTests {

  private Path dbFile;
  private HikariDataSource dataSource;
  private SqliteProviderRepository repo;
  private HttpServer server;
  private String stubUrl;
  private volatile int width = 1024;

  private ModelSlots slots;
  private ModelSlotRegistry registry;

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-registry-test-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    repo = new SqliteProviderRepository(JdbcClient.create(dataSource), new DataSourceTransactionManager(dataSource));

    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/v1/embeddings", exchange -> respond(exchange, embeddingBody(width)));
    server.start();
    stubUrl = "http://127.0.0.1:" + server.getAddress().getPort();

    slots = new ModelSlots(new PieriaProperties(null, null, null, null, null, null), Clock.systemUTC());
    registry = registry(slots);
    registry.start();
  }

  @AfterEach
  void tearDown() throws Exception {
    server.stop(0);
    dataSource.close();
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-wal"));
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-shm"));
  }

  private ModelSlotRegistry registry(ModelSlots target) {
    return new ModelSlotRegistry(repo, new SlotMemberFactory(WikiProperties.DEFAULT), target,
      new DefaultProviderSeeder(repo, DefaultProviderSeeder.BASE_URL), new ProviderProbeService(repo));
  }

  private static String embeddingBody(int width) {
    StringJoiner vector = new StringJoiner(",", "[", "]");
    for (int i = 0; i < width; i++) {
      vector.add("0.1");
    }
    return "{\"object\":\"list\",\"model\":\"e\",\"data\":[{\"object\":\"embedding\",\"index\":0,\"embedding\":"
      + vector + "}],\"usage\":{\"prompt_tokens\":1,\"total_tokens\":1}}";
  }

  private static void respond(HttpExchange exchange, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }

  private ProviderConnection seeded() {
    return registry.providers().stream().filter(p -> p.name().equals("ollama")).findFirst().orElseThrow();
  }

  private ProviderConnection stub(String name) {
    return registry.createProvider(new ProviderConnection(null, name, ProviderDialect.OPENAI, stubUrl, "stub-key",
      "", 4));
  }

  private static ModelAssignment assignment(Slot slot, SlotRole role, ProviderConnection provider, String model) {
    return new ModelAssignment(slot, role, provider.id(), model, "none", "", 0.0, 0.0, null);
  }

  @Test
  void deleteInUseProviderIsRefused() {
    ProviderConnection unused = stub("unused");

    assertThatThrownBy(() -> registry.deleteProvider(seeded().id()))
      .isInstanceOfSatisfying(ProviderInUseException.class, e -> assertThat(e.slots())
        .containsExactly("small primary", "big primary", "embedding primary"));

    registry.deleteProvider(unused.id());
    assertThat(registry.providers()).extracting(ProviderConnection::name).containsExactly("ollama");
  }

  @Test
  void updateKeepsKeyWhenBlank() {
    ProviderConnection saved = registry.createProvider(new ProviderConnection(null, "hosted", ProviderDialect.OPENAI,
      "https://api.example.com", "sk-1", "", 16));

    registry.updateProvider(saved.id(), new ProviderConnection(null, "renamed", ProviderDialect.OPENAI,
      "https://api.example.com/", null, "", 32));

    ProviderConnection stored = repo.provider(saved.id()).orElseThrow();
    assertThat(stored.name()).isEqualTo("renamed");
    assertThat(stored.apiKey()).isEqualTo("sk-1");
    assertThat(stored.maxConcurrentCalls()).isEqualTo(32);
  }

  @Test
  void changingBaseUrlWithoutKeyIsRejected() {
    ProviderConnection saved = registry.createProvider(new ProviderConnection(null, "hosted", ProviderDialect.OPENAI,
      "https://api.example.com", "sk-1", "", 16));

    assertThatThrownBy(() -> registry.updateProvider(saved.id(), new ProviderConnection(null, "hosted",
      ProviderDialect.OPENAI, "https://other.example.com", "", "", 16)))
      .isInstanceOfSatisfying(SlotValidationException.class, e -> {
        assertThat(e.code()).isEqualTo("api_key_required");
        assertThat(e.getMessage()).isEqualTo("enter the API key for the new base URL");
      });
    assertThat(repo.provider(saved.id()).orElseThrow().baseUrl()).isEqualTo("https://api.example.com");

    // A loopback target is exempt: local providers ignore the key.
    registry.updateProvider(saved.id(), new ProviderConnection(null, "hosted", ProviderDialect.OPENAI,
      "http://127.0.0.1:9999", null, "", 16));
    assertThat(repo.provider(saved.id()).orElseThrow().baseUrl()).isEqualTo("http://127.0.0.1:9999");
  }

  @Test
  void loopbackMoveWithoutKeyStoresNoKey() {
    ProviderConnection saved = registry.createProvider(new ProviderConnection(null, "hosted", ProviderDialect.OPENAI,
      "https://api.example.com", "sk-1", "", 16));

    registry.updateProvider(saved.id(), new ProviderConnection(null, "hosted", ProviderDialect.OPENAI,
      "http://127.0.0.1:9999", null, "", 16));

    ProviderConnection stored = repo.provider(saved.id()).orElseThrow();
    assertThat(stored.baseUrl()).isEqualTo("http://127.0.0.1:9999");
    assertThat(stored.apiKey()).isEmpty();
  }

  @Test
  void azureProviderWithoutKeyIsRejected() {
    assertThatThrownBy(() -> registry.createProvider(new ProviderConnection(null, "foundry", ProviderDialect.AZURE,
      "https://res.openai.azure.com", "", "2024-10-21", 4)))
      .isInstanceOf(SlotValidationException.class);
    assertThat(registry.providers()).extracting(ProviderConnection::name).doesNotContain("foundry");

    ProviderConnection keyless = registry.createProvider(new ProviderConnection(null, "keyless", ProviderDialect.OPENAI,
      "https://res.openai.azure.com", "", "2024-10-21", 4));
    assertThatThrownBy(() -> registry.updateProvider(keyless.id(), new ProviderConnection(null, "keyless",
      ProviderDialect.AZURE, "https://res.openai.azure.com", null, "2024-10-21", 4)))
      .isInstanceOf(SlotValidationException.class);
    assertThat(repo.provider(keyless.id()).orElseThrow().dialect()).isEqualTo(ProviderDialect.OPENAI);
  }

  @Test
  void aSaveWhoseMemberCannotBeBuiltLeavesTheAssignmentsUnchanged() {
    // Written straight to the repository: the registry itself refuses an azure provider with no key.
    ProviderConnection broken = repo.insertProvider(new ProviderConnection(null, "broken", ProviderDialect.AZURE,
      "https://res.openai.azure.com", "", "2024-10-21", 4));
    List<StoredAssignment> before = repo.assignments();

    assertThatThrownBy(() -> registry.updateSlot(Slot.SMALL, assignment(Slot.SMALL, SlotRole.PRIMARY, broken, "m"),
      null, false, false))
      .isInstanceOf(SlotValidationException.class);
    assertThatThrownBy(() -> registry.updateSlot(Slot.BIG, null, assignment(Slot.BIG, SlotRole.FALLBACK, broken, "m"),
      false, false))
      .isInstanceOf(SlotValidationException.class);

    assertThat(repo.assignments()).isEqualTo(before);
    assertThat(slots.snapshot(Slot.SMALL).primary().servedBy().providerName()).isEqualTo("ollama");
    assertThat(slots.snapshot(Slot.BIG).fallback()).isNull();
  }

  @Test
  void aKeylessAzureEditOfARunningProviderChangesNothing() {
    ProviderConnection keyless = registry.createProvider(new ProviderConnection(null, "keyless",
      ProviderDialect.OPENAI, stubUrl, "", "", 4));
    registry.updateSlot(Slot.BIG, null, assignment(Slot.BIG, SlotRole.FALLBACK, keyless, "big-2"), false, false);
    List<StoredAssignment> before = repo.assignments();

    // A keyless azure edit fails validation before anything is written or built.
    assertThatThrownBy(() -> registry.updateProvider(keyless.id(), new ProviderConnection(null, "keyless",
      ProviderDialect.AZURE, stubUrl, null, "2024-10-21", 4)))
      .isInstanceOf(SlotValidationException.class);

    assertThat(repo.provider(keyless.id()).orElseThrow().dialect()).isEqualTo(ProviderDialect.OPENAI);
    assertThat(repo.assignments()).isEqualTo(before);
    assertThat(slots.snapshot(Slot.BIG).fallback().provider().dialect()).isEqualTo(ProviderDialect.OPENAI);
  }

  @Test
  void providerNeedsAtLeastOneConcurrentCall() {
    assertThatThrownBy(() -> registry.createProvider(new ProviderConnection(null, "zero", ProviderDialect.OPENAI,
      stubUrl, "k", "", 0)))
      .isInstanceOf(SlotValidationException.class);
  }

  @Test
  void embeddingFallbackMustMatchModelAndWidth() {
    ProviderConnection other = stub("other");

    width = 768;
    assertThatThrownBy(() -> registry.updateSlot(Slot.EMBEDDING, null,
      assignment(Slot.EMBEDDING, SlotRole.FALLBACK, other, "mxbai-embed-large"), false, false))
      .isInstanceOf(SlotValidationException.class);

    width = 1024;
    assertThatThrownBy(() -> registry.updateSlot(Slot.EMBEDDING, null,
      assignment(Slot.EMBEDDING, SlotRole.FALLBACK, other, "nomic-embed-text"), false, false))
      .isInstanceOf(SlotValidationException.class);

    ModelSlotRegistry.SlotUpdate update = registry.updateSlot(Slot.EMBEDDING, null,
      assignment(Slot.EMBEDDING, SlotRole.FALLBACK, other, "mxbai-embed-large"), false, false);

    assertThat(update.restartRequired()).isFalse();
    SlotMember fallback = slots.snapshot(Slot.EMBEDDING).fallback();
    assertThat(fallback).isNotNull();
    assertThat(fallback.servedBy().providerName()).isEqualTo("other");
    assertThat(fallback.assignment().embeddingDimension()).isEqualTo(1024);
  }

  @Test
  void embeddingModelChangeNeedsAcknowledgement() {
    ProviderConnection other = stub("other");
    width = 768;

    assertThatThrownBy(() -> registry.updateSlot(Slot.EMBEDDING,
      assignment(Slot.EMBEDDING, SlotRole.PRIMARY, other, "nomic-embed-text"), null, false, false))
      .isInstanceOf(SlotValidationException.class)
      .hasMessage("changing the embedding model re-embeds every memory; acknowledge to continue")
      .extracting(e -> ((SlotValidationException) e).code()).isEqualTo("reembed_required");
    assertThat(repo.assignments()).noneMatch(StoredAssignment::pending);
  }

  @Test
  void acknowledgedEmbeddingChangeIsPendingAndRequiresRestart() {
    ProviderConnection other = stub("other");
    width = 768;

    ModelSlotRegistry.SlotUpdate update = registry.updateSlot(Slot.EMBEDDING,
      assignment(Slot.EMBEDDING, SlotRole.PRIMARY, other, "nomic-embed-text"), null, false, true);

    assertThat(update.restartRequired()).isTrue();
    assertThat(registry.runningEmbedding().model()).isEqualTo("mxbai-embed-large");
    assertThat(registry.runningEmbedding().dimension()).isEqualTo(1024);
    assertThat(slots.snapshot(Slot.EMBEDDING).primary().servedBy().model()).isEqualTo("mxbai-embed-large");
    assertThat(repo.assignments()).filteredOn(StoredAssignment::pending)
      .extracting(s -> s.assignment().model()).containsExactly("nomic-embed-text");
  }

  @Test
  void newEmbeddingPrimaryWithAMismatchedFallbackNeedsTheFallbackReplacedOrCleared() {
    ProviderConnection other = stub("other");
    registry.updateSlot(Slot.EMBEDDING, null,
      assignment(Slot.EMBEDDING, SlotRole.FALLBACK, other, "mxbai-embed-large"), false, false);
    width = 768;

    assertThatThrownBy(() -> registry.updateSlot(Slot.EMBEDDING,
      assignment(Slot.EMBEDDING, SlotRole.PRIMARY, other, "nomic-embed-text"), null, false, true))
      .isInstanceOf(SlotValidationException.class);

    ModelSlotRegistry.SlotUpdate update = registry.updateSlot(Slot.EMBEDDING,
      assignment(Slot.EMBEDDING, SlotRole.PRIMARY, other, "nomic-embed-text"),
      assignment(Slot.EMBEDDING, SlotRole.FALLBACK, stub("third"), "nomic-embed-text"), false, true);

    assertThat(update.restartRequired()).isTrue();
    assertThat(repo.assignments()).filteredOn(StoredAssignment::pending)
      .extracting(s -> s.assignment().role()).containsExactlyInAnyOrder(SlotRole.PRIMARY, SlotRole.FALLBACK);
    assertThat(slots.snapshot(Slot.EMBEDDING).fallback().servedBy().model()).isEqualTo("mxbai-embed-large");
  }

  @Test
  void embeddingPrimaryOnAnotherProviderWithTheSameModelIsLive() {
    ProviderConnection other = stub("other");

    ModelSlotRegistry.SlotUpdate update = registry.updateSlot(Slot.EMBEDDING,
      assignment(Slot.EMBEDDING, SlotRole.PRIMARY, other, "mxbai-embed-large"), null, false, false);

    assertThat(update.restartRequired()).isFalse();
    assertThat(slots.snapshot(Slot.EMBEDDING).primary().servedBy().providerName()).isEqualTo("other");
    assertThat(registry.runningEmbedding().provider().name()).isEqualTo("other");
    assertThat(repo.assignments()).noneMatch(StoredAssignment::pending);
  }

  @Test
  void pendingPromotedOnNextStart() {
    ProviderConnection other = stub("other");
    width = 768;
    registry.updateSlot(Slot.EMBEDDING,
      assignment(Slot.EMBEDDING, SlotRole.PRIMARY, other, "nomic-embed-text"), null, false, true);
    assertThat(registry.previousEmbeddingIfPromoted()).isNull();

    ModelSlots restarted = new ModelSlots(new PieriaProperties(null, null, null, null, null, null),
      Clock.systemUTC());
    ModelSlotRegistry next = registry(restarted);
    next.start();

    assertThat(next.previousEmbeddingIfPromoted()).isNotNull();
    assertThat(next.previousEmbeddingIfPromoted().model()).isEqualTo("mxbai-embed-large");
    assertThat(next.previousEmbeddingIfPromoted().dimension()).isEqualTo(1024);
    assertThat(next.runningEmbedding().model()).isEqualTo("nomic-embed-text");
    assertThat(next.runningEmbedding().dimension()).isEqualTo(768);
    assertThat(restarted.snapshot(Slot.EMBEDDING).primary().servedBy().model()).isEqualTo("nomic-embed-text");
  }

  @Test
  void mismatchedEmbeddingFallbackIsNotServed() {
    ProviderConnection other = stub("other");
    repo.putAssignment(new ModelAssignment(Slot.EMBEDDING, SlotRole.FALLBACK, other.id(), "nomic-embed-text",
      "", "", 0.0, 0.0, 768), false);

    ModelSlots restarted = new ModelSlots(new PieriaProperties(null, null, null, null, null, null),
      Clock.systemUTC());
    registry(restarted).start();

    assertThat(restarted.snapshot(Slot.EMBEDDING).primary().servedBy().model()).isEqualTo("mxbai-embed-large");
    assertThat(restarted.snapshot(Slot.EMBEDDING).fallback()).isNull();
  }

  @Test
  void smallSlotSwitchIsLive() {
    ProviderConnection other = stub("other");

    ModelSlotRegistry.SlotUpdate update = registry.updateSlot(Slot.SMALL,
      new ModelAssignment(Slot.SMALL, SlotRole.PRIMARY, other.id(), "new-small", "none", "", 0.0, 0.0, 512),
      null, false, false);

    assertThat(update.restartRequired()).isFalse();
    SlotMember primary = slots.snapshot(Slot.SMALL).primary();
    assertThat(primary.servedBy().model()).isEqualTo("new-small");
    assertThat(primary.servedBy().providerName()).isEqualTo("other");
    assertThat(primary.assignment().embeddingDimension()).isNull();
  }

  @Test
  void chatSlotValidatesProviderAndModel() {
    assertThatThrownBy(() -> registry.updateSlot(Slot.BIG,
      new ModelAssignment(Slot.BIG, SlotRole.PRIMARY, "no-such-provider", "m", "none", "", 0.0, 0.0, null),
      null, false, false))
      .isInstanceOf(SlotValidationException.class);
    assertThatThrownBy(() -> registry.updateSlot(Slot.BIG, assignment(Slot.BIG, SlotRole.PRIMARY, seeded(), " "),
      null, false, false))
      .isInstanceOf(SlotValidationException.class);
  }

  @Test
  void clearingAFallbackRemovesIt() {
    ProviderConnection other = stub("other");
    registry.updateSlot(Slot.BIG, null, assignment(Slot.BIG, SlotRole.FALLBACK, other, "big-2"), false, false);
    assertThat(slots.snapshot(Slot.BIG).fallback()).isNotNull();

    registry.updateSlot(Slot.BIG, null, null, true, false);

    assertThat(slots.snapshot(Slot.BIG).fallback()).isNull();
    assertThat(registry.usage()).doesNotContainKey(other.id());
  }

  @Test
  void anyRemoteCountsFallbacks() {
    assertThat(registry.anyRemote()).isFalse();
    ProviderConnection remote = registry.createProvider(new ProviderConnection(null, "hosted",
      ProviderDialect.OPENAI, "https://api.example.com", "sk-1", "", 16));
    assertThat(registry.anyRemote()).isFalse();

    registry.updateSlot(Slot.BIG, null, assignment(Slot.BIG, SlotRole.FALLBACK, remote, "gpt"), false, false);

    assertThat(registry.anyRemote()).isTrue();
    assertThat(registry.usage().get(remote.id())).containsExactly("big fallback");
  }

  @Test
  void seedingFailureStopsStartup() {
    InMemoryProviderRepository failing = new InMemoryProviderRepository() {
      @Override
      public synchronized void seed(ProviderConnection provider, List<ModelAssignment> primaries) {
        throw new IllegalArgumentException("disk full");
      }
    };
    ModelSlotRegistry broken = new ModelSlotRegistry(failing, new SlotMemberFactory(WikiProperties.DEFAULT),
      new ModelSlots(new PieriaProperties(null, null, null, null, null, null), Clock.systemUTC()),
      new DefaultProviderSeeder(failing, DefaultProviderSeeder.BASE_URL), new ProviderProbeService(failing));

    assertThatThrownBy(broken::start)
      .isInstanceOf(IllegalStateException.class)
      .hasMessageStartingWith("could not create the initial model provider: ");
  }
}
