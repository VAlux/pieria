package dev.alvo.pieria.wiki;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.api.request.RecallMode;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.TraceProperties;
import dev.alvo.pieria.config.VerifyMode;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.model.ModelUnavailableException;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.retrieval.DeterministicQueryAnalyzer;
import dev.alvo.pieria.retrieval.RetrievalService;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.storage.NoOpCodeIndexStore;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import dev.alvo.pieria.tools.Hash;
import dev.alvo.pieria.wiki.WikiData.Kind;
import dev.alvo.pieria.wiki.WikiData.Outline;
import dev.alvo.pieria.wiki.WikiData.Section;
import dev.alvo.pieria.wiki.WikiData.State;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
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

class WikiArticleWriterTests {
  private static final String VALID = "Lead sentence.[^E1]\n\n## Details\n\nMore detail.[^E2]";

  @TempDir Path temp;
  HikariDataSource ds;
  MemoryStore store;
  FakeModelGateway model;
  WikiArticleWriter writer;
  EffectiveConfigResolver config;
  RetrievalService retrievalService;
  String profile;

  @BeforeEach void setup() {
    ds = new HikariDataSource();
    ds.setJdbcUrl("jdbc:sqlite:" + temp.resolve("wiki.db") + "?busy_timeout=10000&foreign_keys=on&transaction_mode=IMMEDIATE");
    ds.setMaximumPoolSize(4);
    ds.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(ds).load().migrate();
    var proxy = new ProxyFactory(new SqliteMemoryStore(JdbcClient.create(ds)));
    proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(ds), new AnnotationTransactionAttributeSource()));
    store = (MemoryStore) proxy.getProxy();
    PieriaProperties.Retrieval retrieval = new PieriaProperties.Retrieval(true, 60, 3.0, 1.0, 1.0, 1.0, 0.5, 1.0, 2,
      20, 8, 10, 3000, 0.0, 0.0, 2, 20, 8, "heuristic", RecallMode.SYNTHESIZED, 0.60, 0.78,
      false, 0.4, true, 30, 400, 4000L, 1.0);
    PieriaProperties props = new PieriaProperties(null, null, null,
      new PieriaProperties.Ingestion(10000, 2, 4, VerifyMode.ALWAYS,
        1, 0, 0, false, 3, 3, 32, 5, false, 5000, true, 0.70), retrieval, null);
    config = EffectiveConfigResolver.withoutOverrides(props);
    model = new FakeModelGateway();
    model.setServingRole(SlotRole.PRIMARY);
    retrievalService = new RetrievalService(store, model, new DeterministicQueryAnalyzer(),
      new NoOpCodeIndexStore(), config, TraceProperties.defaults());
    writer = new WikiArticleWriter(store, model, config, new ArticleEvidence(store, retrievalService));
    profile = store.getOrCreateProfile("wiki").id();
  }

  @AfterEach void close() { ds.close(); }

  private Subject subject(String id, String title, int members) {
    Set<String> ids = new LinkedHashSet<>();
    for (int i = 0; i < members; i++) {
      ids.add(store.insertMemory(profile, Memory.of(MemoryType.FACT, title + " fact number " + i, "s", null,
        "{\"stated_at\":\"2026-01-0" + (i + 1) + "T00:00:00Z\"}")).id());
    }
    return new Subject(id, Kind.ENTITY, title, title, List.of(), "tool", List.of(), List.of(), List.of(), ids, members, 1.0, 1, 0.0,
      State.PAGE, null, "sig-" + id);
  }

  private void save(List<Subject> subjects, List<Section> sections) {
    var pageIds = new LinkedHashSet<String>();
    subjects.forEach(s -> pageIds.add(s.id()));
    store.writeWiki(w -> {
      w.replaceSubjects(profile, subjects, Instant.parse("2026-02-01T00:00:00Z"));
      w.saveOutline(profile, new Outline(sections, pageIds, "model", null, Instant.parse("2026-02-01T00:00:00Z")));
      return null;
    });
  }

  private java.util.Optional<WikiData.Article> article(String subjectId) {
    return store.readWiki(w -> w.currentArticle(profile, subjectId));
  }

  @Test void writesAndStoresWithProvenanceAndSubjectSignature() {
    Subject s = subject("s1", "Alpha", 3);
    save(List.of(s), List.of(new Section("All", List.of("s1"), List.of())));
    model.articleReply = VALID;

    var result = writer.write(profile, "wiki", "s1", null, false).article();

    var stored = article("s1").orElseThrow();
    assertThat(stored.id()).isEqualTo(result.id());
    assertThat(stored.body()).isEqualTo(VALID);
    assertThat(stored.generatedBy()).isNotNull();
    assertThat(stored.subjectSignature()).isEqualTo(s.signature());
    assertThat(stored.evidence()).extracting(WikiData.EvidenceItem::ref).containsExactly("E1", "E2");
  }

  @Test void storedEvidenceKeepsMemoryIdsAndDatesButNoAssertionProvenance() {
    save(List.of(subject("s1", "Alpha", 3)), List.of(new Section("All", List.of("s1"), List.of())));
    model.articleReply = VALID;

    writer.write(profile, "wiki", "s1", null, false);

    String stored = JdbcClient.create(ds).sql("SELECT evidence FROM wiki_articles WHERE subject_id='s1'").query(String.class).single();
    assertThat(stored).contains("memoryId").contains("validFrom").doesNotContain("assertionId").doesNotContain("sourcePayload");
  }

  @Test void theArticleSeesOnlyItsOwnGlossaryEntries() {
    Subject alpha = subject("s1", "Alpha", 3);
    Subject beta = subject("s2", "Beta", 3);
    Subject gamma = glossary(subject("g1", "Gammaword", 1), "s1");
    Subject delta = glossary(subject("g2", "Deltaword", 1), "s2");
    save(List.of(alpha, beta, gamma, delta), List.of(new Section("All", List.of("s1", "s2"), List.of())));
    model.articleReply = VALID;

    writer.write(profile, "wiki", "s1", null, false);

    assertThat(model.prompts.getFirst()).contains("Gammaword").doesNotContain("Deltaword");
  }

  private static Subject glossary(Subject s, String parent) {
    return new Subject(s.id(), s.kind(), s.title(), s.title(), s.aliases(), s.entityType(), s.entityIds(), s.clusterIds(),
      s.synthesisIds(), s.memoryIds(), s.support(), 0.1, 1, 0.0, State.GLOSSARY, parent, s.signature());
  }

  @Test void invalidFirstReplyIsRetriedOnce() {
    save(List.of(subject("s1", "Alpha", 3)), List.of(new Section("All", List.of("s1"), List.of())));
    model.articleReplies.add("Prose without any citation.");
    model.articleReply = VALID;

    writer.write(profile, "wiki", "s1", null, false);

    assertThat(model.prompts).hasSize(2);
    assertThat(article("s1").orElseThrow().body()).isEqualTo(VALID);
  }

  @Test void twoInvalidRepliesFailWithoutStoring() {
    save(List.of(subject("s1", "Alpha", 3)), List.of(new Section("All", List.of("s1"), List.of())));
    model.articleReply = "Prose without any citation.";

    assertThatThrownBy(() -> writer.write(profile, "wiki", "s1", null, false))
      .isInstanceOfSatisfying(WikiException.class, e -> assertThat(e.status()).isEqualTo(422));
    assertThat(model.prompts).hasSize(2);
    assertThat(article("s1")).isEmpty();
  }

  @Test void modelUnavailablePropagates() {
    save(List.of(subject("s1", "Alpha", 3)), List.of(new Section("All", List.of("s1"), List.of())));
    model.articleReply = null;

    assertThatThrownBy(() -> writer.write(profile, "wiki", "s1", null, false)).isInstanceOf(ModelUnavailableException.class);
    assertThat(article("s1")).isEmpty();
  }

  @Test void writesAreSerializedDaemonWide() throws Exception {
    save(List.of(subject("s1", "Alpha", 3), subject("s2", "Beta", 3)),
      List.of(new Section("All", List.of("s1", "s2"), List.of())));
    model.articleReply = VALID;
    var start = new CountDownLatch(1);
    var threads = new ArrayList<Thread>();
    for (String id : List.of("s1", "s2")) {
      threads.add(Thread.ofVirtual().start(() -> {
        try { start.await(); } catch (InterruptedException e) { return; }
        writer.write(profile, "wiki", id, null, false);
      }));
    }
    start.countDown();
    for (Thread t : threads) t.join();

    assertThat(model.maxConcurrentArticleCalls).isEqualTo(1);
    assertThat(article("s1")).isPresent();
    assertThat(article("s2")).isPresent();
  }

  @Test void aWriteThatFindsTheArticleAlreadyCurrentStoresNothingUnlessForced() {
    save(List.of(subject("s1", "Alpha", 3)), List.of(new Section("All", List.of("s1"), List.of())));
    model.articleReply = VALID;
    var first = writer.write(profile, "wiki", "s1", null, false);

    var again = writer.write(profile, "wiki", "s1", null, false);

    assertThat(first.written()).isTrue();
    assertThat(again.written()).isFalse();
    assertThat(again.article().id()).isEqualTo(first.article().id());
    assertThat(model.prompts).hasSize(1);

    var forced = writer.write(profile, "wiki", "s1", null, true);

    assertThat(forced.written()).isTrue();
    assertThat(article("s1").orElseThrow().id()).isEqualTo(forced.article().id()).isNotEqualTo(first.article().id());
    assertThat(model.prompts).hasSize(2);
  }

  @Test void aWriteWaitingForItsTurnEndsWhenInterrupted() throws Exception {
    save(List.of(subject("s1", "Alpha", 3), subject("s2", "Beta", 3)),
      List.of(new Section("All", List.of("s1", "s2"), List.of())));
    var held = new HeldArticleGateway();
    held.setServingRole(SlotRole.PRIMARY);
    held.articleReply = VALID;
    held.hold = new CountDownLatch(1);
    var heldWriter = new WikiArticleWriter(store, held, config, new ArticleEvidence(store, retrievalService));
    Thread first = Thread.ofVirtual().start(() -> heldWriter.write(profile, "wiki", "s1", null, false));
    while (held.prompts.isEmpty()) Thread.sleep(10);
    var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
    Thread second = Thread.ofVirtual().start(() -> {
      try {
        heldWriter.write(profile, "wiki", "s2", null, false);
      } catch (Throwable t) {
        failure.set(t);
      }
    });
    Thread.sleep(200);

    second.interrupt();
    second.join(2_000);

    assertThat(second.isAlive()).isFalse();
    assertThat(failure.get()).isInstanceOfSatisfying(WikiException.class,
      e -> assertThat(e.getMessage()).isEqualTo("interrupted"));
    held.hold.countDown();
    first.join(5_000);
    assertThat(article("s1")).isPresent();
    assertThat(article("s2")).isEmpty();
  }

  @Test void homeArticleLinksTopLevelSections() {
    Subject a = subject("s1", "Alpha", 2);
    Subject b = subject("s2", "Beta", 2);
    save(List.of(a, b), List.of(new Section("Tools", List.of("s1"), List.of()),
      new Section("Concepts", List.of("s2"), List.of())));
    model.articleReply = "Intro.[^E1]\n\n## Tools\n\nSee [[s1]].[^E1]\n\n## Concepts\n\nSee [[s2]].[^E2]";

    var result = writer.write(profile, "wiki", "home", null, false).article();

    String prompt = model.prompts.getFirst();
    assertThat(prompt).contains("Tools").contains("Concepts").contains("s1").contains("s2");
    assertThat(result.body()).contains("[Alpha](wiki:s1)").contains("[Beta](wiki:s2)");
    assertThat(article("home").orElseThrow().subjectSignature())
      .isEqualTo(Hash.hash128("s1", a.signature(), "s2", b.signature()));
  }

  @Test void subjectWithFewerThanTwoEvidenceItemsIsRefused() {
    save(List.of(subject("s1", "Alpha", 1)), List.of(new Section("All", List.of("s1"), List.of())));
    model.articleReply = VALID;

    assertThatThrownBy(() -> writer.write(profile, "wiki", "s1", null, false))
      .isInstanceOfSatisfying(WikiException.class, e -> {
        assertThat(e.status()).isEqualTo(422);
        assertThat(e.getMessage()).isEqualTo("insufficient_evidence");
      });
    assertThat(model.prompts).isEmpty();
  }
}
