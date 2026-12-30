package dev.alvo.pieria.harvest;

import dev.alvo.pieria.api.controller.SourceChangeController;
import dev.alvo.pieria.api.error.GlobalExceptionHandler;
import dev.alvo.pieria.api.request.RevisionRequest;
import dev.alvo.pieria.api.request.SourceChangeRequest;
import dev.alvo.pieria.api.response.RevisionResponse;
import dev.alvo.pieria.api.response.SourceChangeResponse;
import dev.alvo.pieria.api.response.SourceChangeResponse.Applied;
import dev.alvo.pieria.api.response.SourceChangeResponse.Comparison;
import dev.alvo.pieria.api.response.SourceChangeResponse.Statement;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.HarvestProperties;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.VerifyMode;
import dev.alvo.pieria.domain.error.ConflictException;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.source.SourceObservation;
import dev.alvo.pieria.domain.temporal.ConflictDecision;
import dev.alvo.pieria.domain.graph.GraphFragment;
import dev.alvo.pieria.harvester.protocol.DocumentFormat;
import dev.alvo.pieria.harvester.protocol.HarvestRecord;
import dev.alvo.pieria.ingestion.Chunker;
import dev.alvo.pieria.ingestion.IngestProgressListener;
import dev.alvo.pieria.ingestion.IngestionService;
import dev.alvo.pieria.ingestion.TranscriptNormalizer;
import dev.alvo.pieria.ingestion.model.Chunk;
import dev.alvo.pieria.ingestion.model.Classification;
import dev.alvo.pieria.ingestion.model.UnifiedCandidate;
import dev.alvo.pieria.ingestion.model.VerificationResult;
import dev.alvo.pieria.ingestion.model.VerificationVerdict;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.model.UnparseableExtractionException;
import dev.alvo.pieria.source.SourceChangeService;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Source changes from the harvested item to the person's decision, over real storage. */
class SourceChangeTests {

  private static final Instant T = Instant.parse("2026-06-01T00:00:00Z");
  private static final String MAY = "- renewal | The contract renews on May 31";
  private static final String JULY = "- renewal | The contract renews on July 31";
  private static final String AUGUST = "- renewal | The contract renews on August 31";
  private static final String MINE = "The contract renews on June 30";

  /** Every line "- key | statement" or "- statement" is one memory of the turn it stands in. */
  private static final class LineGateway extends FakeModelGateway {
    volatile boolean unparseable;

    @Override public List<UnifiedCandidate> extractUnified(Chunk chunk) {
      if (unparseable) throw new UnparseableExtractionException(chunk.index());
      List<UnifiedCandidate> found = new ArrayList<>();
      for (int i = 0; i < chunk.messages().size(); i++) {
        for (String line : chunk.messages().get(i).content().lines().filter(l -> l.startsWith("- ")).toList()) {
          String[] parts = line.substring(2).split(" \\| ");
          found.add(new UnifiedCandidate(parts[parts.length - 1], new Classification(MemoryType.FACT, parts.length > 1 ? parts[0] : null,
            List.of(), "{\"source_message_index\":" + (chunk.firstMessageIndex() + i) + "}"), chunk.index(), "extract"));
        }
      }
      return found;
    }

    @Override public VerificationResult verify(String content, String transcript) {
      return new VerificationResult(VerificationVerdict.PASS, content, "stub");
    }
  }

  private final LineGateway model = new LineGateway();
  private JdbcClient jdbc;
  private TransactionTemplate tx;
  private SqliteMemoryStore memories;
  private SqliteHarvestStore store;
  private HarvestItemIngestor ingestor;
  private SourceChangeService service;
  private MockMvc mvc;
  private String profile;
  private HarvestSource source;

  @BeforeEach
  void setUp(@TempDir Path temp) {
    var ds = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("sources.db") + "?foreign_keys=on");
    Flyway.configure().dataSource(ds).load().migrate();
    jdbc = JdbcClient.create(ds);
    tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    memories = new SqliteMemoryStore(jdbc);
    store = new SqliteHarvestStore(jdbc);
    var normalizer = new TranscriptNormalizer();
    var props = new PieriaProperties(null, null, new PieriaProperties.Model(null, null, null),
      new PieriaProperties.Ingestion(4000, 0, 4, VerifyMode.ALWAYS, 1, 0, 0, false, 3, 3, 32, 5, false, 5000, true, 0.70), null, null);
    var ingestion = new IngestionService(memories, model, normalizer, new Chunker(normalizer), EffectiveConfigResolver.withoutOverrides(props));
    ingestor = new HarvestItemIngestor(store, memories, ingestion,
      new HarvestProperties(true, 30_000, 1, 1, Duration.ofHours(6), 0.2, 2, Duration.ofHours(24), "", ""));
    service = new SourceChangeService(memories);
    mvc = MockMvcBuilders.standaloneSetup(new SourceChangeController(service)).setControllerAdvice(new GlobalExceptionHandler()).build();
    profile = memories.getOrCreateProfile("p").id();
    source = source(SourceMode.FULL);
    store.createSource(source);
  }

  private HarvestSource source(SourceMode mode) {
    return new HarvestSource("supplier", profile, "jira", "{}", mode, 3600, null, null, SourceStatus.ACTIVE, null, T, 0, null, T, false);
  }

  private static HarvestRecord.Turn turn(String id, int day, String text) {
    return new HarvestRecord.Turn(id, "Ann", T.plus(Duration.ofDays(day)), text);
  }

  private ItemOutcome thread(HarvestRecord.Turn... turns) {
    return ingest(source, new HarvestRecord.ConversationThread("t-1", "Contract", "https://x/t", List.of(turns), null));
  }

  private ItemOutcome page(String id, int day, String text) {
    return ingest(source, new HarvestRecord.Document(id, null, "Page", "https://x/" + id, null, T.plus(Duration.ofDays(day)),
      DocumentFormat.TEXT, text, null));
  }

  private ItemOutcome ingest(HarvestSource into, HarvestRecord.Item item) {
    // As in production, where Spring wraps each store call: here one transaction is enough.
    return ingestor.ingest(into, "p", item, "run", IngestProgressListener.noop());
  }

  private List<String> active() {
    return memories.listMemories(profile, null, null).stream().map(Memory::content).toList();
  }

  private RevisionResponse inForce(String content) {
    Memory memory = memories.listMemories(profile, null, null).stream().filter(m -> m.content().equals(content)).findFirst().orElseThrow();
    return memories.revisions(profile, memory.id()).stream().filter(r -> r.recordedTo() == null && r.memoryId().equals(memory.id()))
      .findFirst().orElseThrow();
  }

  private void correct(String from, String to) {
    RevisionResponse now = inForce(from);
    memories.revise(profile, now.memoryId(), new RevisionRequest(now.assertionId(), now.revisionId(), to, null, null, null));
  }

  private List<SourceChangeResponse> changes(Boolean pending, String... states) {
    return service.list("p", null, List.of(states), pending, null, null, null, 100).changes();
  }

  private Comparison pending() {
    var open = changes(true);
    assertThat(open).hasSize(1);
    return service.compare("p", open.getFirst().id());
  }

  private static SourceChangeRequest request(Comparison c, String action, String text) {
    return new SourceChangeRequest(action, text, null, c.version(), null);
  }

  private Applied decide(Comparison c, String action, String text) {
    return service.apply("p", c.change().id(), previewed(c, action, text));
  }

  private SourceChangeRequest previewed(Comparison c, String action, String text) {
    var preview = service.preview("p", c.change().id(), request(c, action, text));
    return new SourceChangeRequest(action, text, null, c.version(), preview.previewToken());
  }

  @Test
  void anAppendedTurnIsActivityAndAsksNothing() {
    thread(turn("1", 0, MAY));
    thread(turn("1", 0, MAY), turn("2", 1, "- The invoice was paid"));

    assertThat(changes(null)).extracting(SourceChangeResponse::state, SourceChangeResponse::part)
      .containsExactly(tuple("new", "2"), tuple("new", ""));
    assertThat(changes(true)).isEmpty();
  }

  @Test
  void anUncorrectedEditShowsBothTextsAndAsksNothing() {
    thread(turn("1", 0, MAY), turn("2", 0, "- The invoice was paid"));
    thread(turn("1", 1, JULY), turn("2", 0, "- The invoice was paid"));

    var changed = changes(null, "changed");
    assertThat(changed).singleElement().satisfies(c -> assertThat(c.part()).isEqualTo("1"));
    var shown = service.compare("p", changed.getFirst().id());
    assertThat(shown.previous()).extracting(Statement::content).containsExactly("The contract renews on May 31");
    assertThat(shown.latest()).extracting(Statement::content).containsExactly("The contract renews on July 31");
    assertThat(shown.version()).isNull();
    assertThat(shown.url()).isEqualTo("https://x/t");
  }

  @Test
  void reorderedTurnsAreNoSourceChange() {
    thread(turn("1", 0, MAY), turn("2", 0, "- The invoice was paid"));
    correct("The contract renews on May 31", MINE);
    thread(turn("2", 0, "- The invoice was paid"), turn("1", 0, MAY));

    assertThat(changes(null)).extracting(SourceChangeResponse::state).containsExactly("reprocessed", "new");
    assertThat(active()).contains(MINE).doesNotContain("The contract renews on May 31");
  }

  @Test
  void anEditOfTheCorrectedTurnWaitsForThePersonAndBothHold() {
    thread(turn("1", 0, MAY), turn("2", 0, "- The invoice was paid"));
    correct("The contract renews on May 31", MINE);
    thread(turn("1", 5, JULY), turn("2", 0, "- The invoice was paid"));

    assertThat(active()).contains(MINE, "The contract renews on July 31");
    var c = pending();
    assertThat(c.change().state()).isEqualTo("disputed");
    assertThat(c.previous()).extracting(Statement::content).containsExactly("The contract renews on May 31");
    assertThat(c.latest()).extracting(Statement::content).containsExactly("The contract renews on July 31");
    assertThat(c.current().content()).isEqualTo(MINE);
    assertThat(changes(null, "changed")).isEmpty();
  }

  @Test
  void aLaterTurnAboutTheSameSubjectDoesNotReplaceTheCorrection() {
    thread(turn("1", 0, MAY));
    correct("The contract renews on May 31", MINE);
    thread(turn("1", 0, MAY), turn("2", 5, JULY));

    assertThat(active()).contains(MINE, "The contract renews on July 31");
    assertThat(pending().latest()).extracting(Statement::content).containsExactly("The contract renews on July 31");
  }

  @Test
  void anotherItemOfTheSourceDoesNotReplaceTheCorrectionEither() {
    page("a", 0, MAY);
    correct("The contract renews on May 31", MINE);
    page("b", 5, JULY);

    assertThat(active()).contains(MINE, "The contract renews on July 31");
    assertThat(pending().change().item()).isEqualTo("b");
    ingestor.delete(source, "b");
    assertThat(changes(null)).extracting(SourceChangeResponse::item).containsOnly("a");
    assertThat(active()).containsExactly(MINE);
  }

  @Test
  void keepingEndsTheSourcesVersionAndDoesNotAskAgainAboutIt() {
    page("a", 0, MAY + "\n- The office is in Bern");
    correct("The contract renews on May 31", MINE);
    page("a", 1, JULY + "\n- The office is in Bern");

    var applied = decide(pending(), "keep", null);
    assertThat(applied.action()).isEqualTo("keep");
    assertThat(active()).contains(MINE).doesNotContain("The contract renews on July 31");

    page("a", 2, JULY + "\n- The office is in Basel");
    assertThat(changes(true)).isEmpty();
    assertThat(active()).contains(MINE, "The office is in Basel").doesNotContain("The contract renews on July 31");

    page("a", 3, AUGUST + "\n- The office is in Basel");
    assertThat(pending().previous()).extracting(Statement::content).containsExactly("The contract renews on July 31");
    assertThat(pending().latest()).extracting(Statement::content).containsExactly("The contract renews on August 31");
    assertThat(active()).contains(MINE);
  }

  @Test
  void revisingReplacesTheCorrectionAndRepeatingTheRequestChangesNothing() {
    page("a", 0, MAY);
    correct("The contract renews on May 31", MINE);
    page("a", 1, JULY);
    var c = pending();
    var request = previewed(c, "revise", "The contract renews on July 15");

    var first = service.apply("p", c.change().id(), request);
    assertThat(service.apply("p", c.change().id(), request)).isEqualTo(first);
    assertThat(active()).containsExactly("The contract renews on July 15");
    assertThat(changes(true)).isEmpty();
    assertThatThrownBy(() -> service.apply("p", c.change().id(), new SourceChangeRequest("keep", null, null, c.version(), "other")))
      .isInstanceOf(ConflictException.class);
  }

  @Test
  void flaggingOpensAConflictBetweenTheTwo() {
    page("a", 0, MAY);
    correct("The contract renews on May 31", MINE);
    page("a", 1, JULY);
    var c = pending();
    assertThatThrownBy(() -> service.preview("p", c.change().id(), request(c, "flag", "x".repeat(1001))))
      .isInstanceOf(IllegalArgumentException.class);
    var applied = decide(c, "flag", "Two dates");

    assertThat(applied.conflictId()).isNotNull();
    assertThat(memories.openDisputes(List.of(c.current().memoryId()), null)).singleElement();
    assertThat(active()).contains(MINE, "The contract renews on July 31");
  }

  @Test
  void aDecisionHoldsWhileAPageWithoutKeysStillSaysTheSame() {
    for (String action : List.of("keep", "flag")) {
      String id = action + "-page";
      String old = "The " + action + " contract ends in May";
      String mine = "The " + action + " contract ends in June";
      page(id, 0, "- " + old);
      correct(old, mine);
      page(id, 1, "- The " + action + " contract ends in July");
      decide(pending(), action, action.equals("flag") ? "Two dates" : null);

      page(id, 2, "- The " + action + " contract ends in July\n- The " + action + " office moved");
      assertThat(changes(true)).as(action).isEmpty();
      page(id, 3, "- The " + action + " contract ends in August\n- The " + action + " office moved");
      assertThat(pending().latest()).as(action).extracting(Statement::content).containsExactly("The " + action + " contract ends in August");
      decide(pending(), "keep", null);
      assertThat(active()).contains(mine);
    }
  }

  @Test
  void aFlagNeedsAStatementOfTheSource() {
    page("a", 0, MAY + "\n- The office is in Bern");
    correct("The contract renews on May 31", MINE);
    page("a", 1, "- The office is in Bern");

    var c = pending();
    assertThat(c.latest()).isEmpty();
    assertThatThrownBy(() -> service.preview("p", c.change().id(), request(c, "flag", "why"))).isInstanceOf(IllegalArgumentException.class);
    decide(c, "keep", null);
    page("a", 2, "- The office is in Bern\n");
    assertThat(changes(true)).isEmpty();
  }

  @Test
  void aSourceThatAgreesIsRecordedAndTheCorrectionOutlivesItsDeletion() {
    page("a", 0, MAY);
    correct("The contract renews on May 31", MINE);
    page("a", 1, "- renewal | " + MINE);

    assertThat(changes(true)).isEmpty();
    assertThat(changes(null, "converged")).hasSize(1);
    assertThat(active()).containsExactly(MINE);
    ingestor.delete(source, "a");
    assertThat(active()).containsExactly(MINE);
  }

  @Test
  void repeatedUpdatesStayOneComparisonAndGoingBackClosesIt() {
    page("a", 0, MAY);
    correct("The contract renews on May 31", MINE);
    page("a", 1, JULY);
    var first = pending();
    page("a", 2, AUGUST);
    var second = pending();

    assertThat(second.change().id()).isEqualTo(first.change().id());
    assertThat(second.change().updates()).isEqualTo(2);
    assertThat(second.previous()).extracting(Statement::content).containsExactly("The contract renews on May 31");
    assertThat(second.latest()).extracting(Statement::content).containsExactly("The contract renews on August 31");
    assertThatThrownBy(() -> service.preview("p", first.change().id(), request(first, "keep", null))).isInstanceOf(ConflictException.class);

    page("a", 3, MAY);
    assertThat(changes(true)).isEmpty();
    assertThat(changes(null, "disputed")).singleElement().satisfies(c -> assertThat(c.resolution()).isEqualTo("withdrawn"));
    assertThat(active()).contains(MINE);
  }

  @Test
  void goingBackAndForthStaysVisibleWithoutACorrection() {
    page("a", 0, MAY);
    page("a", 1, JULY);
    page("a", 2, MAY);
    page("a", 3, JULY);
    assertThat(changes(null, "changed")).hasSize(3);
    page("a", 3, JULY);
    assertThat(changes(null, "changed")).hasSize(3);
  }

  @Test
  void aSourceUpdateOrAnotherCorrectionAfterThePreviewIsRefused() {
    page("a", 0, MAY);
    correct("The contract renews on May 31", MINE);
    page("a", 1, JULY);
    var c = pending();
    var request = previewed(c, "keep", null);
    page("a", 2, AUGUST);
    assertThatThrownBy(() -> service.apply("p", c.change().id(), request)).isInstanceOf(ConflictException.class);

    var again = pending();
    var other = previewed(again, "keep", null);
    correct(MINE, "The contract renews on June 29");
    assertThatThrownBy(() -> service.apply("p", again.change().id(), other)).isInstanceOf(ConflictException.class);
    assertThat(pending().current().content()).isEqualTo("The contract renews on June 29");
  }

  @Test
  void incompleteExtractionRecordsNothingAndTheRetryRecordsOnce() {
    page("a", 0, MAY);
    correct("The contract renews on May 31", MINE);
    model.unparseable = true;
    page("a", 1, JULY);
    assertThat(changes(null)).extracting(SourceChangeResponse::state).containsExactly("new");

    model.unparseable = false;
    page("a", 1, JULY);
    page("a", 1, JULY);
    assertThat(pending().change().updates()).isEqualTo(1);
    assertThat(changes(null)).hasSize(2);
  }

  @Test
  void theVersionAndItsChangeAreStoredTogetherOrNotAtAll() {
    page("a", 0, MAY);
    HarvestItem stored = store.findItem("supplier", "a").orElseThrow();
    var seen = SourceObservation.of(profile, "supplier", "a", stored.sessionId(), false, List.of(new SourceObservation.Part(null, "x")), Set.of());
    assertThatThrownBy(() -> tx.executeWithoutResult(_ -> {
      store.completeItem(new HarvestItem("supplier", "a", stored.sessionId(), "v2", null, 0, "run"), seen);
      throw new IllegalStateException("crash");
    })).hasMessage("crash");

    assertThat(store.findItem("supplier", "a").orElseThrow().versionHash()).isEqualTo(stored.versionHash());
    assertThat(changes(null)).extracting(SourceChangeResponse::state).containsExactly("new");
  }

  @Test
  void aDeletedItemLeavesOnlyACountAndReturnsAsANewOne() {
    page("a", 0, MAY);
    correct("The contract renews on May 31", MINE);
    page("a", 1, JULY);
    String id = pending().change().id();

    ingestor.delete(source, "a");
    assertThat(changes(null)).isEmpty();
    assertThatThrownBy(() -> service.compare("p", id)).isInstanceOf(NotFoundException.class);
    assertThat(service.counts("p", null)).singleElement().satisfies(c -> assertThat(c.itemsDeleted()).isEqualTo(1));
    assertThat(jdbc.sql("SELECT COUNT(*) FROM source_items").query(Integer.class).single()).isZero();
    assertThat(active()).containsExactly(MINE);

    page("a", 2, JULY);
    // The person's correction still stands, so what the returned item says about it is compared again.
    assertThat(changes(null)).extracting(SourceChangeResponse::state).contains("disputed");
    assertThat(active()).contains(MINE, "The contract renews on July 31");
  }

  @Test
  void aRemovedTurnKeepsTheCorrectionAndIsReportedGone() {
    thread(turn("1", 0, MAY), turn("2", 0, "- The invoice was paid"));
    correct("The contract renews on May 31", MINE);
    thread(turn("2", 0, "- The invoice was paid"));

    assertThat(changes(null, "gone")).singleElement().satisfies(c -> assertThat(c.part()).isEqualTo("1"));
    assertThat(changes(true)).isEmpty();
    assertThat(active()).contains(MINE);
  }

  @Test
  void aForgottenCorrectionOrSourceTextIsNoLongerShown() {
    page("a", 0, MAY);
    RevisionResponse original = inForce("The contract renews on May 31");
    correct("The contract renews on May 31", MINE);
    page("a", 1, JULY);
    memories.forgetMemory(profile, original.memoryId());
    assertThat(pending().previousAvailable()).isFalse();
    assertThat(pending().previous()).isEmpty();

    memories.forgetMemory(profile, inForce(MINE).memoryId());
    assertThat(changes(null, "disputed")).isEmpty();
    assertThat(jdbc.sql("SELECT COUNT(*) FROM source_changes WHERE assertion_id IS NOT NULL").query(Integer.class).single()).isZero();
  }

  @Test
  void aRawSourceCountsItemsOnlyAndASwitchBackIsNoChange() {
    source = source(SourceMode.RAW);
    thread(turn("1", 0, MAY));
    thread(turn("1", 1, JULY), turn("2", 1, "ok"));
    assertThat(changes(null)).extracting(SourceChangeResponse::state, SourceChangeResponse::part)
      .containsExactly(tuple("changed", ""), tuple("new", ""));
    assertThat(service.compare("p", changes(null, "changed").getFirst().id()).latest()).isEmpty();

    source = source(SourceMode.FULL);
    thread(turn("1", 1, JULY), turn("2", 1, "ok"));
    assertThat(changes(null).getFirst().state()).isEqualTo("reprocessed");
  }

  @Test
  void aDuplicateTurnNameFallsBackToTheWholeItem() {
    var seen = SourceObservation.of(profile, "supplier", "a", "s", false, List.of(new SourceObservation.Part("1", "x"),
      new SourceObservation.Part("1", "y"), new SourceObservation.Part("2", "z")), Set.of());
    assertThat(seen.fragments()).containsOnlyKeys("2");
  }

  @Test
  void aSemanticConflictCannotTakeACorrectionBack() {
    page("a", 0, "- The contract renews on May 31");
    correct("The contract renews on May 31", MINE);
    RevisionResponse mine = inForce(MINE);
    Memory incoming = Memory.of(MemoryType.FACT, "The contract renews on July 31", "other", null,
      memories.listMemories(profile, null, null).getFirst().payload());
    memories.store(profile, incoming.withConflict(new ConflictDecision(mine.revisionId(), "correction", "contract", "renewal",
      "renews on July 31", "renews on June 30")), GraphFragment.empty(), 0);

    assertThat(memories.revisions(profile, mine.memoryId())).filteredOn(r -> r.recordedTo() == null && r.assertionId().equals(mine.assertionId()))
      .singleElement().satisfies(r -> assertThat(r.invalidated()).isFalse());
  }

  @Test
  void servesOverHttpPagesAndRejectsBadInput() throws Exception {
    page("a", 0, MAY);
    page("b", 0, "- The office is in Bern");
    correct("The contract renews on May 31", MINE);
    page("a", 1, JULY);
    String base = "/v1/profiles/p/source-changes";
    String cursor = service.list("p", null, null, null, null, null, null, 1).nextCursor();
    mvc.perform(get(base).param("limit", "1")).andExpect(status().isOk()).andExpect(jsonPath("$.changes[0].pending").value(true));
    mvc.perform(get(base).param("limit", "5").param("cursor", cursor)).andExpect(jsonPath("$.changes.length()").value(2))
      .andExpect(jsonPath("$.nextCursor").value(org.hamcrest.Matchers.nullValue()));
    mvc.perform(get(base + "/counts")).andExpect(jsonPath("$[0].pending").value(1)).andExpect(jsonPath("$[0].added").value(2));
    for (String query : List.of("limit=0", "state=odd", "cursor=x", "source=A'", "from=yesterday")) {
      mvc.perform(get(base + "?" + query)).andExpect(status().isBadRequest());
    }
    mvc.perform(get(base + "/none")).andExpect(status().isNotFound());
    var c = pending();
    String body = "{\"action\":\"%s\",\"version\":\"%s\"}";
    mvc.perform(post(base + "/" + c.change().id() + "/preview").contentType("application/json").content(body.formatted("keep", c.version())))
      .andExpect(status().isOk()).andExpect(jsonPath("$.effects.length()").value(3));
    mvc.perform(post(base + "/" + c.change().id() + "/preview").contentType("application/json").content(body.formatted("keep", "stale")))
      .andExpect(status().isConflict());
    for (String action : List.of("drop", "revise", "flag")) {
      mvc.perform(post(base + "/" + c.change().id() + "/preview").contentType("application/json").content(body.formatted(action, c.version())))
        .andExpect(status().isBadRequest());
    }
    mvc.perform(post(base + "/" + c.change().id() + "/apply").contentType("application/json").content(body.formatted("keep", c.version())))
      .andExpect(status().isBadRequest());
    memories.getOrCreateProfile("other");
    mvc.perform(get("/v1/profiles/other/source-changes/" + c.change().id())).andExpect(status().isNotFound());
  }

  @Test
  void removingTheSourceOrTheSpaceRemovesItsChanges() {
    page("a", 0, MAY);
    correct("The contract renews on May 31", MINE);
    page("a", 1, JULY);
    store.deleteSource("supplier");
    for (String table : List.of("source_items", "source_fragments", "source_changes", "source_change_steps", "source_baselines", "source_deletions")) {
      assertThat(jdbc.sql("SELECT COUNT(*) FROM " + table).query(Integer.class).single()).as(table).isZero();
    }
    assertThat(active()).contains(MINE);
  }

  @Test
  void closedEntriesExpireAndPendingOnesStay() {
    page("a", 0, MAY);
    correct("The contract renews on May 31", MINE);
    page("a", 1, JULY);
    jdbc.sql("UPDATE source_changes SET updated_at = '2025-01-01T00:00:00.000000000Z'").update();
    assertThat(changes(null)).singleElement().satisfies(c -> assertThat(c.pending()).isTrue());
    page("b", 0, "- The office is in Bern");
    assertThat(jdbc.sql("SELECT COUNT(*) FROM source_changes").query(Integer.class).single()).isEqualTo(2);
  }
}
