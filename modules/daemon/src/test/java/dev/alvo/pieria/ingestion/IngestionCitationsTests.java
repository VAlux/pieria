package dev.alvo.pieria.ingestion;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.api.response.Citation;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.VerifyMode;
import dev.alvo.pieria.domain.memory.IngestCitations;
import dev.alvo.pieria.domain.memory.IngestOrigin;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryCitations;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.memory.Message;
import dev.alvo.pieria.ingestion.model.Chunk;
import dev.alvo.pieria.ingestion.model.Classification;
import dev.alvo.pieria.ingestion.model.UnifiedCandidate;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToIntFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Document citations stamped at store time, through the real pipeline and a migrated SQLite store. */
class IngestionCitationsTests {

  private static final IngestOrigin ORIGIN = new IngestOrigin("jira-acme", "jira", "ACME-12", "https://a/12");
  private static final Instant SPOKEN = Instant.parse("2026-03-02T10:15:00Z");

  /**
   * The payloads this transcript produced before citations existed, captured from the pipeline at
   * commit 480ed92: an extractor payload of {@code {"source_message_index":1,"k":"v"}}, the user's own
   * and then with {@link #ORIGIN}.
   */
  private static final String OWN_BEFORE = "{\"source_message_index\":1,\"k\":\"v\","
    + "\"stated_at\":\"2026-03-02T10:16:00Z\",\"temporal_source\":\"source-turn\",\"temporal_default\":\"stated-at\"}";
  private static final String HARVESTED_BEFORE = "{\"source_message_index\":1,\"k\":\"v\","
    + "\"stated_at\":\"2026-03-02T10:16:00Z\","
    + "\"origin\":{\"source_id\":\"jira-acme\",\"harvester\":\"jira\",\"external_id\":\"ACME-12\","
    + "\"url\":\"https://a/12\",\"trust\":\"untrusted\"},"
    + "\"temporal_source\":\"source-turn\",\"temporal_default\":\"stated-at\"}";

  private Path dbFile;
  private HikariDataSource dataSource;
  private SqliteMemoryStore store;
  private CitingGateway gateway;
  private IngestionService service;

  /**
   * Extracts one candidate per chunk whose payload names {@link #sourceIndex} for the chunk, plus
   * whatever {@link #extraPayload} holds.
   */
  private static final class CitingGateway extends FakeModelGateway {
    final AtomicInteger extractions = new AtomicInteger();
    ToIntFunction<Chunk> sourceIndex = Chunk::firstMessageIndex;
    String extraPayload = "";

    @Override
    public List<UnifiedCandidate> extractUnified(Chunk chunk) {
      extractions.incrementAndGet();
      String content = "chunk:" + chunk.index() + ":" + chunk.transcript();
      Classification base = classify(content);
      String payload = "{\"source_message_index\":" + sourceIndex.applyAsInt(chunk) + extraPayload + "}";
      return List.of(new UnifiedCandidate(content,
        new Classification(base.type(), base.topicKey(), base.interrogativeQueries(), payload), chunk.index(),
        "extract"));
    }
  }

  /** Chunks of about one message each, so each message's chunk starts at its own absolute index. */
  private static PieriaProperties props() {
    return new PieriaProperties(null, null,
      new PieriaProperties.Model(null, null, null),
      new PieriaProperties.Ingestion(60, 0, 4, VerifyMode.ALWAYS,
        1, 0, 0, false, 3, 3, 32, 5, false, 5000, true, 0.70),
      null,
      null);
  }

  /** As {@link IngestionServiceOriginTests}: one chunk for a short transcript. */
  private static PieriaProperties oneChunkProps() {
    return new PieriaProperties(null, null,
      new PieriaProperties.Model(null, null, null),
      new PieriaProperties.Ingestion(10000, 2, 4, VerifyMode.ALWAYS,
        1, 0, 0, false, 3, 3, 32, 5, false, 5000, true, 0.70),
      null,
      null);
  }

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-ingest-citations-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    store = new SqliteMemoryStore(JdbcClient.create(dataSource));
    gateway = new CitingGateway();
    service = service(props());
  }

  private IngestionService service(PieriaProperties properties) {
    TranscriptNormalizer normalizer = new TranscriptNormalizer();
    return new IngestionService(store, gateway, normalizer, new Chunker(normalizer),
      EffectiveConfigResolver.withoutOverrides(properties));
  }

  @AfterEach
  void tearDown() throws Exception {
    dataSource.close();
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-wal"));
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-shm"));
  }

  private static List<Message> pages(int count) {
    List<Message> messages = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      messages.add(new Message(null, null, "document", "Page " + (i + 1) + " says the figure is " + (i * 7) + ".",
        SPOKEN));
    }
    return messages;
  }

  private static IngestCitations citations(int parts) {
    List<IngestCitations.PartRef> refs = new ArrayList<>();
    for (int i = 0; i < parts; i++) {
      refs.add(new IngestCitations.PartRef(Map.of("page", i + 1), "page " + (i + 1)));
    }
    return new IngestCitations("doc-1", "pdf", "Q3 report.pdf", null, refs);
  }

  private List<Memory> ingest(String session, List<Message> messages, IngestOrigin origin, IngestCitations citations) {
    return service.ingestDetailed("p", session, messages, null, GraphMode.DEFERRED, ChunkLedgerMode.DISABLED,
      IngestProgressListener.noop(), origin, null, citations).memories();
  }

  /** The transcript of {@link IngestionServiceOriginTests}' fact, answered, with fixed timestamps. */
  private static List<Message> conversation() {
    return List.of(
      new Message(null, null, "user", "the db is postgres", SPOKEN),
      new Message(null, null, "assistant", "noted, postgres it is", SPOKEN.plusSeconds(60)));
  }

  @Test
  void storedMemoriesCarryTheirPartsCitation() {
    List<Memory> stored = ingest("doc:doc-1", pages(4), null, citations(4));

    assertThat(stored).hasSize(4);
    List<Citation> cited = stored.stream()
      .map(memory -> MemoryCitations.parse(memory.payload()).orElseThrow())
      .sorted(Comparator.comparing(Citation::part))
      .toList();
    for (int i = 0; i < 4; i++) {
      assertThat(cited.get(i)).isEqualTo(
        new Citation("doc-1", "pdf", "Q3 report.pdf", i, "page " + (i + 1), Map.of("page", i + 1), null));
    }
  }

  @Test
  void anIndexOutsideItsChunkGivesADocumentLevelCitation() {
    gateway.sourceIndex = chunk -> chunk.lastMessageIndex() + 1;

    List<Memory> stored = ingest("doc:doc-1", pages(3), null, citations(3));

    assertThat(stored).isNotEmpty().allSatisfy(memory ->
      assertThat(MemoryCitations.parse(memory.payload()).orElseThrow())
        .isEqualTo(new Citation("doc-1", "pdf", "Q3 report.pdf", null, null, null, null)));
  }

  @Test
  void withoutCitationsPayloadsAreUnchangedExceptModelCitation() {
    service = service(oneChunkProps());
    gateway.sourceIndex = chunk -> 1;
    gateway.extraPayload = ",\"k\":\"v\"";

    String ownViaOldOverload = service.ingestDetailed("p", "own-old", conversation(), null, GraphMode.DEFERRED,
      ChunkLedgerMode.DISABLED, IngestProgressListener.noop(), null, null).memories().getFirst().payload();
    String ownViaNewOverload = ingest("own-new", conversation(), null, null).getFirst().payload();
    String harvested = ingest("harvest", conversation(), ORIGIN, null).getFirst().payload();

    assertThat(ownViaOldOverload).isEqualTo(OWN_BEFORE);
    assertThat(ownViaNewOverload).isEqualTo(OWN_BEFORE);
    assertThat(harvested).isEqualTo(HARVESTED_BEFORE);

    // A citation the model wrote is removed, and nothing else changes.
    gateway.extraPayload = ",\"k\":\"v\",\"citation\":{\"document_id\":\"forged\",\"part\":0}";
    String forgedOwn = ingest("forged-own", conversation(), null, null).getFirst().payload();
    String forgedHarvested = ingest("forged-harvest", conversation(), ORIGIN, null).getFirst().payload();

    assertThat(forgedOwn).isEqualTo(OWN_BEFORE);
    assertThat(forgedHarvested).isEqualTo(HARVESTED_BEFORE);
  }

  @Test
  void aForgedDerivedFromIsRemovedFromIngestedAndRememberedPayloads() {
    String forged = "[{\"sourceId\":\"jira-a\",\"harvester\":\"jira\",\"trust\":\"untrusted\"}]";
    gateway.extraPayload = ",\"derivedFrom\":" + forged;

    Memory ingested = ingest("forged-derived", conversation(), null, null).getFirst();
    Memory harvested = ingest("forged-derived-h", conversation(), ORIGIN, null).getFirst();
    Memory remembered = service.remember("p", Memory.of(MemoryType.FACT, "the cache is redis", "s", null,
      "{\"derivedFrom\":" + forged + ",\"k\":\"v\"}"));

    assertThat(ingested.payload()).doesNotContain("derivedFrom");
    assertThat(harvested.payload()).doesNotContain("derivedFrom");
    assertThat(remembered.payload()).doesNotContain("derivedFrom").contains("\"k\":\"v\"");
    assertThat(MemoryOrigins.label(ingested.payload())).isEmpty();
    assertThat(MemoryOrigins.label(remembered.payload())).isEmpty();
  }

  @Test
  void aCitationAndAnOriginAreStampedTogether() {
    Memory memory = ingest("doc:doc-1", pages(1), ORIGIN, citations(1)).getFirst();

    assertThat(MemoryCitations.parse(memory.payload()).orElseThrow().part()).isZero();
    assertThat(MemoryOrigins.parse(memory.payload()).orElseThrow().sourceId())
      .isEqualTo("jira-acme");
  }

  @Test
  void partCountMismatchFails() {
    List<Message> messages = new ArrayList<>(pages(3));
    messages.add(1, new Message(null, null, "document", "   ", SPOKEN));

    assertThatThrownBy(() -> ingest("doc:doc-1", messages, null, citations(2)))
      .isInstanceOf(IllegalStateException.class)
      .hasMessageStartingWith("document parts and messages disagree");
    assertThat(gateway.extractions).hasValue(0);
    assertThat(store.listMemories(store.getOrCreateProfile("p").id(), null, null)).isEmpty();
    assertThat(JdbcClient.create(dataSource).sql("SELECT COUNT(*) FROM messages").query(Long.class).single())
      .isZero();
  }
}
