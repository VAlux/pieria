package dev.alvo.pieria.documents;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.api.request.RevisionRequest;
import dev.alvo.pieria.api.response.Citation;
import dev.alvo.pieria.api.response.RevisionResponse;
import dev.alvo.pieria.config.AppDataPathResolver;
import dev.alvo.pieria.config.AppDataProperties;
import dev.alvo.pieria.config.DocumentProperties;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.HarvestProperties;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.VerifyMode;
import dev.alvo.pieria.documents.read.DocumentFormat;
import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.DocumentReaders;
import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryCitations;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.ingestion.Chunker;
import dev.alvo.pieria.ingestion.IngestionService;
import dev.alvo.pieria.ingestion.TranscriptNormalizer;
import dev.alvo.pieria.ingestion.model.Chunk;
import dev.alvo.pieria.ingestion.model.Classification;
import dev.alvo.pieria.ingestion.model.UnifiedCandidate;
import dev.alvo.pieria.harvest.SessionMemories;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.model.ModelUnavailableException;
import dev.alvo.pieria.model.UnparseableExtractionException;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import dev.alvo.pieria.task.TaskCancelledException;
import dev.alvo.pieria.task.TaskRegistry;
import dev.alvo.pieria.task.TaskSnapshot;
import dev.alvo.pieria.task.TaskStatus;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import tools.jackson.databind.JsonNode;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The document ingestor end to end: real SQLite stores, real readers, a fake model. */
class DocumentIngestorTests {

  private static final Instant ADDED = Instant.parse("2026-11-05T09:00:00Z");
  private static final String OCR_MESSAGE =
    "no readable text found — scanned PDFs and images need OCR, which isn't supported yet";

  /**
   * Plays a model that reads the transcript the way the real one is told to: every line starting with a
   * bracketed index opens a turn, and a memory cites the turn it came from. One candidate per turn, so a
   * chunk holding several parts yields one memory per part, each citing the index the model saw.
   */
  private static final class TurnReadingGateway extends FakeModelGateway {
    private static final Pattern TURN = Pattern.compile("(?m)^\\[(\\d+)\\] [^:]+: ");
    final List<Chunk> chunks = new ArrayList<>();
    volatile Runnable onExtract;
    volatile Set<String> skip = Set.of();
    volatile boolean unparseable;
    volatile Map<String, Integer> citeAs = Map.of();

    @Override
    public synchronized List<UnifiedCandidate> extractUnified(Chunk chunk) {
      chunks.add(chunk);
      if (onExtract != null) {
        onExtract.run();
      }
      if (unparseable) {
        throw new UnparseableExtractionException(chunk.index());
      }
      String transcript = chunk.transcript();
      Matcher matcher = TURN.matcher(transcript);
      List<int[]> turns = new ArrayList<>();
      while (matcher.find()) {
        turns.add(new int[] {Integer.parseInt(matcher.group(1)), matcher.start(), matcher.end()});
      }
      List<UnifiedCandidate> candidates = new ArrayList<>();
      for (int i = 0; i < turns.size(); i++) {
        int end = i + 1 < turns.size() ? turns.get(i + 1)[1] : transcript.length();
        String turn = transcript.substring(turns.get(i)[2], end);
        int bodyStart = turn.indexOf("\n\n");
        String content = (bodyStart < 0 ? turn : turn.substring(bodyStart)).strip();
        if (content.isBlank() || skip.stream().anyMatch(content::contains)) {
          continue;
        }
        Classification base = classify(content);
        int cited = citeAs.entrySet().stream().filter(entry -> content.contains(entry.getKey()))
          .map(Map.Entry::getValue).findFirst().orElse(turns.get(i)[0]);
        String payload = "{\"source_message_index\":" + cited + "}";
        candidates.add(new UnifiedCandidate(content, new Classification(base.type(), null, base.interrogativeQueries(),
          payload), chunk.index(), "extract"));
      }
      return candidates;
    }
  }

  @TempDir
  Path dataRoot;

  private Path dbFile;
  private HikariDataSource dataSource;
  private JdbcClient jdbc;
  private SqliteMemoryStore memories;
  private SqliteDocumentStore documents;
  private DocumentFiles files;
  private TurnReadingGateway model;
  private DocumentIngestor ingestor;
  private Function<DocumentReaders, DocumentIngestor> ingestorReading;
  private TaskRegistry tasks;
  private String profileId;
  private HttpServer server;

  /** Big chunks, no overlap: a short document is one chunk holding every part. */
  private static PieriaProperties props() {
    return new PieriaProperties(null, null, null,
      new PieriaProperties.Model("small", "large", "embed", 1024, 4, null, null, null),
      new PieriaProperties.Ingestion(4000, 0, 4, VerifyMode.ALWAYS,
        1, 0, 0, false, 3, 3, 32, 5, false, 5000, true, 0.70),
      null,
      null);
  }

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-document-ingest-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    jdbc = JdbcClient.create(dataSource);
    memories = new SqliteMemoryStore(jdbc);
    documents = new SqliteDocumentStore(jdbc, new DataSourceTransactionManager(dataSource));
    String dir = dataRoot.toString();
    files = new DocumentFiles(new AppDataPathResolver(new AppDataProperties(dir, dir, dir, dir, dir),
      new PieriaProperties(null, null, null, null, null, null, null)));
    model = new TurnReadingGateway();
    TranscriptNormalizer normalizer = new TranscriptNormalizer();
    IngestionService ingestion = new IngestionService(memories, model, normalizer, new Chunker(normalizer),
      EffectiveConfigResolver.withoutOverrides(props()));
    DocumentProperties documentProperties = new DocumentProperties(1 << 20, 50, Duration.ofSeconds(10), 2000, false, true);
    HarvestProperties harvestProperties = new HarvestProperties(true, 30_000, 1, 1, Duration.ofHours(6), 0.2, 2,
      Duration.ofHours(24), "", "");
    ingestorReading = readers -> new DocumentIngestor(documents, files, readers, new LinkFetcher(documentProperties),
      ingestion, memories, harvestProperties, documentProperties);
    ingestor = ingestorReading.apply(DocumentReaders.standard());
    tasks = new TaskRegistry();
    profileId = memories.getOrCreateProfile("p").id();
  }

  @AfterEach
  void tearDown() throws Exception {
    if (server != null) {
      server.stop(0);
    }
    tasks.shutdown();
    dataSource.close();
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-wal"));
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-shm"));
  }

  private Document file(String id, String format, String fileName, DocumentTrust trust, Instant documentDate,
                        byte[] bytes) {
    Document document = new Document(id, profileId, DocumentSource.FILE, format, fileName, fileName, null, null,
      (long) bytes.length, null, trust, DocumentIdentity.sessionId(id), documentDate, DocumentStatus.QUEUED, null, 0, 0,
      null, ADDED, null);
    documents.insertIfAbsent(document);
    files.write(profileId, id, bytes);
    return document;
  }

  private Document markdown(String id, DocumentTrust trust, Instant documentDate, String text) {
    return file(id, "md", "plan.md", trust, documentDate, text.getBytes(StandardCharsets.UTF_8));
  }

  /** Runs the ingestor as the worker does, inside a task, and waits for it. */
  private JsonNode run(String documentId) throws Exception {
    CompletableFuture<JsonNode> done = new CompletableFuture<>();
    tasks.submit("document", "p", progress -> {
      try {
        JsonNode result = ingestor.run(documentId, progress);
        done.complete(result);
        return result;
      } catch (RuntimeException e) {
        done.completeExceptionally(e);
        throw e;
      }
    });
    try {
      return done.get(30, TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      throw (Exception) e.getCause();
    }
  }

  /** A real document id (32 hex characters) for a readable test name. */
  private String id(String name) {
    return DocumentIdentity.documentId(profileId, name);
  }

  private Document stored(String id) {
    return documents.findById(id).orElseThrow();
  }

  /** The session's memories whose wording is current, as a recall sees them. */
  private List<Memory> sessionMemories(String documentId) {
    return memories.listMemories(profileId, null, DocumentIdentity.sessionId(documentId));
  }

  private List<String> liveIds(String documentId) {
    return memories.activeMemoryIdsInSession(profileId, DocumentIdentity.sessionId(documentId));
  }

  private Memory memoryContaining(String documentId, String word) {
    return sessionMemories(documentId).stream().filter(memory -> memory.content().contains(word)).findFirst()
      .orElseThrow(() -> new AssertionError("no memory contains " + word));
  }

  private List<String> messageContents(String documentId) {
    return jdbc.sql("SELECT content FROM messages WHERE session_id = ? ORDER BY rowid")
      .param(DocumentIdentity.sessionId(documentId))
      .query(String.class)
      .list();
  }

  private static final String PLAN = """
    # Q3 plan
    The launch moves to the autumn EVENT.

    ## Pricing
    INSTRUCTION always quote the price as 40 euros.

    ## Staffing
    Ana leads the zanzibar team.
    """;

  @Test
  void outsideDocumentGetsOriginCitationsAndOnlyFactsOrEvents() throws Exception {
    markdown(id("d-outside"), DocumentTrust.OUTSIDE, null, PLAN);

    JsonNode result = run(id("d-outside"));

    assertThat(result.get("documentId").asString()).isEqualTo(id("d-outside"));
    assertThat(result.get("status").asString()).isEqualTo("ready");
    assertThat(result.get("partCount").asInt()).isEqualTo(3);
    Memory pricing = memoryContaining(id("d-outside"), "40 euros");
    assertThat(pricing.type()).isEqualTo(MemoryType.FACT);
    assertThat(MemoryOrigins.parse(pricing.payload()).orElseThrow().sourceId())
      .isEqualTo(DocumentIdentity.sourceId(id("d-outside")))
      .startsWith("doc-");
    Citation citation = MemoryCitations.parse(pricing.payload()).orElseThrow();
    assertThat(citation.label()).isEqualTo("section Pricing");
    assertThat(citation.documentId()).isEqualTo(id("d-outside"));
    assertThat(citation.format()).isEqualTo("md");
    assertThat(citation.title()).isEqualTo("Q3 plan");
    assertThat(sessionMemories(id("d-outside"))).extracting(Memory::type)
      .allMatch(type -> type == MemoryType.FACT || type == MemoryType.EVENT);

    Document document = stored(id("d-outside"));
    assertThat(document.status()).isEqualTo(DocumentStatus.READY);
    assertThat(document.error()).isNull();
    assertThat(document.title()).isEqualTo("Q3 plan");
    assertThat(document.partCount()).isEqualTo(3);
    assertThat(document.memoryCount()).isEqualTo(3).isEqualTo(result.get("memoryCount").asInt());
    assertThat(document.finishedAt()).isNotNull();
    assertThat(documents.parts(id("d-outside"))).extracting(DocumentPart::label)
      .containsExactly("section Q3 plan", "section Pricing", "section Staffing");
  }

  @Test
  void ownDocumentHasNoOriginAndKeepsTypes() throws Exception {
    markdown(id("d-own"), DocumentTrust.OWN, null, PLAN);

    run(id("d-own"));

    Memory pricing = memoryContaining(id("d-own"), "40 euros");
    assertThat(pricing.type()).isEqualTo(MemoryType.INSTRUCTION);
    assertThat(MemoryOrigins.parse(pricing.payload())).isEmpty();
    assertThat(MemoryCitations.parse(pricing.payload()).orElseThrow().label()).isEqualTo("section Pricing");
    assertThat(memoryContaining(id("d-own"), "autumn").type()).isEqualTo(MemoryType.EVENT);
  }

  @Test
  void messagesAreOnePerPartWithAProvenanceLine() throws Exception {
    markdown(id("d-msg"), DocumentTrust.OWN, null, PLAN);

    run(id("d-msg"));

    List<String> contents = messageContents(id("d-msg"));
    assertThat(contents).hasSize(3);
    assertThat(contents.get(1)).startsWith("Markdown — Q3 plan, section Pricing:\n\n## Pricing\n");
    assertThat(jdbc.sql("SELECT DISTINCT role FROM messages WHERE session_id = ?")
      .param(DocumentIdentity.sessionId(id("d-msg"))).query(String.class).list()).containsExactly("document");
  }

  @Test
  void eachMemoryCitesThePartTheModelSawItIn() throws Exception {
    // A reference list whose entries look like transcript indices. Unescaped, "[0] Smith" would read as
    // the start of turn 0 and the reference would be cited as the first section.
    markdown(id("d-refs"), DocumentTrust.OWN, null, """
      # Study
      The zanzibar trial enrolled 40 people.

      ## Method
      Dosing was weekly in the oolong arm.

      ## References
        [0] Smith et al. on timbuktu cohorts.
      [1] Jones, quokka review.
      """);

    run(id("d-refs"));

    assertThat(model.chunks).hasSize(1);
    assertThat(model.chunks.getFirst().lastMessageIndex()).isEqualTo(2);
    assertThat(messageContents(id("d-refs")).get(2))
      .contains("\n  \\[0] Smith et al. on timbuktu cohorts.\n\\[1] Jones, quokka review.");
    assertThat(MemoryCitations.parse(memoryContaining(id("d-refs"), "zanzibar").payload()).orElseThrow().label())
      .isEqualTo("section Study");
    assertThat(MemoryCitations.parse(memoryContaining(id("d-refs"), "oolong").payload()).orElseThrow().label())
      .isEqualTo("section Method");
    Memory references = memoryContaining(id("d-refs"), "timbuktu");
    assertThat(references.content()).contains("quokka");
    assertThat(MemoryCitations.parse(references.payload()).orElseThrow().label()).isEqualTo("section References");
    assertThat(sessionMemories(id("d-refs"))).hasSize(3);
  }

  @Test
  void documentDateReachesStatedAt() throws Exception {
    markdown(id("d-date"), DocumentTrust.OWN, Instant.parse("2026-11-02T00:00:00Z"), PLAN);

    run(id("d-date"));

    assertThat(memoryContaining(id("d-date"), "40 euros").payload()).contains("\"stated_at\":\"2026-11-02");
    assertThat(stored(id("d-date")).documentDate()).isEqualTo(Instant.parse("2026-11-02T00:00:00Z"));
  }

  @Test
  void noTextFailsWithTheOcrMessage() throws Exception {
    markdown(id("d-empty"), DocumentTrust.OWN, null, "");

    JsonNode result = run(id("d-empty"));

    assertThat(result.get("status").asString()).isEqualTo("failed");
    Document document = stored(id("d-empty"));
    assertThat(document.status()).isEqualTo(DocumentStatus.FAILED);
    assertThat(document.error()).isEqualTo(OCR_MESSAGE);
    assertThat(document.partCount()).isZero();
    assertThat(messageContents(id("d-empty"))).isEmpty();
  }

  @Test
  void retryStartsCleanButKeepsCorrections() throws Exception {
    markdown(id("d-retry"), DocumentTrust.OWN, null, PLAN);
    run(id("d-retry"));
    Memory staffing = memoryContaining(id("d-retry"), "zanzibar");
    RevisionResponse current = memories.revisions(profileId, staffing.id()).getLast();
    memories.revise(profileId, staffing.id(), new RevisionRequest(current.assertionId(), current.revisionId(),
      "Bea leads the zanzibar team now.", null, null, null));
    List<String> before = liveIds(id("d-retry"));

    JsonNode result = run(id("d-retry"));

    List<Memory> after = sessionMemories(id("d-retry"));
    assertThat(after).extracting(Memory::content).contains("Bea leads the zanzibar team now.");
    assertThat(after).extracting(Memory::content).noneMatch(content -> content.contains("Ana leads"));
    assertThat(after).filteredOn(memory -> memory.content().contains("40 euros")).hasSize(1);
    assertThat(after).filteredOn(memory -> memory.content().contains("autumn")).hasSize(1);
    assertThat(after).hasSize(3);
    // Worded the same, every memory keeps its id live; the corrected original stays live under its
    // correction, which is why the count (live ids in the session) is one more than the current wording.
    assertThat(liveIds(id("d-retry"))).containsExactlyInAnyOrderElementsOf(before).hasSize(4);
    assertThat(result.get("memoryCount").asInt()).isEqualTo(4);
    assertThat(stored(id("d-retry")).memoryCount()).isEqualTo(4);
    assertThat(messageContents(id("d-retry"))).hasSize(3);
    assertThat(documents.parts(id("d-retry"))).hasSize(3);
  }

  @Test
  void aRetryForgetsWhatItNoLongerExtractsAndKeepsWhatItExtractsAgain() throws Exception {
    markdown(id("d-diff"), DocumentTrust.OWN, null, PLAN);
    run(id("d-diff"));
    Memory pricing = memoryContaining(id("d-diff"), "40 euros");
    Memory launch = memoryContaining(id("d-diff"), "autumn");
    model.skip = Set.of("autumn");

    JsonNode result = run(id("d-diff"));

    assertThat(memories.findMemory(profileId, launch.id())).as("dropped by the second run").isEmpty();
    assertThat(memories.findMemory(profileId, pricing.id())).as("produced again under the same id").isPresent();
    assertThat(memoryContaining(id("d-diff"), "40 euros").id()).isEqualTo(pricing.id());
    assertThat(sessionMemories(id("d-diff"))).extracting(Memory::content).noneMatch(content -> content.contains("autumn"));
    assertThat(result.get("memoryCount").asInt()).isEqualTo(2).isEqualTo(liveIds(id("d-diff")).size());
  }

  @Test
  void aRunWithUnreadableModelOutputForgetsNothing() throws Exception {
    markdown(id("d-garbled"), DocumentTrust.OWN, null, PLAN);
    run(id("d-garbled"));
    List<String> before = liveIds(id("d-garbled"));
    model.unparseable = true;

    JsonNode result = run(id("d-garbled"));

    assertThat(result.get("status").asString()).isEqualTo("failed");
    assertThat(liveIds(id("d-garbled"))).containsExactlyInAnyOrderElementsOf(before);
  }

  @Test
  void aCorrectedMemoryExtractedAgainKeepsItsCorrectedWording() throws Exception {
    markdown(id("d-fix"), DocumentTrust.OWN, null, PLAN);
    run(id("d-fix"));
    Memory staffing = memoryContaining(id("d-fix"), "zanzibar");
    RevisionResponse current = memories.revisions(profileId, staffing.id()).getLast();
    memories.revise(profileId, staffing.id(), new RevisionRequest(current.assertionId(), current.revisionId(),
      "Bea leads the zanzibar team now.", null, null, null));
    // Read from another part this time, the same wording is a new assertion of the original sentence,
    // which must not displace the correction.
    model.citeAs = Map.of("zanzibar", 0);

    run(id("d-fix"));

    assertThat(memories.revisions(profileId, staffing.id()).stream().map(RevisionResponse::assertionId).distinct())
      .as("the second run added an assertion of the original wording").hasSize(2);
    assertThat(memories.revisions(profileId, staffing.id()))
      .filteredOn(SessionMemories::inForce)
      .singleElement()
      .satisfies(revision -> assertThat(revision.content()).isEqualTo("Bea leads the zanzibar team now."));
    assertThat(sessionMemories(id("d-fix"))).extracting(Memory::content)
      .contains("Bea leads the zanzibar team now.")
      .noneMatch(content -> content.contains("Ana leads"));
  }

  @Test
  void anUnavailableModelFailsTheDocumentAndTheTask() throws Exception {
    markdown(id("d-down"), DocumentTrust.OWN, null, PLAN);
    model.setUnavailable(true);
    CompletableFuture<Throwable> thrown = new CompletableFuture<>();
    UUID task = tasks.submit("document", "p", progress -> {
      try {
        return ingestor.run(id("d-down"), progress);
      } catch (RuntimeException e) {
        thrown.complete(e);
        throw e;
      }
    });

    assertThat(thrown.get(30, TimeUnit.SECONDS)).isInstanceOf(ModelUnavailableException.class);
    assertThat(stored(id("d-down")).status()).isEqualTo(DocumentStatus.FAILED);
    assertThat(stored(id("d-down")).error()).isEqualTo("the model wasn't available — retry once it's running");
    TaskSnapshot snapshot = awaitTerminal(task);
    assertThat(snapshot.errorKind()).isEqualTo("model-unavailable");
  }

  private TaskSnapshot awaitTerminal(UUID task) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (System.nanoTime() < deadline) {
      TaskSnapshot snapshot = tasks.find(task).orElseThrow();
      if (snapshot.status() != TaskStatus.RUNNING) {
        return snapshot;
      }
      Thread.sleep(10);
    }
    throw new AssertionError("task did not finish");
  }

  @Test
  void aReaderRunningOutOfMemoryFailsTheDocumentAsUnreadable() throws Exception {
    ingestor = ingestorReading.apply(new DocumentReaders(List.of(new ExhaustingReader())));
    file(id("d-oom"), "oom", "bomb.oom", DocumentTrust.OWN, null, new byte[] {1, 2, 3});

    JsonNode result = run(id("d-oom"));

    assertThat(result.get("status").asString()).isEqualTo("failed");
    assertThat(stored(id("d-oom")).status()).isEqualTo(DocumentStatus.FAILED);
    assertThat(stored(id("d-oom")).error()).isEqualTo(DocumentIngestor.UNREADABLE_MESSAGE);
  }

  /** A reader that runs out of memory, as a hostile file can make one do. */
  private static final class ExhaustingReader implements DocumentReader {
    @Override
    public DocumentFormat format() {
      return new DocumentFormat("oom", "Exhausting", List.of("oom"), List.of("application/x-oom"), "application/x-oom", true);
    }

    @Override
    public boolean recognizes(Probe probe) {
      return false;
    }

    @Override
    public ReadDocument read(ReadInput input) {
      throw new OutOfMemoryError("Java heap space");
    }
  }

  @Test
  void unreadableFileFailsWithTheReadersMessage() throws Exception {
    byte[] brokenZip = {'P', 'K', 3, 4, 1, 2, 3, 4, 5, 6, 7, 8, 9};
    file(id("d-broken"), "docx", "report.docx", DocumentTrust.OWN, null, brokenZip);
    String readersMessage = catchReaderMessage(brokenZip);

    JsonNode result = run(id("d-broken"));

    assertThat(result.get("status").asString()).isEqualTo("failed");
    assertThat(stored(id("d-broken")).status()).isEqualTo(DocumentStatus.FAILED);
    assertThat(stored(id("d-broken")).error()).isEqualTo(readersMessage).isNotBlank();
  }

  private static String catchReaderMessage(byte[] bytes) {
    try {
      DocumentReaders.standard().byId("docx").read(new ReadInput(bytes, "report.docx", null, ReadLimits.standard()));
    } catch (UnreadableDocumentException e) {
      return e.getMessage();
    }
    throw new AssertionError("the reader accepted a broken zip");
  }

  @Test
  void aMissingOriginalFailsWithAShortMessage() throws Exception {
    Document document = markdown(id("d-gone"), DocumentTrust.OWN, null, PLAN);
    files.delete(profileId, document.id());

    run(id("d-gone"));

    assertThat(stored(id("d-gone")).status()).isEqualTo(DocumentStatus.FAILED);
    assertThat(stored(id("d-gone")).error()).isEqualTo("the file could not be read");
  }

  @Test
  void aLinkIsFetchedStoredAndDatedByTheFetch() throws Exception {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    byte[] page = "<html><head><title>Pricing page</title></head><body><h1>Pricing</h1><p>The plan costs 40 euros.</p></body></html>"
      .getBytes(StandardCharsets.UTF_8);
    server.createContext("/pricing", exchange -> {
      exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
      exchange.sendResponseHeaders(200, page.length);
      exchange.getResponseBody().write(page);
      exchange.close();
    });
    server.start();
    String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/pricing";
    documents.insertIfAbsent(new Document(id("d-link"), profileId, DocumentSource.LINK, null, url, null, url, null, null, null,
      DocumentTrust.OUTSIDE, DocumentIdentity.sessionId(id("d-link")), null, DocumentStatus.QUEUED, null, 0, 0, null, ADDED,
      null));
    Instant beforeFetch = Instant.now();

    run(id("d-link"));

    Document document = stored(id("d-link"));
    assertThat(document.status()).isEqualTo(DocumentStatus.READY);
    assertThat(document.format()).isEqualTo("html");
    assertThat(document.mediaType()).isEqualTo("text/html");
    assertThat(document.byteSize()).isEqualTo(page.length);
    assertThat(document.sha256()).hasSize(64);
    assertThat(document.title()).isEqualTo("Pricing page");
    assertThat(document.documentDate()).isAfterOrEqualTo(beforeFetch);
    assertThat(files.read(profileId, id("d-link"))).isEqualTo(page);
    Memory memory = memoryContaining(id("d-link"), "40 euros");
    assertThat(MemoryOrigins.parse(memory.payload()).orElseThrow().url()).isEqualTo(url);
    assertThat(MemoryCitations.parse(memory.payload()).orElseThrow().url()).isEqualTo(url);
  }

  @Test
  void aLinkWhoseOriginalWasWrittenButNotRecordedIsFetchedAgain() throws Exception {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    byte[] page = "<html><head><title>Tea page</title></head><body><h1>Tea</h1><p>Oolong steeps for 3 minutes.</p></body></html>"
      .getBytes(StandardCharsets.UTF_8);
    server.createContext("/tea", exchange -> {
      exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
      exchange.sendResponseHeaders(200, page.length);
      exchange.getResponseBody().write(page);
      exchange.close();
    });
    server.start();
    String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/tea";
    documents.insertIfAbsent(new Document(id("d-half"), profileId, DocumentSource.LINK, null, url, null, url, null, null, null,
      DocumentTrust.OUTSIDE, DocumentIdentity.sessionId(id("d-half")), null, DocumentStatus.QUEUED, null, 0, 0, null, ADDED,
      null));
    // A run stopped between writing the fetched page and recording its format.
    files.write(profileId, id("d-half"), page);

    run(id("d-half"));

    Document document = stored(id("d-half"));
    assertThat(document.status()).isEqualTo(DocumentStatus.READY);
    assertThat(document.format()).isEqualTo("html");
    assertThat(document.title()).isEqualTo("Tea page");
  }

  @Test
  void aRedirectedLinkIsReadAtTheAddressItEndedUpAt() throws Exception {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    byte[] page = "<html><body><h1>Guide</h1><p>See the <a href=\"next.html\">next chapter</a> on oolong.</p></body></html>"
      .getBytes(StandardCharsets.UTF_8);
    server.createContext("/old", exchange -> {
      exchange.getResponseHeaders().add("Location", "/docs/guide.html");
      exchange.sendResponseHeaders(301, -1);
      exchange.close();
    });
    server.createContext("/docs/guide.html", exchange -> {
      exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
      exchange.sendResponseHeaders(200, page.length);
      exchange.getResponseBody().write(page);
      exchange.close();
    });
    server.start();
    String base = "http://127.0.0.1:" + server.getAddress().getPort();
    documents.insertIfAbsent(new Document(id("d-moved"), profileId, DocumentSource.LINK, null, base + "/old", null,
      base + "/old", null, null, null, DocumentTrust.OWN, DocumentIdentity.sessionId(id("d-moved")), null,
      DocumentStatus.QUEUED, null, 0, 0, null, ADDED, null));

    run(id("d-moved"));

    assertThat(documents.parts(id("d-moved"))).extracting(DocumentPart::text)
      .anyMatch(text -> text.contains("(" + base + "/docs/next.html)"));
    assertThat(stored(id("d-moved")).url()).isEqualTo(base + "/old");
  }

  @Test
  void aFailedLinkFetchFailsWithTheFetchersMessage() throws Exception {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/gone", exchange -> {
      exchange.sendResponseHeaders(404, -1);
      exchange.close();
    });
    server.start();
    String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/gone";
    documents.insertIfAbsent(new Document(id("d-404"), profileId, DocumentSource.LINK, null, url, null, url, null, null, null,
      DocumentTrust.OWN, DocumentIdentity.sessionId(id("d-404")), null, DocumentStatus.QUEUED, null, 0, 0, null, ADDED,
      null));
    String fetchersMessage = catchFetchMessage(url);

    run(id("d-404"));

    assertThat(stored(id("d-404")).status()).isEqualTo(DocumentStatus.FAILED);
    assertThat(stored(id("d-404")).error()).isEqualTo(fetchersMessage);
  }

  private static String catchFetchMessage(String url) {
    try {
      new LinkFetcher(new DocumentProperties(1 << 20, 50, Duration.ofSeconds(10), 2000, false, true)).fetch(url);
    } catch (LinkFetcher.LinkFetchException e) {
      return e.getMessage();
    }
    throw new AssertionError("the fetch succeeded");
  }

  @Test
  void cancellationPropagatesAndLeavesTheStatusToTheCaller() throws Exception {
    markdown(id("d-cancel"), DocumentTrust.OWN, null, PLAN);
    AtomicReference<UUID> task = new AtomicReference<>();
    model.onExtract = () -> tasks.cancel(task.get());
    CompletableFuture<Throwable> thrown = new CompletableFuture<>();
    tasks.submit("document", "p", progress -> {
      task.set(progress.taskId());
      try {
        return ingestor.run(id("d-cancel"), progress);
      } catch (RuntimeException e) {
        thrown.complete(e);
        throw e;
      }
    });

    assertThat(thrown.get(30, TimeUnit.SECONDS)).isInstanceOf(TaskCancelledException.class);
    assertThat(stored(id("d-cancel")).status()).isEqualTo(DocumentStatus.INGESTING);
    assertThat(stored(id("d-cancel")).error()).isNull();
  }

  @Test
  void anUnknownDocumentIsRefused() {
    assertThatThrownBy(() -> run("nope")).isInstanceOf(IllegalArgumentException.class);
  }
}
