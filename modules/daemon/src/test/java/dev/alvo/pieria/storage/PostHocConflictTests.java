package dev.alvo.pieria.storage;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.api.request.RevisionRequest;
import dev.alvo.pieria.api.response.RevisionResponse;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.temporal.ConflictDecision;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** A confirmed contradiction applied to two memories that are both already stored. */
class PostHocConflictTests {
  private static final Instant T1 = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant T2 = Instant.parse("2026-02-01T00:00:00Z");
  private static final Instant T3 = Instant.parse("2026-03-01T00:00:00Z");

  private Path dbFile;
  private HikariDataSource dataSource;
  private JdbcClient jdbc;
  private SqliteMemoryStore store;
  private String p;
  private String emacs;
  private String vim;
  private String oldRevision;

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-post-hoc-conflict-test-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    jdbc = JdbcClient.create(dataSource);
    store = new SqliteMemoryStore(jdbc);
    p = store.getOrCreateProfile("post-hoc").id();
    emacs = fact("Alice uses editor Emacs", "editor.old", T1);
    vim = fact("Alice uses editor Vim", "editor.new", T2);
    oldRevision = open(emacs).revisionId();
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

  /** Stored the way ingest stores a fact whose semantic check found nothing in time. */
  private String fact(String content, String topicKey, Instant statedAt) {
    return store.store(p, Memory.of(MemoryType.FACT, content, "s", topicKey,
      "{\"stated_at\":\"" + statedAt + "\"}").withConflict(null)).stored().id();
  }

  private static ConflictDecision decision(String relationship, String revisionId) {
    return new ConflictDecision(revisionId, relationship, "Alice", "editor", "editor Vim", "editor Emacs");
  }

  private RevisionResponse open(String memoryId) {
    return store.revisions(p, memoryId).stream()
      .filter(r -> r.memoryId().equals(memoryId) && r.recordedTo() == null && !r.invalidated())
      .findFirst().orElseThrow();
  }

  private boolean visible(String memoryId, TemporalSnapshot snapshot) {
    return !store.selectedValidity(memoryId, snapshot).isEmpty();
  }

  private TemporalSnapshot now() {
    return store.temporalSnapshot(null, null);
  }

  private TemporalSnapshot snapshot(Instant asOf, Instant knownAsOf) {
    return store.temporalSnapshot(asOf.toString(), knownAsOf.toString());
  }

  private long sequence() {
    return now().sequence();
  }

  /** Validity segments under {@code factGroup} that are still current: not yet recorded over. */
  private int openSegments(String factGroup) {
    return jdbc.sql("SELECT COUNT(*) FROM validity_segments WHERE fact_group = ? AND recorded_to IS NULL")
      .param(factGroup).query(Integer.class).single();
  }

  @Test
  void factHistoryUsesTheGroupThatExistedAtTheKnowledgeCutoff() {
    TemporalSnapshot before = now();
    String originalGroup = open(vim).factGroup();

    assertThat(store.applyConflict(p, vim, decision("replacement", oldRevision))).isTrue();

    var historical = store.factHistory(p, vim, before).orElseThrow();
    assertThat(historical.factGroup()).isEqualTo(originalGroup);
    assertThat(historical.selected()).extracting(segment -> segment.revisionId())
      .containsExactly(historical.revisions().getFirst().revisionId());
    assertThat(historical.revisions()).extracting(RevisionResponse::memoryId).containsOnly(vim);
    assertThat(store.factHistory(p, vim, now()).orElseThrow().factGroup()).isEqualTo(open(emacs).factGroup());
  }

  @Test
  void replacementHidesTheOlderFactNowButNotBeforeTheSleep() {
    String vimRevision = open(vim).revisionId();
    Instant beforeSleep = Instant.now();

    assertThat(store.applyConflict(p, vim, decision("replacement", oldRevision))).isTrue();

    assertThat(visible(emacs, now())).isFalse();
    assertThat(visible(vim, now())).isTrue();
    assertThat(visible(emacs, snapshot(T1.plus(1, ChronoUnit.DAYS), Instant.now())))
      .as("a replacement leaves the older fact its own period").isTrue();
    assertThat(visible(emacs, snapshot(Instant.now(), beforeSleep)))
      .as("knownAsOf before the sleep sees the old state").isTrue();
    assertThat(store.revisions(p, emacs)).isNotEmpty();

    RevisionResponse replaced = store.revisions(p, vim).stream()
      .filter(r -> r.revisionId().equals(vimRevision)).findFirst().orElseThrow();
    assertThat(replaced.recordedTo()).as("the slept memory's own revision is closed, not deleted").isNotNull();
    RevisionResponse related = open(vim);
    assertThat(related.revisionId()).isEqualTo(vimRevision + "@sleep:" + sequence());
    assertThat(related.validFrom()).isEqualTo(T2);
    assertThat(related.corrects()).isEqualTo(oldRevision);
    assertThat(related.factGroup()).isEqualTo(open(emacs).factGroup());
    assertThat(related.sourcePayload()).isEqualTo(replaced.sourcePayload());
    assertThat(related.conflictEvidence())
      .isEqualTo(new ObjectMapper().writeValueAsString(decision("replacement", oldRevision)));
  }

  @Test
  void correctionInvalidatesTheTargetFromItsStart() {
    Instant beforeSleep = Instant.now();

    assertThat(store.applyConflict(p, vim, decision("correction", oldRevision))).isTrue();

    Instant january = T1.plus(1, ChronoUnit.DAYS);
    assertThat(visible(emacs, snapshot(january, Instant.now()))).isFalse();
    assertThat(visible(vim, snapshot(january, Instant.now()))).as("vim is valid from emacs's start").isTrue();
    assertThat(visible(emacs, snapshot(january, beforeSleep))).isTrue();
    assertThat(open(vim).validFrom()).isEqualTo(T1);

    List<RevisionResponse> history = store.revisions(p, emacs);
    assertThat(history).filteredOn(r -> r.revisionId().equals(oldRevision))
      .singleElement().satisfies(r -> assertThat(r.recordedTo()).isNotNull());
    assertThat(history).filteredOn(RevisionResponse::invalidated).singleElement().satisfies(r -> {
      assertThat(r.revisionId()).isEqualTo(oldRevision + "@corrected:" + sequence());
      assertThat(r.corrects()).isEqualTo(oldRevision);
      assertThat(r.validFrom()).isEqualTo(T1);
    });
  }

  @Test
  void staleTargetRevisionIsSkipped() {
    RevisionResponse current = open(emacs);
    store.revise(p, emacs, new RevisionRequest(current.assertionId(), current.revisionId(), null, null,
      "2026-12-01T00:00:00Z", null));
    long before = sequence();
    List<RevisionResponse> vimHistory = store.revisions(p, vim);

    assertThat(store.applyConflict(p, vim, decision("replacement", oldRevision))).isFalse();

    assertThat(sequence()).isEqualTo(before);
    assertThat(store.revisions(p, vim)).isEqualTo(vimHistory);
  }

  @Test
  void forgottenTargetIsSkippedAndNeverRestored() {
    assertThat(store.forgetMemory(p, emacs)).isTrue();
    long before = sequence();

    assertThat(store.applyConflict(p, vim, decision("correction", oldRevision))).isFalse();

    assertThat(sequence()).isEqualTo(before);
    assertThat(jdbc.sql("SELECT forgotten FROM memories WHERE id = ?").param(emacs).query(Integer.class).single())
      .isEqualTo(1);
    assertThat(visible(emacs, snapshot(T1.plus(1, ChronoUnit.DAYS), Instant.now()))).isFalse();
    assertThat(visible(emacs, now())).isFalse();
  }

  @Test
  void forgottenSleptMemoryIsSkipped() {
    assertThat(store.forgetMemory(p, vim)).isTrue();
    long before = sequence();

    assertThat(store.applyConflict(p, vim, decision("replacement", oldRevision))).isFalse();

    assertThat(sequence()).isEqualTo(before);
    assertThat(visible(emacs, now())).isTrue();
  }

  @Test
  void correctionThatWouldEmptyTheSleptIntervalIsSkipped() {
    String bounded = store.store(p, Memory.of(MemoryType.FACT, "Alice used editor Vim at work", "s", "editor.work",
        "{\"stated_at\":\"" + T2 + "\"}")
      .withValidity(T1.minus(61, ChronoUnit.DAYS), T1, "work-turn").withConflict(null)).stored().id();
    List<RevisionResponse> history = store.revisions(p, bounded);
    long before = sequence();

    assertThat(store.applyConflict(p, bounded, decision("correction", oldRevision))).isFalse();

    assertThat(sequence()).isEqualTo(before);
    assertThat(store.revisions(p, bounded)).isEqualTo(history);
    assertThat(visible(emacs, now())).isTrue();
  }

  @Test
  void alreadyInTheTargetGroupIsANoop() {
    assertThat(store.applyConflict(p, vim, decision("replacement", oldRevision))).isTrue();
    long before = sequence();

    assertThat(store.applyConflict(p, vim, decision("replacement", oldRevision))).isFalse();

    assertThat(sequence()).isEqualTo(before);
  }

  @Test
  void selfTargetIsSkipped() {
    long before = sequence();

    assertThat(store.applyConflict(p, emacs, decision("replacement", oldRevision))).isFalse();

    assertThat(sequence()).isEqualTo(before);
    assertThat(visible(emacs, now())).isTrue();
  }

  @Test
  void targetInAnotherProfileIsSkipped() {
    String other = store.getOrCreateProfile("post-hoc-other").id();
    long before = sequence();

    assertThat(store.applyConflict(other, vim, decision("replacement", oldRevision))).isFalse();

    assertThat(sequence()).isEqualTo(before);
    assertThat(visible(emacs, now())).isTrue();
  }

  @Test
  void theSleptMemorysKeyedPredecessorIsNotRestored() {
    Instant t0 = T1.minus(31, ChronoUnit.DAYS);
    String nano = fact("Alice uses editor Nano", "editor.new", t0);
    assertThat(visible(nano, now())).as("vim superseded nano under the same key").isFalse();
    String oldGroup = open(vim).factGroup();
    assertThat(oldGroup).isNotEqualTo(open(emacs).factGroup());
    assertThat(openSegments(oldGroup)).as("vim's group holds current segments before the merge").isPositive();
    assertThat(visible(nano, snapshot(T1.plus(1, ChronoUnit.DAYS), Instant.now())))
      .as("before the merge nano holds until vim, past T1").isTrue();

    assertThat(store.applyConflict(p, vim, decision("replacement", oldRevision))).isTrue();

    assertThat(visible(nano, now())).as("relating vim to emacs must not restore nano").isFalse();
    assertThat(open(nano).factGroup()).as("vim's whole group merges into emacs's").isEqualTo(open(emacs).factGroup());
    assertThat(visible(nano, snapshot(t0.plus(1, ChronoUnit.DAYS), Instant.now()))).isTrue();
    assertThat(visible(emacs, snapshot(T1.plus(1, ChronoUnit.DAYS), Instant.now()))).isTrue();
    assertThat(visible(nano, snapshot(T1.plus(1, ChronoUnit.DAYS), Instant.now())))
      .as("the merged group hands over to emacs at T1; the old group leaves no open segment for nano").isFalse();
    assertThat(openSegments(oldGroup)).as("no segment is left open under the old group's label").isZero();
    assertThat(visible(vim, now())).isTrue();
  }

  @Test
  void aSleptMemoryHiddenByAForgottenSuccessorStaysHidden() {
    String zed = fact("Alice uses editor Zed", "editor.new", T3);
    assertThat(store.forgetMemory(p, zed)).isTrue();
    assertThat(visible(vim, now())).as("forgetting zed never restores vim").isFalse();

    assertThat(store.applyConflict(p, vim, decision("replacement", oldRevision))).isTrue();

    assertThat(visible(vim, now())).as("nor does relating vim to emacs").isFalse();
  }

  @Test
  void aSleptMemorySupersededByANewerKeyedFactStaysSuperseded() {
    String kakoune = fact("Alice uses editor Kakoune", "editor.new", T3);
    assertThat(visible(vim, now())).isFalse();

    assertThat(store.applyConflict(p, vim, decision("replacement", oldRevision))).isTrue();

    assertThat(visible(kakoune, now())).isTrue();
    assertThat(visible(vim, now())).as("vim must not become current again beside kakoune").isFalse();
  }
}
