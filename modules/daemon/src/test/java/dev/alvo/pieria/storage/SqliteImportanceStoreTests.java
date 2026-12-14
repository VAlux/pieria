package dev.alvo.pieria.storage;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.api.request.RevisionRequest;
import dev.alvo.pieria.domain.importance.Anchor;
import dev.alvo.pieria.domain.importance.AnchorKind;
import dev.alvo.pieria.domain.importance.AnchorPrecision;
import dev.alvo.pieria.domain.importance.AnchorStatus;
import dev.alvo.pieria.domain.importance.Assessment;
import dev.alvo.pieria.domain.importance.AssessmentCounts;
import dev.alvo.pieria.domain.importance.AssessmentQueueEntry;
import dev.alvo.pieria.domain.importance.Attention;
import dev.alvo.pieria.domain.importance.Importance;
import dev.alvo.pieria.domain.importance.NowRow;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.domain.profile.ProfileScope;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.tools.DatePhrases;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The assessment queue, assessments and corrections, over a real temp-file SQLite store. */
class SqliteImportanceStoreTests {

  private static final Instant T0 = Instant.parse("2026-12-03T10:00:00Z");

  private Path dbFile;
  private HikariDataSource dataSource;
  private JdbcClient jdbc;
  private SqliteMemoryStore store;
  private Profile p;

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-importance-store-test-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    jdbc = JdbcClient.create(dataSource);
    store = new SqliteMemoryStore(jdbc);
    p = store.getOrCreateProfile("importance");
  }

  @AfterEach
  void tearDown() throws Exception {
    if (dataSource != null) {
      dataSource.close();
    }
    if (dbFile != null) {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-wal"));
      Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-shm"));
    }
  }

  private String put(Profile profile, MemoryType type, String content, String topicKey) {
    return store.store(profile.id(), Memory.of(type, content, "s", topicKey, null)).stored().id();
  }

  private Assessment assessment(String memoryId, Importance importance) {
    return assessment(p, memoryId, importance, Anchor.NONE, T0);
  }

  private static Assessment assessment(Profile profile, String memoryId, Importance importance, Anchor anchor,
                                       Instant at) {
    return new Assessment(memoryId, profile.id(), importance, anchor, "because", "local", "qwen", "primary", "ollama", "hash", at);
  }

  private static Attention fullAttention(String memoryId, Profile profile) {
    return new Attention(memoryId, profile.id(), Importance.HIGH, AnchorKind.DEADLINE, "2026-12-10",
      AnchorPrecision.DAY, true, T0.plusSeconds(60), T0.plusSeconds(30));
  }

  private List<String> queued() {
    return store.drainAssessmentQueue(100).stream().map(AssessmentQueueEntry::memoryId).toList();
  }

  private void clearQueue() {
    jdbc.sql("DELETE FROM assessment_queue").update();
  }

  private int count(String table) {
    return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Integer.class).single();
  }

  @Test
  void storingAMemoryQueuesItAndTasksToo() {
    String fact = put(p, MemoryType.FACT, "Rent is due on the 5th", null);
    String task = put(p, MemoryType.TASK, "Renew the passport", null);

    assertThat(store.drainAssessmentQueue(10)).extracting(AssessmentQueueEntry::memoryId)
      .containsExactly(fact, task);
    assertThat(store.drainAssessmentQueue(1)).extracting(AssessmentQueueEntry::memoryId).containsExactly(fact);
    assertThat(store.drainAssessmentQueue(0)).isEmpty();
    assertThat(store.drainAssessmentQueue(10)).extracting(AssessmentQueueEntry::attempts).containsExactly(0, 0);
  }

  @Test
  void restoringAnAssessedMemoryDoesNotRequeueIt() {
    String id = put(p, MemoryType.FACT, "Rent is due on the 5th", null);
    store.saveAssessment(assessment(id, Importance.HIGH));

    String again = put(p, MemoryType.FACT, "Rent is due on the 5th", null);

    assertThat(again).isEqualTo(id);
    assertThat(store.drainAssessmentQueue(10)).isEmpty();
  }

  @Test
  void restoringAForgottenMemoryDoesNotQueueIt() {
    String id = put(p, MemoryType.FACT, "Rent is due on the 5th", null);
    assertThat(store.forgetMemory(p.id(), id)).isTrue();

    put(p, MemoryType.FACT, "Rent is due on the 5th", null);

    assertThat(store.drainAssessmentQueue(10)).isEmpty();
  }

  @Test
  void saveAssessmentForAForgottenMemoryWritesNothing() {
    String id = put(p, MemoryType.FACT, "Rent is due on the 5th", null);
    assertThat(store.forgetMemory(p.id(), id)).isTrue();

    store.saveAssessment(assessment(id, Importance.HIGH));

    assertThat(count("memory_assessments")).isZero();
    assertThat(store.assessments(List.of(id))).isEmpty();
    assertThat(queued()).isEmpty();
  }

  @Test
  void saveAssessmentForAnUnknownMemoryWritesNothing() {
    store.saveAssessment(assessment("no-such-memory", Importance.HIGH));

    assertThat(count("memory_assessments")).isZero();
  }

  @Test
  void failuresCountAttemptsAndKeepTheQueueOrder() {
    String first = put(p, MemoryType.FACT, "one", null);
    String second = put(p, MemoryType.FACT, "two", null);

    store.recordAssessmentFailure(first);
    store.recordAssessmentFailure(first);

    assertThat(store.drainAssessmentQueue(10)).containsExactly(
      new AssessmentQueueEntry(first, 2, null), new AssessmentQueueEntry(second, 0, null));
    store.dropAssessmentQueueRow(first);
    assertThat(queued()).containsExactly(second);
  }

  @Test
  void saveAssessmentReplacesAndDequeues() {
    String id = put(p, MemoryType.FACT, "Rent is due on the 5th", null);
    Anchor anchor = new Anchor(AnchorKind.DEADLINE, AnchorStatus.RESOLVED, "2026-12-05", AnchorPrecision.DAY,
      "the 5th");

    store.saveAssessment(assessment(p, id, Importance.LOW, Anchor.NONE, T0));
    store.saveAssessment(assessment(p, id, Importance.HIGH, anchor, T0.plusSeconds(5)));

    assertThat(count("memory_assessments")).isEqualTo(1);
    assertThat(store.assessments(List.of(id))).containsOnlyKeys(id);
    assertThat(store.assessments(List.of(id)).get(id))
      .isEqualTo(assessment(p, id, Importance.HIGH, anchor, T0.plusSeconds(5)));
    assertThat(store.drainAssessmentQueue(10)).isEmpty();
    assertThat(store.assessments(List.of())).isEmpty();
    assertThat(store.assessments(List.of("missing"))).isEmpty();
  }

  @Test
  void anAssessmentWithoutAPrecisionRoundTrips() {
    String id = put(p, MemoryType.FACT, "Something vague is due", null);
    Anchor unresolved = new Anchor(AnchorKind.DEADLINE, AnchorStatus.UNRESOLVED, null, null, "sometime soon");

    store.saveAssessment(assessment(p, id, Importance.NORMAL, unresolved, T0));

    assertThat(store.assessments(List.of(id)).get(id).anchor()).isEqualTo(unresolved);
  }

  @Test
  void reviseWithNewContentCopiesEveryCorrectionAndQueuesTheNewRecord() {
    String old = put(p, MemoryType.FACT, "Rent is due on the 5th", null);
    store.saveAssessment(assessment(old, Importance.NORMAL));
    store.saveAttention(fullAttention(old, p));
    var revision = store.revisions(p.id(), old).getLast();

    var revised = store.revise(p.id(), old, new RevisionRequest(revision.assertionId(), revision.revisionId(),
      "Rent is due on the 6th", null, null, null));

    String fresh = revised.memoryId();
    assertThat(fresh).isNotEqualTo(old);
    assertThat(store.findAttention(fresh)).contains(fullAttention(fresh, p));
    assertThat(store.findAttention(old)).contains(fullAttention(old, p));
    assertThat(queued()).containsExactly(fresh);
  }

  @Test
  void reviseWithOnlyDatesKeepsTheRecordAndItsCorrections() {
    String id = put(p, MemoryType.FACT, "Rent is due on the 5th", null);
    store.saveAssessment(assessment(id, Importance.NORMAL));
    store.saveAttention(fullAttention(id, p));
    var revision = store.revisions(p.id(), id).getLast();

    store.revise(p.id(), id, new RevisionRequest(revision.assertionId(), revision.revisionId(), null,
      "2026-12-01T00:00:00Z", null, null));

    assertThat(count("memory_attention")).isEqualTo(1);
    assertThat(queued()).isEmpty();
  }

  @Test
  void supersessionCarriesImportanceOverrideAndPinOnly() {
    String old = put(p, MemoryType.FACT, "Rent is due on the 5th", "rent.due");
    store.saveAttention(fullAttention(old, p));

    var outcome = store.store(p.id(), Memory.of(MemoryType.FACT, "Rent is due on the 6th", "s", "rent.due", null));

    String fresh = outcome.stored().id();
    assertThat(outcome.supersededId()).isEqualTo(old);
    assertThat(store.findAttention(fresh)).hasValueSatisfying(a -> {
      assertThat(a.importance()).isEqualTo(Importance.HIGH);
      assertThat(a.pinned()).isTrue();
      assertThat(a.anchorKind()).isNull();
      assertThat(a.anchorValue()).isNull();
      assertThat(a.anchorPrecision()).isNull();
      assertThat(a.dismissedAt()).isNull();
      assertThat(a.profileId()).isEqualTo(p.id());
    });
    assertThat(store.findAttention(old)).contains(fullAttention(old, p));
  }

  @Test
  void supersessionCarriesNothingWhenThePersonSetNeitherImportanceNorPin() {
    String old = put(p, MemoryType.FACT, "Rent is due on the 5th", "rent.due");
    store.saveAttention(new Attention(old, p.id(), null, AnchorKind.DEADLINE, "2026-12-10", AnchorPrecision.DAY,
      false, T0, T0));

    String fresh = store.store(p.id(), Memory.of(MemoryType.FACT, "Rent is due on the 6th", "s", "rent.due", null))
      .stored().id();

    assertThat(store.findAttention(fresh)).isEmpty();
  }

  @Test
  void forgettingDeletesQueueAssessmentAndAttention() {
    String queuedId = put(p, MemoryType.FACT, "still queued", null);
    String assessedId = put(p, MemoryType.FACT, "assessed", null);
    String kept = put(p, MemoryType.FACT, "kept", null);
    store.saveAssessment(assessment(assessedId, Importance.HIGH));
    store.saveAttention(fullAttention(assessedId, p));
    store.saveAssessment(assessment(kept, Importance.HIGH));
    store.saveAttention(fullAttention(kept, p));

    assertThat(store.forgetMemory(p.id(), queuedId)).isTrue();
    assertThat(store.forgetMemory(p.id(), assessedId)).isTrue();

    assertThat(queued()).isEmpty();
    assertThat(store.assessments(List.of(queuedId, assessedId, kept))).containsOnlyKeys(kept);
    assertThat(store.attentions(List.of(queuedId, assessedId, kept))).containsOnlyKeys(kept);
    assertThat(store.forgetMemory(p.id(), assessedId)).isFalse();
  }

  @Test
  void deletingAProfileDeletesItsRowsAndKeepsTheChildrens() {
    Profile child = store.createProfile("importance-child", p.id());
    put(p, MemoryType.FACT, "parent queued", null);
    String parentAssessed = put(p, MemoryType.FACT, "parent assessed", null);
    String childQueued = put(child, MemoryType.FACT, "child queued", null);
    String childAssessed = put(child, MemoryType.FACT, "child assessed", null);
    store.saveAssessment(assessment(parentAssessed, Importance.HIGH));
    store.saveAttention(fullAttention(parentAssessed, p));
    store.saveAssessment(assessment(child, childAssessed, Importance.LOW, Anchor.NONE, T0));
    store.saveAttention(fullAttention(childAssessed, child));

    store.deleteProfile(p.id());

    assertThat(queued()).containsExactly(childQueued);
    assertThat(store.assessments(List.of(parentAssessed, childAssessed))).containsOnlyKeys(childAssessed);
    assertThat(store.attentions(List.of(parentAssessed, childAssessed))).containsOnlyKeys(childAssessed);
    assertThat(store.findProfile("importance")).isEmpty();
    assertThat(store.findProfile("importance-child")).hasValueSatisfying(c -> assertThat(c.parentId()).isNull());
  }

  @Test
  void backfillQueuesVisibleFirstThenHistoricalAndNeverForgotten() {
    String a = put(p, MemoryType.FACT, "A is active", null);
    String b = put(p, MemoryType.FACT, "B was true once", "topic.b");
    String c = put(p, MemoryType.FACT, "C replaces B", "topic.b");
    String d = put(p, MemoryType.FACT, "D is forgotten", null);
    String e = put(p, MemoryType.FACT, "E is already queued", null);
    store.forgetMemory(p.id(), d);
    store.saveAssessment(assessment(c, Importance.NORMAL));
    store.dropAssessmentQueueRow(a);
    store.dropAssessmentQueueRow(b);
    store.recordAssessmentFailure(e);
    assertThat(queued()).containsExactly(e);

    int added = store.backfillAssessmentQueue(Instant.now().plusSeconds(60));

    // e was queued when it was stored, so it stays ahead of the bulk rows the backfill adds.
    assertThat(added).isEqualTo(2);
    assertThat(queued()).containsExactly(e, a, b);
    assertThat(store.drainAssessmentQueue(10).getFirst().attempts()).isEqualTo(1);
    assertThat(store.backfillAssessmentQueue(Instant.now().plusSeconds(120))).isZero();
  }

  @Test
  void backfillReadsVisibilityAtTheInstantItIsGiven() {
    Instant t = Instant.parse("2026-11-01T00:00:00Z");
    String current = putAt(p, "current", t);
    String later = store.store(p.id(), new Memory(null, "s", MemoryType.FACT, "starts next month", null, null, false,
      "{}", null, t.plusSeconds(1)).withValidity(Instant.now().plusSeconds(30L * 86400), null, null)).stored().id();
    clearQueue();

    // Read now, only the current memory is visible, so it would go first; read at an instant after
    // the second one starts, both are, and the newest goes first.
    store.backfillAssessmentQueue(Instant.now().plusSeconds(60L * 86400));

    assertThat(queued()).containsExactly(later, current);
  }

  @Test
  void backfillGroupsRowsBySpaceNewestFirst() {
    Profile other = store.getOrCreateProfile("importance-other");
    Instant t = Instant.parse("2026-11-01T00:00:00Z");
    String a1 = putAt(p, "a1", t);
    String b1 = putAt(other, "b1", t.plusSeconds(1));
    String a2 = putAt(p, "a2", t.plusSeconds(2));
    String b2 = putAt(other, "b2", t.plusSeconds(3));
    clearQueue();

    store.backfillAssessmentQueue(Instant.now());

    List<String> order = queued();
    List<String> first = p.id().compareTo(other.id()) < 0 ? List.of(a2, a1) : List.of(b2, b1);
    List<String> second = p.id().compareTo(other.id()) < 0 ? List.of(b2, b1) : List.of(a2, a1);
    assertThat(order).containsExactly(first.get(0), first.get(1), second.get(0), second.get(1));
  }

  private String putAt(Profile profile, String content, Instant createdAt) {
    return store.store(profile.id(), new Memory(null, "s", MemoryType.FACT, content, null, null, false, "{}", null,
      createdAt)).stored().id();
  }

  @Test
  void aStoredOrRevisedMemoryDrainsBeforeEarlierBulkRows() {
    List<String> bulk = new java.util.ArrayList<>();
    for (int i = 0; i < 50; i++) {
      bulk.add(put(p, MemoryType.FACT, "bulk " + i, null));
    }
    clearQueue();
    assertThat(store.backfillAssessmentQueue(Instant.now())).isEqualTo(50);

    String stored = put(p, MemoryType.FACT, "just stored", null);
    var revision = store.revisions(p.id(), bulk.getFirst()).getLast();
    String revised = store.revise(p.id(), bulk.getFirst(), new RevisionRequest(revision.assertionId(),
      revision.revisionId(), "bulk 0, corrected", null, null, null)).memoryId();

    assertThat(store.drainAssessmentQueue(2)).extracting(AssessmentQueueEntry::memoryId)
      .containsExactly(stored, revised);
    assertThat(queued()).hasSize(52);
  }

  @Test
  void restoringABackfilledMemoryRaisesItsRowToTheFront() {
    Instant t = Instant.parse("2026-11-01T00:00:00Z");
    String again = putAt(p, "stored again", t);
    for (int i = 1; i <= 5; i++) {
      putAt(p, "bulk " + i, t.plusSeconds(i));
    }
    clearQueue();
    store.backfillAssessmentQueue(Instant.now());
    assertThat(queued()).hasSize(6).last().isEqualTo(again);

    assertThat(putAt(p, "stored again", t)).isEqualTo(again);

    assertThat(store.drainAssessmentQueue(1)).extracting(AssessmentQueueEntry::memoryId).containsExactly(again);
    assertThat(queued()).hasSize(6);
  }

  @Test
  void storingRuleOnlyMemoriesWritesTheirRuleRowsAndQueuesNothing() {
    String cluster = put(p, MemoryType.CLUSTER, "A cluster of memories", null);
    String code = put(p, MemoryType.FACT, "Entry point of the build", "code:file:src/a.java");
    String trace = store.store(p.id(), Memory.of(MemoryType.EVENT, "gradle test failed", "s",
      "trace:outcome:gradle test", null)).stored().id();

    assertThat(queued()).isEmpty();
    assertThat(store.assessments(List.of(cluster, code, trace))).hasSize(3).allSatisfy((id, a) -> {
      assertThat(a.classifier()).isEqualTo("rule");
      assertThat(a.importance()).isEqualTo(Importance.LOW);
      assertThat(a.anchor()).isEqualTo(Anchor.NONE);
      assertThat(a.profileId()).isEqualTo(p.id());
      assertThat(a.model()).isNull();
    });
  }

  @Test
  void aRuleRowIsWrittenOnlyWhenTheMemoryHasNoAssessmentAndRevisionsGetTheirOwn() {
    String code = put(p, MemoryType.FACT, "Entry point of the build", "code:file:src/a.java");
    store.saveAssessment(assessment(code, Importance.HIGH));

    put(p, MemoryType.FACT, "Entry point of the build", "code:file:src/a.java");
    var revision = store.revisions(p.id(), code).getLast();
    String revised = store.revise(p.id(), code, new RevisionRequest(revision.assertionId(), revision.revisionId(),
      "Entry point of the build moved", null, null, null)).memoryId();

    assertThat(store.assessments(List.of(code)).get(code)).isEqualTo(assessment(code, Importance.HIGH));
    assertThat(store.assessments(List.of(revised)).get(revised).classifier()).isEqualTo("rule");
    assertThat(queued()).isEmpty();
  }

  @Test
  void requeueSkipsRuleAssessedMemoriesButRequeuesModelAssessedOnes() {
    String code = put(p, MemoryType.FACT, "Entry point of the build", "code:file:src/a.java");
    String cluster = put(p, MemoryType.CLUSTER, "A cluster of memories", null);
    String modelAssessed = put(p, MemoryType.FACT, "Rent is due on the 5th", null);
    store.saveAssessment(assessment(modelAssessed, Importance.HIGH));

    assertThat(store.requeueAssessments(List.of(p.id()), T0, null)).isEqualTo(1);

    assertThat(queued()).containsExactly(modelAssessed);
    assertThat(store.assessments(List.of(code, cluster)).values())
      .extracting(Assessment::classifier).containsOnly("rule");
  }

  @Test
  void aRestampedBulkRowStartsItsAttemptsAgain() {
    String memory = put(p, MemoryType.FACT, "Rent is due on the 5th", null);
    clearQueue();
    store.requeueAssessments(List.of(p.id()), T0, null);
    store.recordAssessmentFailure(memory);
    store.recordAssessmentFailure(memory);

    assertThat(store.requeueAssessments(List.of(p.id()), T0, dev.alvo.pieria.model.slots.SlotRole.FALLBACK))
      .isEqualTo(1);

    assertThat(jdbc.sql("SELECT attempts || '/' || use_role FROM assessment_queue WHERE memory_id = ?")
      .param(memory).query(String.class).single()).isEqualTo("0/fallback");
  }

  @Test
  void requeueAndUnqueueAssessed() {
    Profile other = store.getOrCreateProfile("importance-other");
    String assessed = put(p, MemoryType.FACT, "assessed", null);
    String unassessed = put(p, MemoryType.FACT, "unassessed", null);
    String forgotten = put(p, MemoryType.FACT, "forgotten", null);
    put(other, MemoryType.FACT, "other profile", null);
    store.forgetMemory(p.id(), forgotten);
    store.saveAssessment(assessment(assessed, Importance.HIGH));
    clearQueue();

    int requeued = store.requeueAssessments(List.of(p.id()), T0, null);

    assertThat(requeued).isEqualTo(2);
    assertThat(queued()).containsExactlyInAnyOrder(assessed, unassessed);
    assertThat(store.requeueAssessments(List.of(p.id()), T0, null)).isZero();
    assertThat(store.requeueAssessments(List.of(), T0, null)).isZero();

    int removed = store.unqueueAssessed(List.of(p.id(), other.id()));

    assertThat(removed).isEqualTo(1);
    assertThat(queued()).containsExactly(unassessed);
    assertThat(store.assessments(List.of(assessed))).containsOnlyKeys(assessed);
    assertThat(store.unqueueAssessed(List.of())).isZero();
  }

  @Test
  void countsQueuedFailedAndAssessable() {
    Profile other = store.getOrCreateProfile("importance-other");
    String assessed = put(p, MemoryType.FACT, "assessed", null);
    put(p, MemoryType.FACT, "waiting", null);
    String failed = put(p, MemoryType.FACT, "failed", null);
    String forgotten = put(p, MemoryType.FACT, "forgotten", null);
    put(other, MemoryType.FACT, "other profile", null);
    store.forgetMemory(p.id(), forgotten);
    store.saveAssessment(assessment(p, assessed, Importance.HIGH, Anchor.NONE, T0));
    store.dropAssessmentQueueRow(failed);

    assertThat(store.assessmentCounts(List.of(p.id()))).isEqualTo(new AssessmentCounts(1, 1, 3, T0));
    assertThat(store.assessmentCounts(List.of(p.id(), other.id())))
      .isEqualTo(new AssessmentCounts(2, 1, 4, T0));
    assertThat(store.assessmentCounts(List.of(other.id()))).isEqualTo(new AssessmentCounts(1, 0, 1, null));
    assertThat(store.assessmentCounts(List.of())).isEqualTo(new AssessmentCounts(0, 0, 0, null));
  }

  @Test
  void lastAssessedAtIsTheLatestAssessmentAcrossProfiles() {
    Profile other = store.getOrCreateProfile("importance-other");
    String one = put(p, MemoryType.FACT, "one", null);
    String two = put(other, MemoryType.FACT, "two", null);
    store.saveAssessment(assessment(p, one, Importance.LOW, Anchor.NONE, T0));
    store.saveAssessment(assessment(other, two, Importance.LOW, Anchor.NONE, T0.plusMillis(500)));

    assertThat(store.assessmentCounts(List.of(p.id(), other.id())).lastAssessedAt()).isEqualTo(T0.plusMillis(500));
  }

  @Test
  void saveAttentionRoundTripsAndReplaces() {
    String id = put(p, MemoryType.FACT, "Rent is due on the 5th", null);
    Attention first = fullAttention(id, p);
    Attention second = new Attention(id, p.id(), null, AnchorKind.NONE, null, null, false, null, T0.plusSeconds(90));

    store.saveAttention(first);
    assertThat(store.findAttention(id)).contains(first);
    assertThat(store.attentions(List.of(id, "missing"))).containsExactly(Map.entry(id, first));

    store.saveAttention(second);
    assertThat(store.findAttention(id)).contains(second);
    assertThat(count("memory_attention")).isEqualTo(1);
  }

  @Test
  void saveAttentionWithNothingSetDeletesTheRow() {
    String id = put(p, MemoryType.FACT, "Rent is due on the 5th", null);
    store.saveAttention(fullAttention(id, p));
    assertThat(store.findAttention(id)).isPresent();

    store.saveAttention(new Attention(id, p.id(), null, null, null, null, false, null, T0));

    assertThat(store.findAttention(id)).isEmpty();
    assertThat(count("memory_attention")).isZero();
    store.saveAttention(new Attention(id, p.id(), null, null, null, null, false, null, T0));
    assertThat(count("memory_attention")).isZero();
  }

  @Test
  void saveAttentionWritesOnlyForALiveMemoryAndSaysWhetherItDid() {
    String live = put(p, MemoryType.FACT, "Rent is due on the 5th", null);
    String forgotten = put(p, MemoryType.FACT, "Soon forgotten", null);
    assertThat(store.forgetMemory(p.id(), forgotten)).isTrue();

    assertThat(store.saveAttention(fullAttention(live, p))).isTrue();
    assertThat(store.saveAttention(fullAttention(forgotten, p))).isFalse();
    assertThat(store.saveAttention(fullAttention("no-such-memory", p))).isFalse();
    assertThat(store.saveAttention(new Attention(forgotten, p.id(), null, null, null, null, false, null, T0)))
      .isFalse();

    assertThat(store.attentions(List.of(live, forgotten, "no-such-memory"))).containsOnlyKeys(live);
    assertThat(count("memory_attention")).isEqualTo(1);
  }

  @Test
  void aPinOrADismissalAloneIsStillACorrection() {
    String pinned = put(p, MemoryType.FACT, "pinned", null);
    String dismissed = put(p, MemoryType.FACT, "dismissed", null);

    store.saveAttention(new Attention(pinned, p.id(), null, null, null, null, true, null, T0));
    store.saveAttention(new Attention(dismissed, p.id(), null, null, null, null, false, T0, T0));

    assertThat(store.findAttention(pinned)).hasValueSatisfying(a -> assertThat(a.pinned()).isTrue());
    assertThat(store.findAttention(dismissed)).hasValueSatisfying(a -> assertThat(a.dismissedAt()).isEqualTo(T0));
  }

  @Test
  void nowRowsReadTheSubtreeAndSkipClustersSupersededAndForgotten() {
    Profile child = store.createProfile("importance-child", p.id());
    Profile unrelated = store.getOrCreateProfile("importance-unrelated");
    String parentFact = put(p, MemoryType.FACT, "parent fact", null);
    String parentTask = put(p, MemoryType.TASK, "parent task", null);
    String childFact = put(child, MemoryType.FACT, "child fact", null);
    put(p, MemoryType.CLUSTER, "a cluster summary", null);
    put(p, MemoryType.FACT, "old rent", "rent");
    String currentRent = put(p, MemoryType.FACT, "new rent", "rent");
    String forgotten = put(p, MemoryType.FACT, "forgotten fact", null);
    store.forgetMemory(p.id(), forgotten);
    put(unrelated, MemoryType.FACT, "somebody else", null);
    store.saveAssessment(assessment(parentFact, Importance.HIGH));
    store.saveAttention(fullAttention(childFact, child));

    TemporalSnapshot snapshot = store.temporalSnapshot(null, null);
    List<NowRow> scoped = store.atProfileScope(new ProfileScope(p.id(), store.profileSubtree(p.id())),
      () -> store.nowRows(p.id(), snapshot));
    List<NowRow> unscoped = store.nowRows(p.id(), snapshot);

    assertThat(scoped).extracting(r -> r.memory().id())
      .containsExactlyInAnyOrder(parentFact, parentTask, childFact, currentRent);
    assertThat(scoped).extracting(NowRow::profileName).containsOnly("importance", "importance-child");
    NowRow parentRow = rowFor(scoped, parentFact);
    assertThat(parentRow.profileId()).isEqualTo(p.id());
    assertThat(parentRow.profileName()).isEqualTo("importance");
    assertThat(parentRow.memory().content()).isEqualTo("parent fact");
    assertThat(parentRow.assessment()).isEqualTo(assessment(parentFact, Importance.HIGH));
    assertThat(parentRow.attention()).isNull();
    NowRow childRow = rowFor(scoped, childFact);
    assertThat(childRow.profileId()).isEqualTo(child.id());
    assertThat(childRow.profileName()).isEqualTo("importance-child");
    assertThat(childRow.assessment()).isNull();
    assertThat(childRow.attention()).isEqualTo(fullAttention(childFact, child));
    assertThat(unscoped).extracting(r -> r.memory().id())
      .containsExactlyInAnyOrder(parentFact, parentTask, currentRent);
  }

  @Test
  void nowRowsDoNotReadTheEmbeddingText() {
    String id = store.store(p.id(), new Memory(null, "s", MemoryType.FACT, "Rent is due on the 5th", null, null,
      false, "{}", "a long text built only for the embedding", null)).stored().id();

    assertThat(store.nowRows(p.id(), store.temporalSnapshot(null, null))).singleElement().satisfies(row -> {
      assertThat(row.memory().id()).isEqualTo(id);
      assertThat(row.memory().content()).isEqualTo("Rent is due on the 5th");
      assertThat(row.memory().embedText()).isNull();
    });
  }

  @Test
  void nowRowsIncludeMemoriesThatHaveNotStartedYet() {
    Instant now = Instant.now();
    String current = put(p, MemoryType.FACT, "current", null);
    String upcoming = store.store(p.id(), Memory.of(MemoryType.FACT, "starts next month", "s", null, null)
      .withValidity(now.plusSeconds(30L * 86400), null, null)).stored().id();
    store.store(p.id(), Memory.of(MemoryType.FACT, "ended last month", "s", null, null)
      .withValidity(now.minusSeconds(60L * 86400), now.minusSeconds(30L * 86400), null)).stored().id();

    TemporalSnapshot snapshot = store.temporalSnapshot(null, null);

    assertThat(store.nowRows(p.id(), snapshot)).extracting(r -> r.memory().id())
      .containsExactlyInAnyOrder(current, upcoming);
  }

  @Test
  void aPastSnapshotShowsOnlyWhatWasAlreadyStatedByThen() {
    Instant now = Instant.now();
    Instant past = now.minusSeconds(30L * 86400);
    // Stated before the past instant, takes effect after today: upcoming at both instants.
    String announced = statedFact("The office moves next quarter", past.minusSeconds(30L * 86400),
      now.plusSeconds(30L * 86400));
    // Stated after the past instant, takes effect after today: upcoming now, unknown back then.
    String statedLater = statedFact("The team grows next quarter", past.plusSeconds(86400),
      now.plusSeconds(30L * 86400));
    // Stored today, with no stated time: current now, unknown back then.
    String storedToday = put(p, MemoryType.FACT, "stored today", null);

    TemporalSnapshot then = store.temporalSnapshot(past.toString(), null);
    TemporalSnapshot current = store.temporalSnapshot(null, null);

    assertThat(store.nowRows(p.id(), then)).extracting(r -> r.memory().id()).containsExactly(announced);
    assertThat(store.nowRows(p.id(), current)).extracting(r -> r.memory().id())
      .containsExactlyInAnyOrder(announced, statedLater, storedToday);
  }

  private String statedFact(String content, Instant statedAt, Instant validFrom) {
    return store.store(p.id(), Memory.of(MemoryType.FACT, content, "s", null, "{\"stated_at\":\"" + statedAt + "\"}")
      .withValidity(validFrom, null, null)).stored().id();
  }

  @Test
  void nowRowsRespectTheSnapshotWatermark() {
    String before = put(p, MemoryType.FACT, "stored before the snapshot", null);
    TemporalSnapshot snapshot = store.temporalSnapshot(null, null);

    String after = put(p, MemoryType.FACT, "stored after the snapshot", null);

    assertThat(store.nowRows(p.id(), snapshot)).extracting(r -> r.memory().id()).containsExactly(before);
    assertThat(store.nowRows(p.id(), store.temporalSnapshot(null, null))).extracting(r -> r.memory().id())
      .containsExactlyInAnyOrder(before, after);
  }

  @Test
  void profileAncestorsAreNearestFirst() {
    Profile child = store.createProfile("importance-child", p.id());
    Profile grandchild = store.createProfile("importance-grandchild", child.id());

    assertThat(store.profileAncestors(grandchild.id())).containsExactly(child.id(), p.id());
    assertThat(store.profileAncestors(child.id())).containsExactly(p.id());
    assertThat(store.profileAncestors(p.id())).isEmpty();
    assertThat(store.profileAncestors("missing")).isEmpty();
  }

  @Test
  void wireValuesRoundTripIgnoringCase() {
    assertThat(Importance.HIGH.wire()).isEqualTo("high");
    assertThat(Importance.fromWire("Normal")).isEqualTo(Importance.NORMAL);
    assertThat(AnchorKind.fromWire("SCHEDULED").wire()).isEqualTo("scheduled");
    assertThat(AnchorStatus.fromWire("unresolved")).isEqualTo(AnchorStatus.UNRESOLVED);
    assertThat(AnchorPrecision.fromWire("weekend")).isEqualTo(AnchorPrecision.WEEKEND);
    assertThat(AnchorPrecision.WEEKEND.wire()).isEqualTo("weekend");
    assertThatThrownBy(() -> Importance.fromWire("urgent")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> AnchorKind.fromWire(null)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> AnchorStatus.fromWire("")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> AnchorPrecision.fromWire("hour")).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void everyDatePhrasePrecisionHasAMatchingAnchorPrecision() {
    for (DatePhrases.Precision precision : DatePhrases.Precision.values()) {
      assertThat(AnchorPrecision.of(precision).wire()).isEqualTo(precision.name().toLowerCase());
    }
  }

  private static NowRow rowFor(List<NowRow> rows, String memoryId) {
    return rows.stream().filter(r -> r.memory().id().equals(memoryId)).findFirst().orElseThrow();
  }
}
