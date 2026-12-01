package dev.alvo.pieria.sleep;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.api.response.RevisionResponse;
import dev.alvo.pieria.api.response.SleepResult;
import dev.alvo.pieria.config.SleepProperties;
import dev.alvo.pieria.domain.memory.IngestOrigin;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.temporal.ConflictDecision;
import dev.alvo.pieria.ingestion.IngestProgressListener;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.model.ModelUnavailableException;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ContradictionStageTests {
  private static final Instant T1 = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant T2 = Instant.parse("2026-02-01T00:00:00Z");

  /** Answers every comparison with a replacement of whichever candidate mentions Emacs. */
  private static final class JudgeGateway extends FakeModelGateway {
    final List<List<RevisionResponse>> compared = new ArrayList<>();
    RuntimeException failure;
    String failureWhenIncomingContains;
    boolean reachable = true;
    /** Behaves like the production gateway in an outage: no exception, just no conflicts. */
    boolean swallowing;
    /** Whether the provider drops while answering, rather than before. */
    boolean dropsWhileAnswering;
    /** Whether the provider, still reachable, serves the extraction model (not pulled, key rejected). */
    boolean modelServed = true;
    /** Whether the provider stops serving the model while answering, rather than before. */
    boolean losesModelWhileAnswering;

    @Override
    public boolean isModelProviderReachable() {
      return reachable;
    }

    @Override
    public boolean isExtractionModelUsable() {
      return reachable && modelServed;
    }

    @Override
    public List<ConflictDecision> classifyConflicts(String incoming, List<RevisionResponse> candidates) {
      compared.add(candidates);
      if (dropsWhileAnswering) {
        reachable = false;
      }
      if (losesModelWhileAnswering) {
        modelServed = false;
      }
      if (swallowing) {
        return List.of();
      }
      if (failure != null && (failureWhenIncomingContains == null || incoming.contains(failureWhenIncomingContains))) {
        throw failure;
      }
      return candidates.stream().filter(c -> c.content().contains("Emacs"))
        .map(c -> new ConflictDecision(c.revisionId(), "replacement", "Alice", "editor", "editor Vim",
          "editor Emacs"))
        .toList();
    }
  }

  private Path dbFile;
  private HikariDataSource dataSource;
  private SqliteMemoryStore store;
  private JudgeGateway model;
  private ContradictionStage stage;
  private String p;

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-contradiction-stage-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    store = new SqliteMemoryStore(JdbcClient.create(dataSource));
    model = new JudgeGateway();
    stage = new ContradictionStage(store, model, SleepProperties.DEFAULT);
    p = store.getOrCreateProfile("contradictions").id();
  }

  @AfterEach
  void tearDown() throws Exception {
    dataSource.close();
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-wal"));
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-shm"));
  }

  private static String stated(Instant at) {
    return "{\"stated_at\":\"" + at + "\"}";
  }

  private Memory insert(MemoryType type, String content, String topicKey, String payload, Instant createdAt) {
    return store.insertMemory(p, new Memory(null, "s", type, content, topicKey, null, false, payload, null, createdAt));
  }

  private Memory fact(String content, Instant statedAt) {
    return insert(MemoryType.FACT, content, null, stated(statedAt), statedAt);
  }

  private SleepResult.Contradictions check(Memory... chunk) {
    return stage.check(p, List.of(chunk), IngestProgressListener.noop());
  }

  private boolean visible(Memory memory) {
    return !store.selectedValidity(memory.id(), store.temporalSnapshot(null, null)).isEmpty();
  }

  @Test
  void appliesAGroundedReplacementAgainstAnOlderFact() {
    Memory emacs = fact("Alice uses editor Emacs", T1);
    Memory vim = fact("Alice uses editor Vim", T2);

    SleepResult.Contradictions result = check(vim);

    assertThat(result).isEqualTo(new SleepResult.Contradictions(1, 1, 0));
    assertThat(visible(emacs)).as("the older fact is replaced").isFalse();
    assertThat(visible(vim)).isTrue();
  }

  @Test
  void neverComparesAgainstNewerFacts() {
    Memory emacs = fact("Alice uses editor Emacs", T1);
    fact("Alice uses editor Vim", T2);

    SleepResult.Contradictions result = check(emacs);

    assertThat(result).isEqualTo(new SleepResult.Contradictions(1, 0, 0));
    assertThat(model.compared).isEmpty();
    assertThat(visible(emacs)).isTrue();
  }

  @Test
  void aFactStatedAtTheSameTimeIsNotACandidate() {
    Memory emacs = fact("Alice uses editor Emacs", T2);
    Memory vim = fact("Alice uses editor Vim", T2);

    SleepResult.Contradictions result = check(vim);

    assertThat(result).isEqualTo(new SleepResult.Contradictions(1, 0, 0));
    assertThat(model.compared).isEmpty();
    assertThat(visible(emacs)).isTrue();
  }

  @Test
  void skipsIneligibleMemories() {
    fact("Alice uses editor Emacs", T1);
    Memory event = insert(MemoryType.EVENT, "Alice uses editor Vim", null, stated(T2), T2);
    Memory code = insert(MemoryType.FACT, "Alice uses editor Vim", "code:editor", stated(T2), T2);
    Memory unresolved = insert(MemoryType.FACT, "Alice uses editor Vim",  null,
      "{\"stated_at\":\"" + T2 + "\",\"temporal_unresolved\":true}", T2);

    SleepResult.Contradictions result = check(event, code, unresolved);

    assertThat(result).isEqualTo(new SleepResult.Contradictions(0, 0, 0));
    assertThat(model.compared).isEmpty();
  }

  @Test
  void candidateWithoutStatedAtFallsBackToValidFrom() {
    Memory emacs = insert(MemoryType.FACT, "Alice uses editor Emacs", null, "{}", T1);
    Memory vim = fact("Alice uses editor Vim", T2);

    SleepResult.Contradictions result = check(vim);

    assertThat(model.compared).hasSize(1);
    RevisionResponse candidate = model.compared.getFirst().getFirst();
    assertThat(candidate.memoryId()).isEqualTo(emacs.id());
    assertThat(candidate.statedAt()).isNull();
    assertThat(candidate.validFrom()).isEqualTo(T1);
    assertThat(result.replaced()).isEqualTo(1);
  }

  @Test
  void harvestedMemoryOnlySeesItsOwnSource() {
    Memory own = fact("Alice uses editor Emacs", T1);
    // Content-addressed ids: the same words from another source would collapse into one memory.
    Memory wiki = insert(MemoryType.FACT, "Alice uses editor Emacs at work", null, harvested("wiki", T1), T1);
    Memory jira = insert(MemoryType.FACT, "Alice uses editor Emacs at home", null, harvested("jira", T1), T1);
    Memory jiraNew = insert(MemoryType.FACT, "Alice uses editor Vim", null, harvested("jira", T2), T2);

    check(jiraNew);

    assertThat(model.compared).hasSize(1);
    assertThat(model.compared.getFirst()).extracting(RevisionResponse::memoryId)
      .containsExactly(jira.id())
      .doesNotContain(own.id(), wiki.id());
  }

  @Test
  void aConversationMemoryNeverSeesHarvestedFacts() {
    Memory own = fact("Alice uses editor Emacs", T1);
    insert(MemoryType.FACT, "Alice uses editor Emacs at work", null, harvested("wiki", T1), T1);
    Memory vim = fact("Alice uses editor Vim", T2);

    check(vim);

    assertThat(model.compared.getFirst()).extracting(RevisionResponse::memoryId).containsExactly(own.id());
  }

  @Test
  void aMemoryAlreadyRelatedToTheOlderFactIsNotComparedAgain() {
    fact("Alice uses editor Emacs", T1);
    Memory vim = fact("Alice uses editor Vim", T2);
    check(vim);
    model.compared.clear();

    SleepResult.Contradictions again = check(vim);

    assertThat(again).isEqualTo(new SleepResult.Contradictions(1, 0, 0));
    assertThat(model.compared).isEmpty();
  }

  @Test
  void aModelFailureCountsAsCheckedWithNoChange() {
    Memory emacs = fact("Alice uses editor Emacs", T1);
    Memory vim = fact("Alice uses editor Vim", T2);
    model.failure = new IllegalArgumentException("malformed");

    SleepResult.Contradictions result = check(vim);

    assertThat(result).isEqualTo(new SleepResult.Contradictions(1, 0, 0));
    assertThat(visible(emacs)).isTrue();
  }

  @Test
  void providerOutageDuringClassificationPropagates() {
    Memory emacs = fact("Alice uses editor Emacs", T1);
    Memory vim = fact("Alice uses editor Vim", T2);
    model.failure = new ModelUnavailableException("provider down");

    assertThrows(ModelUnavailableException.class, () -> check(vim));

    assertThat(model.compared).hasSize(1);
    assertThat(visible(emacs)).as("nothing was applied").isTrue();
    assertThat(store.revisions(p, vim.id())).allMatch(r -> r.recordedTo() == null || r.corrects() == null);
  }

  @Test
  void anOutageForLaterMemoryDiscardsEarlierAnswersOfTheChunk() {
    Memory emacs = fact("Alice uses editor Emacs", T1);
    Memory vim = fact("Alice uses editor Vim", T2);
    Memory nano = fact("Alice uses editor Nano", T2.plusSeconds(1));
    model.failureWhenIncomingContains = "Nano";
    model.failure = new ModelUnavailableException("provider down");

    assertThrows(ModelUnavailableException.class, () -> check(vim, nano));

    assertThat(visible(emacs)).as("the chunk's earlier replacement was not applied").isTrue();
  }

  @Test
  void aSwallowedOutageBeforeTheCallsPropagatesAndAppliesNothing() {
    Memory emacs = fact("Alice uses editor Emacs", T1);
    Memory vim = fact("Alice uses editor Vim", T2);
    model.reachable = false;
    model.swallowing = true;

    assertThrows(ModelUnavailableException.class, () -> check(vim));

    assertThat(model.compared).as("no call is spent on an unreachable provider").isEmpty();
    assertThat(visible(emacs)).isTrue();
  }

  @Test
  void aSwallowedOutageDuringTheCallsPropagatesAndAppliesNothing() {
    Memory emacs = fact("Alice uses editor Emacs", T1);
    Memory vim = fact("Alice uses editor Vim", T2);
    model.swallowing = true;
    model.dropsWhileAnswering = true;

    assertThrows(ModelUnavailableException.class, () -> check(vim));

    assertThat(model.compared).hasSize(1);
    assertThat(visible(emacs)).isTrue();
  }

  @Test
  void aProviderThatDoesNotServeTheModelEndsTheStageBeforeAnyCall() {
    Memory emacs = fact("Alice uses editor Emacs", T1);
    Memory vim = fact("Alice uses editor Vim", T2);
    model.modelServed = false;
    model.swallowing = true;

    assertThrows(ModelUnavailableException.class, () -> check(vim));

    assertThat(model.compared).as("no call is spent on a model the provider does not serve").isEmpty();
    assertThat(visible(emacs)).isTrue();
  }

  @Test
  void theModelGoingAwayDuringTheCallsAppliesNothing() {
    Memory emacs = fact("Alice uses editor Emacs", T1);
    Memory vim = fact("Alice uses editor Vim", T2);
    model.swallowing = true;
    model.losesModelWhileAnswering = true;

    assertThrows(ModelUnavailableException.class, () -> check(vim));

    assertThat(model.compared).hasSize(1);
    assertThat(visible(emacs)).isTrue();
  }

  @Test
  void anUnreachableProviderIsIrrelevantWhenNoCallIsNeeded() {
    Memory emacs = fact("Alice uses editor Emacs", T1);
    fact("Alice uses editor Vim", T2);
    model.reachable = false;

    SleepResult.Contradictions result = check(emacs);

    assertThat(result).isEqualTo(new SleepResult.Contradictions(1, 0, 0));
  }

  private static String harvested(String sourceId, Instant statedAt) {
    return MemoryOrigins.withOrigin(stated(statedAt), new IngestOrigin(sourceId, "jira", "1", null));
  }
}
