package dev.alvo.pieria.wiki;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import dev.alvo.pieria.tools.Tokens;
import dev.alvo.pieria.wiki.WikiData.Decision;
import dev.alvo.pieria.wiki.WikiData.Kind;
import dev.alvo.pieria.wiki.WikiData.State;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

class TopicCuratorTests {
  private static final String MARKER = "Candidates (JSON):";

  @TempDir Path temp;
  HikariDataSource ds;
  MemoryStore store;
  String profile;
  FakeModelGateway model;
  TopicCurator curator;

  @BeforeEach
  void setup() {
    ds = new HikariDataSource();
    ds.setJdbcUrl("jdbc:sqlite:" + temp.resolve("wiki.db")
      + "?busy_timeout=10000&foreign_keys=on&transaction_mode=IMMEDIATE");
    ds.setMaximumPoolSize(4);
    ds.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(ds).load().migrate();
    var proxy = new ProxyFactory(new SqliteMemoryStore(JdbcClient.create(ds)));
    proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(ds),
      new AnnotationTransactionAttributeSource()));
    store = (MemoryStore) proxy.getProxy();
    profile = store.getOrCreateProfile("wiki").id();
    model = new FakeModelGateway();
    model.setServingRole(SlotRole.PRIMARY);
    curator = new TopicCurator(store, model);
  }

  @AfterEach
  void close() {
    ds.close();
  }

  private static WikiProperties cfg(int batch, int inputTokens, int recurateDays) {
    return new WikiProperties(true, 2, 80, 20, inputTokens, 3000, 30, 0.2, 30, 300, batch, recurateDays);
  }

  private static Subject subject(int i, String title, int support) {
    String id = "s%02d".formatted(i);
    return new Subject(id, Kind.ENTITY, title, title, List.of(), null, List.of(), List.of(), List.of(), Set.of(id),
      support, 1000 - i, 1, 0, State.PAGE, null, "sig");
  }

  /** Subjects whose aliases are long aliases, so a few of them fill the smallest allowed input budget. */
  private static List<Subject> bulky(int n, int repeat) {
    List<Subject> out = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      Subject base = subject(i, "Title " + i, 10);
      List<String> aliases = List.of("a".repeat(repeat), "b".repeat(repeat), "c".repeat(repeat));
      out.add(new Subject(base.id(), base.kind(), base.title(), base.title(), aliases, null, List.of(), List.of(), List.of(),
        base.memoryIds(), base.support(), base.prior(), 1, 0, State.PAGE, null, "sig"));
    }
    return out;
  }

  private static List<Subject> subjects(int n, int support) {
    List<Subject> out = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      out.add(subject(i, "Title " + i, support));
    }
    return out;
  }

  private TopicCurator.Outcome curate(List<Subject> candidates, boolean force, WikiProperties cfg) {
    return curator.curate(profile, "wiki", candidates, Map.of(), force, cfg, () -> false);
  }

  private Map<String, Decision> stored() {
    return store.readWiki(w -> w.decisions(profile));
  }

  private static boolean asks(String prompt, String id) {
    return prompt.substring(prompt.indexOf(MARKER)).contains("\"id\":\"" + id + "\"");
  }

  @Test
  void firstRunAsksEveryCandidateInBatchesByPrior() {
    var outcome = curate(subjects(85, 10), false, cfg(40, 100000, 30));

    assertThat(outcome.asked()).isEqualTo(85);
    assertThat(outcome.stopped()).isNull();
    assertThat(outcome.decisions()).hasSize(85);
    assertThat(stored()).hasSize(85);
    assertThat(model.prompts).hasSize(3);
    assertThat(asks(model.prompts.get(0), "s00")).isTrue();
    assertThat(asks(model.prompts.get(0), "s39")).isTrue();
    assertThat(asks(model.prompts.get(0), "s40")).isFalse();
    assertThat(asks(model.prompts.get(2), "s84")).isTrue();
    assertThat(stored().get("s00").generatedBy()).isNotNull();
    assertThat(stored().get("s00").support()).isEqualTo(10);
  }

  @Test
  void askedCountsTheCandidatesSentNotTheCalls() {
    var outcome = curate(subjects(7, 10), false, cfg(40, 100000, 30));

    assertThat(model.prompts).hasSize(1);
    assertThat(outcome.asked()).isEqualTo(7);
  }

  @Test
  void unchangedCandidatesAreNotAskedAgain() {
    curate(subjects(5, 10), false, cfg(40, 100000, 30));
    model.prompts.clear();

    var outcome = curate(subjects(5, 10), false, cfg(40, 100000, 30));

    assertThat(outcome.asked()).isZero();
    assertThat(model.prompts).isEmpty();
    assertThat(outcome.decisions()).hasSize(5);
  }

  @Test
  void supportGrowthOfHalfReasksThatCandidateOnly() {
    curate(subjects(3, 10), false, cfg(40, 100000, 30));
    model.prompts.clear();

    List<Subject> grown = new ArrayList<>(subjects(3, 10));
    grown.set(1, subject(1, "Title 1", 15));
    curate(grown, false, cfg(40, 100000, 30));

    assertThat(model.prompts).hasSize(1);
    assertThat(asks(model.prompts.get(0), "s01")).isTrue();
    assertThat(asks(model.prompts.get(0), "s00")).isFalse();
    assertThat(asks(model.prompts.get(0), "s02")).isFalse();
    assertThat(stored().get("s01").support()).isEqualTo(15);

    model.prompts.clear();
    List<Subject> almost = new ArrayList<>(grown);
    almost.set(0, subject(0, "Title 0", 14));
    curate(almost, false, cfg(40, 100000, 30));
    assertThat(model.prompts).isEmpty();
  }

  @Test
  void aNameChangeReasks() {
    curate(subjects(3, 10), false, cfg(40, 100000, 30));
    model.prompts.clear();

    List<Subject> renamed = new ArrayList<>(subjects(3, 10));
    renamed.set(2, subject(2, "Another name", 10));
    curate(renamed, false, cfg(40, 100000, 30));

    assertThat(model.prompts).hasSize(1);
    assertThat(asks(model.prompts.get(0), "s02")).isTrue();
    assertThat(asks(model.prompts.get(0), "s00")).isFalse();
  }

  @Test
  void anOldDecisionIsReasked() {
    curate(subjects(2, 10), false, cfg(40, 100000, 30));
    Decision old = stored().get("s00");
    store.writeWiki(w -> {
      w.saveDecisions(profile, List.of(new Decision(old.subjectId(), old.action(), old.title(), old.intoId(),
        old.reason(), old.support(), old.namesHash(), Instant.now().minusSeconds(31L * 86400), old.generatedBy())));
      return null;
    });
    model.prompts.clear();

    curate(subjects(2, 10), false, cfg(40, 100000, 30));

    assertThat(model.prompts).hasSize(1);
    assertThat(asks(model.prompts.get(0), "s00")).isTrue();
    assertThat(asks(model.prompts.get(0), "s01")).isFalse();
  }

  @Test
  void aDecisionWhoseTargetVanishedIsReasked() {
    model.curationReply = "{\"decisions\":[{\"id\":\"s00\",\"action\":\"topic\"},"
      + "{\"id\":\"s01\",\"action\":\"merge\",\"into\":\"s00\"}]}";
    curate(subjects(2, 10), false, cfg(40, 100000, 30));
    assertThat(stored().get("s01").intoId()).isEqualTo("s00");
    model.curationReply = null;
    model.prompts.clear();

    var outcome = curate(List.of(subject(1, "Title 1", 10)), false, cfg(40, 100000, 30));

    assertThat(model.prompts).hasSize(1);
    assertThat(asks(model.prompts.get(0), "s01")).isTrue();
    assertThat(outcome.decisions().get("s01").intoId()).isNull();
  }

  @Test
  void forceReasksEverything() {
    curate(subjects(5, 10), false, cfg(40, 100000, 30));
    model.prompts.clear();

    var outcome = curate(subjects(5, 10), true, cfg(40, 100000, 30));

    assertThat(outcome.asked()).isEqualTo(5);
    for (int i = 0; i < 5; i++) {
      assertThat(asks(model.prompts.get(0), "s%02d".formatted(i))).isTrue();
    }
  }

  @Test
  void laterBatchesSeeTopicsKeptByEarlierOnes() {
    curate(subjects(6, 10), false, cfg(3, 100000, 30));

    String second = model.prompts.get(1);
    String kept = second.substring(0, second.indexOf(MARKER));
    for (String id : List.of("s00", "s01", "s02")) {
      assertThat(kept).contains("\"id\":\"" + id + "\"");
    }
    assertThat(model.prompts.get(0).substring(0, model.prompts.get(0).indexOf(MARKER))).doesNotContain("\"id\":\"s00\"");
  }

  @Test
  void aFailedBatchStopsTheRunAndKeepsEarlierDecisions() {
    StringBuilder reply = new StringBuilder("{\"decisions\":[");
    for (int i = 0; i < 40; i++) {
      reply.append(i == 0 ? "" : ",").append("{\"id\":\"s%02d\",\"action\":\"topic\"}".formatted(i));
    }
    model.curationReply = reply.append("]}").toString();

    var outcome = curate(subjects(80, 10), false, cfg(40, 100000, 30));

    assertThat(outcome.stopped()).isEqualTo("invalid-curation");
    // The second batch failed, then its front half failed too; a candidate sent twice is counted once.
    assertThat(model.prompts).hasSize(3);
    assertThat(asks(model.prompts.get(2), "s40")).isTrue();
    assertThat(asks(model.prompts.get(2), "s59")).isTrue();
    assertThat(asks(model.prompts.get(2), "s60")).isFalse();
    assertThat(outcome.asked()).isEqualTo(80);
    assertThat(stored()).hasSize(40);
    assertThat(outcome.decisions()).hasSize(40);
  }

  @Test
  void anInvalidBatchIsRetriedOnceAtHalfItsSizeAndTheRunGoesOn() {
    var weak = new FakeModelGateway() {
      int calls;

      @Override
      public String writeWikiCuration(String prompt) {
        String reply = super.writeWikiCuration(prompt);
        return ++calls == 1 ? "not json" : reply;
      }
    };
    weak.setServingRole(SlotRole.PRIMARY);

    var outcome = new TopicCurator(store, weak).curate(profile, "wiki", subjects(10, 10), Map.of(), false,
      cfg(10, 100000, 30), () -> false);

    assertThat(weak.prompts).hasSize(3);
    assertThat(asks(weak.prompts.get(1), "s04")).isTrue();
    assertThat(asks(weak.prompts.get(1), "s05")).isFalse();
    assertThat(asks(weak.prompts.get(2), "s05")).isTrue();
    assertThat(asks(weak.prompts.get(2), "s09")).isTrue();
    assertThat(outcome.stopped()).isNull();
    assertThat(outcome.asked()).isEqualTo(10);
    assertThat(stored()).hasSize(10);
  }

  @Test
  void curationYieldsToWakeBeforeABatchAndKeepsWhatItDecided() {
    int[] polls = {0};

    var outcome = curator.curate(profile, "wiki", subjects(6, 10), Map.of(), false, cfg(3, 100000, 30),
      () -> polls[0]++ >= 1);

    assertThat(outcome.stopped()).isEqualTo("woke");
    assertThat(model.prompts).hasSize(1);
    assertThat(outcome.asked()).isEqualTo(3);
    assertThat(stored().keySet()).containsExactlyInAnyOrder("s00", "s01", "s02");
  }

  @Test
  void anUnavailableModelStopsTheRun() {
    model.curationFailure = true;

    var outcome = curate(subjects(5, 10), false, cfg(40, 100000, 30));

    assertThat(outcome.stopped()).isEqualTo("model-unavailable");
    assertThat(stored()).isEmpty();
  }

  @Test
  void aBatchIsShrunkUntilItsPromptFits() {
    List<Subject> all = bulky(12, 300);
    int limit = Math.max(1000,
      (int) Tokens.estimate(WikiPrompts.curation("wiki", List.of(), all.subList(0, 3), Map.of())));

    var outcome = curate(all, false, cfg(40, limit, 30));

    assertThat(model.prompts).hasSizeGreaterThan(1);
    assertThat(model.prompts).allSatisfy(p -> assertThat(Tokens.estimate(p)).isLessThanOrEqualTo(limit));
    assertThat(outcome.decisions()).hasSize(12);
    assertThat(outcome.stopped()).isNull();
  }

  @Test
  void aCandidateThatNeverFitsStaysUndecided() {
    var outcome = curate(bulky(2, 5000), false, cfg(40, 1000, 30));

    assertThat(model.prompts).isEmpty();
    assertThat(outcome.decisions()).isEmpty();
    assertThat(outcome.stopped()).isNull();
  }

  @Test
  void decisionsOfVanishedCandidatesAreDeleted() {
    curate(subjects(4, 10), false, cfg(40, 100000, 30));

    curate(subjects(2, 10), false, cfg(40, 100000, 30));

    assertThat(stored().keySet()).containsExactlyInAnyOrder("s00", "s01");
  }

  @Test
  void keptTopicsAppearUnderTheirDecidedTitle() {
    StringBuilder reply = new StringBuilder("{\"decisions\":[");
    for (int i = 0; i < 3; i++) {
      reply.append(i == 0 ? "" : ",").append("{\"id\":\"s%02d\",\"action\":\"topic\",\"title\":\"Better %d\"}".formatted(i, i));
    }
    model.curationReply = reply.append("]}").toString();

    curate(subjects(6, 10), false, cfg(3, 100000, 30));

    String second = model.prompts.get(1);
    String kept = second.substring(0, second.indexOf(MARKER));
    assertThat(kept).contains("Better 0").contains("Better 2").doesNotContain("Title 0");
  }

  @Test
  void namesThatConcatenateAlikeHashApart() {
    Subject a = new Subject("a", Kind.ENTITY, "foo", "foo", List.of("bar"), null, List.of(), List.of(), List.of(),
      Set.of("a"), 1, 0, 1, 0, State.PAGE, null, "sig");
    Subject b = new Subject("a", Kind.ENTITY, "barfoo", "barfoo", List.of(), null, List.of(), List.of(), List.of(),
      Set.of("a"), 1, 0, 1, 0, State.PAGE, null, "sig");

    assertThat(TopicCurator.namesHash(a)).isNotEqualTo(TopicCurator.namesHash(b));
  }

  @Test
  void swappingWhichSpellingIsTheTitleKeepsTheHash() {
    Subject a = new Subject("a", Kind.ENTITY, "Pieria daemon", "Pieria daemon", List.of("pieria-daemon", "pieria daemon"),
      null, List.of(), List.of(), List.of(), Set.of("a"), 1, 0, 1, 0, State.PAGE, null, "sig");
    Subject b = new Subject("a", Kind.ENTITY, "Pieria-Daemon", "Pieria-Daemon", List.of("pieria daemon", "Pieria Daemon"),
      null, List.of(), List.of(), List.of(), Set.of("a"), 1, 0, 1, 0, State.PAGE, null, "sig");

    assertThat(TopicCurator.namesHash(a)).isEqualTo(TopicCurator.namesHash(b));
  }

  @Test
  void aTimedOutCallEndsTheRunAsModelUnavailable() {
    var slow = new FakeModelGateway() {
      @Override
      public String writeWikiCuration(String prompt) {
        try {
          Thread.sleep(5000);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return super.writeWikiCuration(prompt);
      }
    };
    var outcome = new TopicCurator(store, slow).curate(profile, "wiki", subjects(3, 10), Map.of(), false,
      new WikiProperties(true, 2, 80, 20, 100000, 3000, 1, 0.2, 30, 300, 40, 30), () -> false);

    assertThat(outcome.stopped()).isEqualTo("model-unavailable");
    assertThat(outcome.asked()).isEqualTo(3);
    assertThat(stored()).isEmpty();
  }
}
