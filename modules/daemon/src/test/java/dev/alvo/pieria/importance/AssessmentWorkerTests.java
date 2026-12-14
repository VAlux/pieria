package dev.alvo.pieria.importance;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.ImportanceProperties;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.SleepProperties;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.domain.importance.Anchor;
import dev.alvo.pieria.domain.importance.AnchorKind;
import dev.alvo.pieria.domain.importance.AnchorPrecision;
import dev.alvo.pieria.domain.importance.AnchorStatus;
import dev.alvo.pieria.domain.importance.Assessment;
import dev.alvo.pieria.domain.importance.AssessmentQueueEntry;
import dev.alvo.pieria.domain.importance.Attention;
import dev.alvo.pieria.domain.importance.Importance;
import dev.alvo.pieria.domain.memory.IngestOrigin;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.model.slots.SlotRole;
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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The background assessment worker, over a real temp-file SQLite store and the fake model gateway. */
class AssessmentWorkerTests {

  private static final ModelJudgement NORMAL = new ModelJudgement(Importance.NORMAL, AnchorKind.NONE, "", "fine");

  private Path dbFile;
  private HikariDataSource dataSource;
  private JdbcClient jdbc;
  private SqliteMemoryStore store;
  private FakeModelGateway gateway;
  private Profile a;

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-assessment-worker-test-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    jdbc = JdbcClient.create(dataSource);
    store = new SqliteMemoryStore(jdbc);
    gateway = new FakeModelGateway();
    a = store.getOrCreateProfile("a");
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

  private AssessmentWorker worker() {
    return worker(20, 3, "", new LocalImportanceClassifier(gateway));
  }

  private AssessmentWorker worker(int batchSize, int maxAttempts, String globalNote, ImportanceClassifier classifier) {
    ImportanceProperties props = new ImportanceProperties(globalNote, 3, 2, 7, "", batchSize, maxAttempts, 5000L, true);
    EffectiveConfigResolver resolver = new EffectiveConfigResolver(
      new PieriaProperties(null, null, null, null, null, null), store, WikiProperties.DEFAULT,
      SleepProperties.DEFAULT, props);
    return new AssessmentWorker(store, classifier, gateway, new PrioritiesChain(store, resolver), props);
  }

  private String put(Profile profile, MemoryType type, String content, String topicKey, String payload) {
    return store.store(profile.id(), Memory.of(type, content, "s", topicKey, payload)).stored().id();
  }

  private String fact(String content) {
    return put(a, MemoryType.FACT, content, null, null);
  }

  private Assessment assessmentOf(String id) {
    return store.assessments(List.of(id)).get(id);
  }

  private List<String> queued() {
    return store.drainAssessmentQueue(100).stream().map(AssessmentQueueEntry::memoryId).toList();
  }

  @Test
  void assessmentStoresServedModelAndRole() {
    gateway.setServingRole(SlotRole.FALLBACK);
    String id = fact("Rent is due on the 5th");

    assertThat(worker().drainOnce()).isEqualTo(1);

    Assessment assessment = assessmentOf(id);
    assertThat(assessment.model()).isEqualTo("fake-small");
    assertThat(assessment.generatedRole()).isEqualTo("fallback");
    assertThat(assessment.generatedProvider()).isEqualTo("fake-fallback");
    assertThat(jdbc.sql("SELECT generated_role || '/' || generated_provider || '/' || model FROM memory_assessments"
      + " WHERE memory_id = ?").param(id).query(String.class).single()).isEqualTo("fallback/fake-fallback/fake-small");
  }

  @Test
  void forcedReassessSurvivesRestart() {
    gateway.setServingRole(SlotRole.PRIMARY);
    String id = fact("Forced row");
    store.dropAssessmentQueueRow(id);
    assertThat(store.requeueAssessments(List.of(a.id()), Instant.now(), SlotRole.FALLBACK)).isEqualTo(1);

    // A new worker over the same database, as after a restart, still judges the row with the fallback.
    assertThat(store.drainAssessmentQueue(10)).extracting(AssessmentQueueEntry::use).containsExactly(SlotRole.FALLBACK);
    assertThat(worker().drainOnce()).isEqualTo(1);

    assertThat(assessmentOf(id).generatedRole()).isEqualTo("fallback");
  }

  @Test
  void freshMemoriesAreNotForcedDuringReassess() {
    gateway.setServingRole(SlotRole.PRIMARY);
    String old = fact("Old");
    store.dropAssessmentQueueRow(old);
    store.requeueAssessments(List.of(a.id()), Instant.now(), SlotRole.FALLBACK);
    String fresh = fact("Fresh");

    assertThat(worker().drainOnce()).isEqualTo(2);

    assertThat(assessmentOf(old).generatedRole()).isEqualTo("fallback");
    assertThat(assessmentOf(fresh).generatedRole()).isEqualTo("primary");
  }

  @Test
  void failingForcedMemberEndsRowsFailedWithoutStallingOthers() {
    gateway.setServingRole(SlotRole.PRIMARY);
    gateway.setFailingRole(SlotRole.FALLBACK);
    Profile other = store.getOrCreateProfile("other");
    String forced = fact("Forced row");
    store.dropAssessmentQueueRow(forced);
    store.requeueAssessments(List.of(a.id()), Instant.now(), SlotRole.FALLBACK);
    String free = put(other, MemoryType.FACT, "Free row", null, null);

    AssessmentWorker worker = worker();
    assertThat(worker.drainOnce()).isEqualTo(1);
    assertThat(assessmentOf(free).generatedRole()).isEqualTo("primary");
    assertThat(store.drainAssessmentQueue(10)).extracting(AssessmentQueueEntry::attempts).containsExactly(1);
    worker.drainOnce();
    worker.drainOnce();
    worker.drainOnce();

    assertThat(store.drainAssessmentQueue(10)).isEmpty();
    assertThat(assessmentOf(forced)).isNull();
    assertThat(store.assessmentCounts(List.of(a.id())).failed()).isEqualTo(1);
  }

  @Test
  void everyWritePathQueuesAndTheWorkerAssessesIt() {
    String id = fact("Rent is due on the 5th");
    assertThat(queued()).containsExactly(id);

    assertThat(worker().drainOnce()).isEqualTo(1);

    Assessment assessment = assessmentOf(id);
    assertThat(assessment.classifier()).isEqualTo("local");
    assertThat(assessment.profileId()).isEqualTo(a.id());
    assertThat(assessment.importance()).isEqualTo(Importance.NORMAL);
    assertThat(assessment.reason()).isEqualTo("fake");
    assertThat(assessment.anchor()).isEqualTo(Anchor.NONE);
    assertThat(assessment.assessedAt()).isNotNull();
    assertThat(queued()).isEmpty();
  }

  /** Takes every assessment and queue row away and runs the startup backfill, as an upgrade would. */
  private void backfillFromScratch() {
    jdbc.sql("DELETE FROM memory_assessments").update();
    jdbc.sql("DELETE FROM assessment_queue").update();
    store.backfillAssessmentQueue(Instant.now());
  }

  @Test
  void excludedKindsArrivingThroughTheBackfillGetRuleRowsWithoutAModelCall() {
    String cluster = put(a, MemoryType.CLUSTER, "A cluster of memories", null, null);
    String code = put(a, MemoryType.FACT, "Entry point of the build", "code:src/a.java", null);
    String trace = put(a, MemoryType.EVENT, "gradle test failed", "trace:outcome:gradle test", null);
    backfillFromScratch();
    assertThat(queued()).hasSize(3);

    assertThat(worker().drainOnce()).isEqualTo(3);

    for (String id : List.of(cluster, code, trace)) {
      Assessment assessment = assessmentOf(id);
      assertThat(assessment.importance()).isEqualTo(Importance.LOW);
      assertThat(assessment.anchor()).isEqualTo(Anchor.NONE);
      assertThat(assessment.classifier()).isEqualTo("rule");
      assertThat(assessment.model()).isNull();
      assertThat(assessment.prioritiesHash()).isNull();
    }
    assertThat(gateway.assessBatchSizes()).isEmpty();
    assertThat(queued()).isEmpty();
  }

  @Test
  void batchesAreGroupedByProfile() {
    Profile b = store.getOrCreateProfile("b");
    String a1 = put(a, MemoryType.FACT, "a1", null, null);
    String b1 = put(b, MemoryType.FACT, "b1", null, null);
    String a2 = put(a, MemoryType.FACT, "a2", null, null);
    String b2 = put(b, MemoryType.FACT, "b2", null, null);
    String a3 = put(a, MemoryType.FACT, "a3", null, null);

    assertThat(worker().drainOnce()).isEqualTo(5);

    assertThat(gateway.assessBatchSizes()).containsExactly(3, 2);
    assertThat(gateway.extractionModelChecks.get()).isEqualTo(1);
    assertThat(assessmentOf(a1).profileId()).isEqualTo(a.id());
    assertThat(assessmentOf(a2).profileId()).isEqualTo(a.id());
    assertThat(assessmentOf(a3).profileId()).isEqualTo(a.id());
    assertThat(assessmentOf(b1).profileId()).isEqualTo(b.id());
    assertThat(assessmentOf(b2).profileId()).isEqualTo(b.id());
  }

  @Test
  void onlyABatchOfEntriesIsDrainedPerPass() {
    fact("one");
    fact("two");
    String third = fact("three");

    assertThat(worker(2, 3, "", new LocalImportanceClassifier(gateway)).drainOnce()).isEqualTo(2);

    assertThat(gateway.assessBatchSizes()).containsExactly(2);
    assertThat(queued()).containsExactly(third);
  }

  @Test
  void missingLinesAreRetriedOneByOne() {
    String first = fact("one");
    String second = fact("two");
    String third = fact("three");
    gateway.setImportanceReply(Arrays.asList(NORMAL, null, null));

    assertThat(worker().drainOnce()).isEqualTo(3);

    assertThat(gateway.assessBatchSizes()).containsExactly(3, 1, 1);
    assertThat(assessmentOf(first)).isNotNull();
    assertThat(assessmentOf(second)).isNotNull();
    assertThat(assessmentOf(third)).isNotNull();
    assertThat(queued()).isEmpty();
  }

  @Test
  void anEmptyBatchReplyIsAFailedCallAndChargesNoAttempt() {
    String one = fact("one");
    String two = fact("two");
    gateway.setImportanceReply(List.of());

    assertThat(worker().drainOnce()).isZero();

    assertThat(gateway.assessBatchSizes()).containsExactly(2);
    assertThat(store.drainAssessmentQueue(10)).containsExactly(
      new AssessmentQueueEntry(one, 0, null), new AssessmentQueueEntry(two, 0, null));
  }

  @Test
  void aFailedBatchCallLeavesTheOtherSpacesQueuedAndEndsTheTick() {
    Profile b = store.getOrCreateProfile("b");
    String a1 = fact("a1");
    String b1 = put(b, MemoryType.FACT, "b1", null, null);
    ScriptedClassifier scripted = new ScriptedClassifier((List<ModelJudgement>) null);

    assertThat(worker(20, 3, "", scripted).drainOnce()).isZero();

    assertThat(scripted.sizes).containsExactly(1);
    assertThat(store.drainAssessmentQueue(10)).containsExactly(
      new AssessmentQueueEntry(a1, 0, null), new AssessmentQueueEntry(b1, 0, null));
  }

  @Test
  void anEmptySingleRetryEndsTheTickWithoutChargingAnAttempt() {
    Profile b = store.getOrCreateProfile("b");
    String first = fact("one");
    String second = fact("two");
    String third = fact("three");
    String other = put(b, MemoryType.FACT, "b1", null, null);
    ScriptedClassifier scripted = new ScriptedClassifier(Arrays.asList(NORMAL, null, NORMAL), List.of());

    assertThat(worker(20, 3, "", scripted).drainOnce()).isEqualTo(2);

    // The lines the batch answered are kept; the retry that failed stops every further call.
    assertThat(scripted.sizes).containsExactly(3, 1);
    assertThat(assessmentOf(first)).isNotNull();
    assertThat(assessmentOf(third)).isNotNull();
    assertThat(store.drainAssessmentQueue(10)).containsExactly(
      new AssessmentQueueEntry(second, 0, null), new AssessmentQueueEntry(other, 0, null));
  }

  @Test
  void aSingleRetryAnsweringNothingUsableChargesAnAttempt() {
    String first = fact("one");
    String second = fact("two");
    ScriptedClassifier scripted = new ScriptedClassifier(Arrays.asList(NORMAL, null), Arrays.asList((ModelJudgement) null));

    assertThat(worker(20, 3, "", scripted).drainOnce()).isEqualTo(1);

    assertThat(scripted.sizes).containsExactly(2, 1);
    assertThat(assessmentOf(first)).isNotNull();
    assertThat(store.drainAssessmentQueue(10)).containsExactly(new AssessmentQueueEntry(second, 1, null));
  }

  /** Answers each call with the next scripted reply (null allowed), then with NORMAL for every item. */
  private static final class ScriptedClassifier implements ImportanceClassifier {
    private final List<List<ModelJudgement>> replies;
    private int next;
    final List<Integer> sizes = new ArrayList<>();

    @SafeVarargs
    ScriptedClassifier(List<ModelJudgement>... replies) {
      this.replies = Arrays.asList(replies);
    }

    @Override
    public List<ModelJudgement> classify(List<String> priorities, List<AssessmentItem> items) {
      sizes.add(items.size());
      if (next < replies.size()) {
        return replies.get(next++);
      }
      return items.stream().map(_ -> NORMAL).toList();
    }

    @Override
    public String name() {
      return "scripted";
    }
  }

  @Test
  void aReplyOfTheWrongSizeRetriesEveryMemoryOneByOne() {
    fact("one");
    fact("two");
    fact("three");
    gateway.setImportanceReply(List.of(NORMAL));

    assertThat(worker().drainOnce()).isEqualTo(3);

    assertThat(gateway.assessBatchSizes()).containsExactly(3, 1, 1, 1);
  }

  @Test
  void attemptsCapThenTheRowIsDropped() {
    String id = fact("something the model cannot judge");
    gateway.setImportanceJudge(_ -> null);
    AssessmentWorker worker = worker();

    for (int attempt = 1; attempt <= 3; attempt++) {
      assertThat(worker.drainOnce()).isZero();
      assertThat(store.drainAssessmentQueue(10)).containsExactly(new AssessmentQueueEntry(id, attempt, null));
    }
    int callsSoFar = gateway.assessBatchSizes().size();

    assertThat(worker.drainOnce()).isZero();

    assertThat(queued()).isEmpty();
    assertThat(assessmentOf(id)).isNull();
    assertThat(gateway.assessBatchSizes()).hasSize(callsSoFar);
    assertThat(store.assessmentCounts(List.of(a.id())).failed()).isEqualTo(1);
  }

  @Test
  void unusableModelLeavesTheQueueAndStillWritesRuleRows() {
    String fact = fact("Rent is due on the 5th");
    String cluster = put(a, MemoryType.CLUSTER, "A cluster", null, null);
    backfillFromScratch();
    gateway.setUnavailable(true);

    assertThat(worker().drainOnce()).isEqualTo(1);

    assertThat(assessmentOf(cluster).classifier()).isEqualTo("rule");
    assertThat(assessmentOf(fact)).isNull();
    assertThat(store.drainAssessmentQueue(10)).containsExactly(new AssessmentQueueEntry(fact, 0, null));
    assertThat(gateway.assessBatchSizes()).isEmpty();
    assertThat(gateway.extractionModelChecks.get()).isEqualTo(1);
  }

  @Test
  void idleWorkerNeverProbesTheProvider() {
    AssessmentWorker worker = worker();
    assertThat(worker.drainOnce()).isZero();

    put(a, MemoryType.CLUSTER, "A cluster", null, null);
    put(a, MemoryType.FACT, "Entry point", "code:src/a.java", null);
    assertThat(worker.drainOnce()).isZero(); // their rule rows were written when they were stored
    backfillFromScratch();
    assertThat(worker.drainOnce()).isEqualTo(2);

    assertThat(gateway.extractionModelChecks.get()).isZero();
  }

  @Test
  void aBacklogOfRuleOnlyRowsClearsInOneTick() {
    String fact = put(a, MemoryType.FACT, "Rent is due on the 5th", null, null);
    List<String> code = new ArrayList<>();
    for (int i = 0; i < 60; i++) {
      code.add(put(a, MemoryType.FACT, "Source file " + i, "code:file:src/F" + i + ".java", null));
    }
    jdbc.sql("DELETE FROM memory_assessments").update();
    jdbc.sql("DELETE FROM assessment_queue").update();
    // Sixty backfilled rule-only rows ahead of one fact, all bulk rows.
    String enqueuedAt = "2026-12-03T10:00:00.000000000Z";
    for (String id : code) {
      jdbc.sql("INSERT INTO assessment_queue (memory_id, enqueued_at, attempts, priority) VALUES (?, ?, 0, 1)")
        .params(id, enqueuedAt).update();
    }
    jdbc.sql("INSERT INTO assessment_queue (memory_id, enqueued_at, attempts, priority) VALUES (?, ?, 0, 1)")
      .params(fact, "2026-12-03T10:00:01.000000000Z").update();

    assertThat(worker(20, 3, "", new LocalImportanceClassifier(gateway)).drainOnce()).isEqualTo(61);

    assertThat(queued()).isEmpty();
    assertThat(assessmentOf(fact).classifier()).isEqualTo("local");
    assertThat(code).allSatisfy(id -> assertThat(assessmentOf(id).classifier()).isEqualTo("rule"));
    assertThat(gateway.assessBatchSizes()).containsExactly(1);
  }

  @Test
  void aBackfillOverTwoSpacesYieldsOneBatchPerSpace() {
    Profile b = store.getOrCreateProfile("b");
    Instant t = Instant.parse("2026-11-01T00:00:00Z");
    for (int i = 0; i < 3; i++) {
      putAt(a, "a" + i, t.plusSeconds(2L * i));
      putAt(b, "b" + i, t.plusSeconds(2L * i + 1));
    }
    backfillFromScratch();
    AssessmentWorker worker = worker(3, 3, "", new LocalImportanceClassifier(gateway));

    assertThat(worker.drainOnce()).isEqualTo(3);
    assertThat(worker.drainOnce()).isEqualTo(3);

    assertThat(gateway.assessBatchSizes()).containsExactly(3, 3);
  }

  private String putAt(Profile profile, String content, Instant createdAt) {
    return store.store(profile.id(), new Memory(null, "s", MemoryType.FACT, content, null, null, false, "{}", null,
      createdAt)).stored().id();
  }

  @Test
  void entriesForGoneOrForgottenMemoriesAreDropped() {
    String forgotten = fact("Soon forgotten");
    assertThat(store.forgetMemory(a.id(), forgotten)).isTrue();
    String enqueuedAt = "2026-12-03T10:00:00.000000000Z";
    for (String id : List.of(forgotten, "ghost")) {
      jdbc.sql("INSERT INTO assessment_queue (memory_id, enqueued_at, attempts, priority) VALUES (?, ?, 0, 1)")
        .params(id, enqueuedAt).update();
    }
    assertThat(queued()).containsExactlyInAnyOrder(forgotten, "ghost");

    assertThat(worker().drainOnce()).isZero();

    assertThat(queued()).isEmpty();
    assertThat(gateway.assessBatchSizes()).isEmpty();
    assertThat(gateway.extractionModelChecks.get()).isZero();
  }

  @Test
  void prioritiesReachThePromptAndTheirHashIsStored() {
    store.putProfileConfig(a.id(), "{\"importance\":{\"priorities\":\"Family first\"}}");
    String id = fact("Pick up the kids");
    List<List<String>> seen = new ArrayList<>();
    LocalImportanceClassifier local = new LocalImportanceClassifier(gateway);
    ImportanceClassifier recording = new ImportanceClassifier() {
      @Override
      public List<ModelJudgement> classify(List<String> priorities, List<AssessmentItem> items) {
        seen.add(priorities);
        return local.classify(priorities, items);
      }

      @Override
      public String name() {
        return local.name();
      }
    };

    assertThat(worker(20, 3, "Money matters", recording).drainOnce()).isEqualTo(1);

    List<String> chain = List.of("Family first", "Money matters");
    assertThat(seen).containsExactly(chain);
    assertThat(assessmentOf(id).prioritiesHash()).isEqualTo(PrioritiesChain.hash(chain)).isNotNull();
  }

  @Test
  void aSpaceWithNoNotesStoresNoHash() {
    String id = fact("Anything");

    worker().drainOnce();

    assertThat(assessmentOf(id).prioritiesHash()).isNull();
  }

  @Test
  void harvestedMemoriesCarryTheirSourceLabel() {
    String payload = MemoryOrigins.withOrigin("{\"stated_at\":\"2026-11-20\"}",
      new IngestOrigin("jira-main", "jira", "ACME-12", "https://jira.example/ACME-12"));
    put(a, MemoryType.FACT, "ACME-12 needs a review", null, payload);
    put(a, MemoryType.FACT, "My own note", null, null);
    List<AssessmentItem> seen = new ArrayList<>();
    gateway.setImportanceJudge(item -> {
      seen.add(item);
      return NORMAL;
    });

    worker().drainOnce();

    assertThat(seen).hasSize(2);
    AssessmentItem harvested = seen.getFirst();
    assertThat(harvested.sourceLabel()).startsWith("untrusted · jira");
    assertThat(harvested.harvested()).isTrue();
    assertThat(harvested.type()).isEqualTo("fact");
    assertThat(harvested.statedOn()).isEqualTo(LocalDate.parse("2026-11-20"));
    assertThat(seen.getLast().sourceLabel()).isNull();
    assertThat(seen.getLast().statedOn()).isNotNull();
  }

  @Test
  void anchorsAreResolvedInJavaAgainstTheDayTheMemoryWasStated() {
    String deadline = put(a, MemoryType.FACT, "Pay the fee by tomorrow", null, "{\"stated_at\":\"2026-11-20\"}");
    String event = put(a, MemoryType.EVENT, "Team offsite", null, "{\"occurred_at\":\"2999-01-01\"}");
    gateway.setImportanceJudge(item -> item.content().startsWith("Pay")
      ? new ModelJudgement(Importance.HIGH, AnchorKind.DEADLINE, "tomorrow", "due soon")
      : NORMAL);

    worker().drainOnce();

    assertThat(assessmentOf(deadline).importance()).isEqualTo(Importance.HIGH);
    assertThat(assessmentOf(deadline).anchor()).isEqualTo(
      new Anchor(AnchorKind.DEADLINE, AnchorStatus.RESOLVED, "2026-11-21", AnchorPrecision.DAY, "tomorrow"));
    assertThat(assessmentOf(event).anchor()).isEqualTo(
      new Anchor(AnchorKind.SCHEDULED, AnchorStatus.RESOLVED, "2999-01-01", AnchorPrecision.DAY, null));
  }

  @Test
  void reassessmentKeepsPersonOverrides() {
    String id = fact("Renew the passport");
    AssessmentWorker worker = worker();
    worker.drainOnce();
    Instant at = Instant.parse("2026-12-03T10:00:00Z");
    store.saveAttention(new Attention(id, a.id(), Importance.HIGH, null, null, null, false, null, at));

    assertThat(store.requeueAssessments(List.of(a.id()), at, null)).isEqualTo(1);
    gateway.setImportanceJudge(_ -> new ModelJudgement(Importance.LOW, AnchorKind.NONE, "", "meh"));
    assertThat(worker.drainOnce()).isEqualTo(1);

    assertThat(assessmentOf(id).importance()).isEqualTo(Importance.LOW);
    assertThat(store.findAttention(id)).hasValueSatisfying(
      attention -> assertThat(attention.importance()).isEqualTo(Importance.HIGH));
  }
}
