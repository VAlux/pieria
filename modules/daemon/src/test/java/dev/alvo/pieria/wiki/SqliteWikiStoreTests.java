package dev.alvo.pieria.wiki;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.api.response.TemporalValidity;
import dev.alvo.pieria.cluster.ClusterRepository;
import dev.alvo.pieria.cluster.ClusterRepository.Member;
import dev.alvo.pieria.domain.graph.Entity;
import dev.alvo.pieria.domain.graph.GraphFragment;
import dev.alvo.pieria.domain.memory.IngestOrigin;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.storage.SqliteMemoryStore;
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

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static dev.alvo.pieria.wiki.WikiData.*;
import static org.assertj.core.api.Assertions.assertThat;

class SqliteWikiStoreTests {
  private static final ServedBy SERVED = new ServedBy(Slot.BIG, SlotRole.FALLBACK, "fake", "fake-large");
  private static final String HARVESTED = MemoryOrigins.withOrigin("{}", new IngestOrigin("jira-acme", "jira", "1", null));
  private static final Instant AT = Instant.parse("2026-03-01T10:15:30.123456789Z");

  @TempDir Path temp;
  HikariDataSource ds;
  JdbcClient jdbc;
  MemoryStore store;
  String profile;

  @BeforeEach void setup() {
    ds = new HikariDataSource();
    ds.setJdbcUrl("jdbc:sqlite:" + temp.resolve("wiki.db") + "?busy_timeout=10000&foreign_keys=on&transaction_mode=IMMEDIATE");
    ds.setMaximumPoolSize(4);
    ds.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(ds).load().migrate();
    jdbc = JdbcClient.create(ds);
    var proxy = new ProxyFactory(new SqliteMemoryStore(jdbc));
    proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(ds), new AnnotationTransactionAttributeSource()));
    store = (MemoryStore) proxy.getProxy();
    profile = store.getOrCreateProfile("wiki").id();
  }

  @AfterEach void close() { ds.close(); }

  private TemporalSnapshot now() { return store.temporalSnapshot(null, null); }

  private List<EntityStat> entityStats() { return store.readWiki(w -> w.entityStats(profile, now())); }
  private List<ClusterStat> clusterStats() { return store.readWiki(w -> w.clusterStats(profile, now())); }
  private List<Subject> subjects() { return store.readWiki(w -> w.subjects(profile)); }
  private Optional<Subject> subject(String id) { return store.readWiki(w -> w.subject(profile, id)); }
  private Instant resolvedAt() { return store.readWiki(w -> w.resolvedAt(profile)); }
  private List<String> search(String match) { return store.readWiki(w -> w.searchSubjects(profile, match, 10)); }
  private Map<String, List<String>> subjectsFor(List<String> ids) { return store.readWiki(w -> w.subjectsForMemories(profile, ids)); }
  private Optional<Article> current(String subjectId) { return store.readWiki(w -> w.currentArticle(profile, subjectId)); }
  private Optional<Outline> outline() { return store.readWiki(w -> w.outline(profile)); }
  private List<PastValue> past(Memory memory, TemporalSnapshot s, int limit) {
    return store.readWiki(w -> w.pastValues(profile, memory.id(), s, limit));
  }

  private static GraphFragment ukraine() {
    return new GraphFragment(List.of(Entity.of("place", "ukraine", null), Entity.of("concept", "regions", null)),
      List.of(new GraphFragment.EdgeTriple("ukraine", "place", "has", "regions", "concept")));
  }

  private Memory withGraph(Memory memory) { return store.store(profile, memory, ukraine()).stored(); }

  private Memory fact(String content) { return store.insertMemory(profile, Memory.of(MemoryType.FACT, content, "s", null, "{}")); }

  private String entityId(String name) {
    return jdbc.sql("SELECT id FROM entities WHERE profile_id=? AND name=?").params(profile, name).query(String.class).single();
  }

  private static Subject subject(String id, String title, List<String> aliases, Set<String> memories, double prior) {
    return new Subject(id, Kind.ENTITY, title, title, aliases, "place", List.of("e-" + id), List.of("c-" + id), List.of("syn-" + id),
      memories, memories.size(), prior, 1, 0.0, State.PAGE, null, "sig-" + id);
  }

  private Article article(String id, String subjectId, Memory cited) {
    var validity = Validity.of(store.selectedValidity(cited.id(), now()));
    return new Article(id, subjectId, "Kyiv is the capital.[^E1]",
      List.of(new EvidenceItem("E1", cited.id(), cited.content(), "fact", "direct", validity, null)), "sig-" + subjectId, SERVED, AT);
  }

  @Test void entityStatsSeeOnlyVisibleOwnNonTraceMemories() {
    Memory own = withGraph(Memory.of(MemoryType.FACT, "Ukraine has 24 oblasts", "s", null, "{}"));
    Memory harvested = withGraph(Memory.of(MemoryType.FACT, "Ukraine borders Poland", "s", null, HARVESTED));
    Memory trace = withGraph(Memory.of(MemoryType.EVENT, "ran ukraine-map", "s", null, "{\"source\":\"trace\"}"));
    Memory task = withGraph(Memory.of(MemoryType.TASK, "map the regions of Ukraine", "s", null, "{}"));
    Memory forgotten = withGraph(Memory.of(MemoryType.FACT, "Ukraine is cold", "s", null, "{}"));
    Memory ended = withGraph(Memory.of(MemoryType.FACT, "Ukraine had 25 regions", "s", "regions", "{}")
      .withValidity(Instant.parse("2020-01-01T00:00:00Z"), Instant.parse("2021-01-01T00:00:00Z"), "ended"));
    store.forgetMemory(profile, forgotten.id());
    assertThat(jdbc.sql("SELECT origin_source_id FROM memories WHERE id=?").param(harvested.id()).query(String.class).single())
      .isEqualTo("jira-acme");

    List<EntityStat> stats = entityStats();

    EntityStat stat = stats.stream().filter(s -> s.name().equals("ukraine")).findFirst().orElseThrow();
    assertThat(stat.entityId()).isEqualTo(entityId("ukraine"));
    assertThat(stat.type()).isEqualTo("place");
    assertThat(stat.memoryIds()).containsExactly(own.id())
      .doesNotContain(harvested.id(), trace.id(), task.id(), forgotten.id(), ended.id());
  }

  @Test void entityStatsSkipEntitiesWithNoQualifyingMemoryAndOtherProfiles() {
    withGraph(Memory.of(MemoryType.FACT, "Ukraine borders Poland", "s", null, HARVESTED));
    String other = store.getOrCreateProfile("other").id();
    store.store(other, Memory.of(MemoryType.FACT, "Ukraine has 24 oblasts", "s", null, "{}"), ukraine());

    assertThat(entityStats()).isEmpty();
  }

  @Test void clusterStatsReturnActiveClustersWithTheirSynthesisId() {
    Memory a = fact("SQLite has one writer");
    Memory b = fact("WAL permits readers during writes");
    Memory d = fact("Checkpoints fold the WAL back");
    Memory c = fact("Jobs use a durable queue");
    var storage = store.writeClusters(r -> r.create(profile, "Storage", "storage scope",
      List.of(new Member("memory", a.id()), new Member("memory", b.id()), new Member("memory", d.id())), "test"));
    var gone = store.writeClusters(r -> r.create(profile, "Jobs", "jobs scope", List.of(new Member("memory", c.id())), "test"));
    store.writeClusters(r -> r.dissolve(profile, gone.id(), gone.revision(), "test"));
    var sources = List.of(a, b, d).stream().map(m -> new ClusterRepository.Source(m.id(),
      jdbc.sql("SELECT id FROM assertion_revisions WHERE memory_id=?").param(m.id()).query(String.class).single())).toList();
    String fingerprint = store.readClusters(r -> r.fingerprint(profile, storage.id()));
    var synthesis = store.writeClusters(r -> r.publish(profile, storage.id(), storage.revision(), fingerprint, "Storage notes",
      List.of(new ClusterRepository.Claim("Storage notes", sources, sources)), "fake-large", "v1", "{}", "test", SERVED));

    List<ClusterStat> stats = clusterStats();

    assertThat(stats).containsExactly(new ClusterStat(storage.id(), "Storage", synthesis.id(), Set.of(a.id(), b.id(), d.id())));
  }

  @Test void sessionsOmitMemoriesWithoutOneAndEligibleCountSkipsIneligibleMemories() {
    Memory inSession = store.insertMemory(profile, Memory.of(MemoryType.FACT, "In a session", "sess-1", null, "{}"));
    Memory loose = store.insertMemory(profile, Memory.of(MemoryType.FACT, "Loose", null, null, "{}"));
    Memory harvested = store.insertMemory(profile, Memory.of(MemoryType.FACT, "From outside", "sess-2", null, HARVESTED));
    Memory task = store.insertMemory(profile, Memory.of(MemoryType.TASK, "Do something", "sess-1", null, "{}"));

    Map<String, String> sessions = store.readWiki(w -> w.sessions(profile,
      List.of(inSession.id(), loose.id(), harvested.id(), task.id())));

    assertThat(sessions).containsEntry(inSession.id(), "sess-1").doesNotContainKey(loose.id());
    Map<String, String> none = store.readWiki(w -> w.sessions(profile, List.of()));
    assertThat(none).isEmpty();
    int eligible = store.readWiki(w -> w.eligibleMemoryCount(profile, now()));
    assertThat(eligible).isEqualTo(2);
  }

  @Test void replaceSubjectsRoundTripsAndIndexesTitlesAndAliases() {
    Memory m1 = fact("Kyiv is the capital"), m2 = fact("Lviv is in the west"), m3 = fact("Rust has ownership");
    Subject ukraine = subject("s-ukraine", "Ukraine", List.of("regions in ukraine", "ua"), Set.of(m1.id(), m2.id()), 3.5);
    // A curated title is stored beside the raw resolved name.
    Subject rust = new Subject("s-rust", Kind.CODE, "src/Main.rs", "main.rs", List.of(), null, List.of(), List.of(), List.of(),
      Set.of(m3.id()), 1, 0.5, 1, 0.0, State.HIDDEN, "s-ukraine", "sig-rust");

    store.writeWiki(w -> { w.replaceSubjects(profile, List.of(rust, ukraine), AT); return null; });

    assertThat(subjects()).containsExactly(ukraine, rust);
    assertThat(subject("s-rust")).contains(rust);
    assertThat(resolvedAt()).isEqualTo(AT);
    assertThat(search("\"regions\"")).containsExactly("s-ukraine");
    assertThat(subjectsFor(List.of(m1.id(), m3.id(), "missing")))
      .isEqualTo(Map.of(m1.id(), List.of("s-ukraine"), m3.id(), List.of("s-rust")));
  }

  @Test void resolvedAtIsNullBeforeTheFirstResolution() {
    assertThat(resolvedAt()).isNull();
    assertThat(subjects()).isEmpty();
  }

  @Test void replaceSubjectsRemovesSubjectsNoLongerResolved() {
    Memory m1 = fact("Kyiv is the capital"), m2 = fact("Python has a GIL");
    Subject a = subject("s-a", "Ukraine", List.of(), Set.of(m1.id()), 2);
    Subject b = subject("s-b", "Python", List.of("cpython"), Set.of(m2.id()), 1);
    store.writeWiki(w -> { w.replaceSubjects(profile, List.of(a, b), AT); return null; });

    store.writeWiki(w -> { w.replaceSubjects(profile, List.of(a), AT.plusSeconds(60)); return null; });

    assertThat(subject("s-b")).isEmpty();
    assertThat(subjects()).containsExactly(a);
    assertThat(search("python OR cpython")).isEmpty();
    assertThat(subjectsFor(List.of(m2.id()))).isEmpty();
    assertThat(resolvedAt()).isEqualTo(AT.plusSeconds(60));
  }

  @Test void articleRoundTripsWithProvenanceAndCitations() {
    Memory m1 = fact("Kyiv is the capital");
    Subject s = subject("s-ukraine", "Ukraine", List.of(), Set.of(m1.id()), 1);
    store.writeWiki(w -> { w.replaceSubjects(profile, List.of(s), AT); return null; });
    Article written = article("a1", "s-ukraine", m1);

    store.writeWiki(w -> { w.saveArticle(profile, written, List.of()); return null; });

    assertThat(written.evidence().getFirst().validity()).isNotEmpty();
    assertThat(current("s-ukraine")).contains(written);
    assertThat(jdbc.sql("SELECT memory_id FROM wiki_article_citations WHERE article_id='a1'").query(String.class).list())
      .containsExactly(m1.id());
    assertThat(subjectsFor(List.of(m1.id())))
      .isEqualTo(Map.of(m1.id(), List.of("s-ukraine")));
  }

  @Test void currentArticleIsTheNewestWrittenForTheSubject() {
    Memory m1 = fact("Kyiv is the capital");
    Article older = article("a1", "s", m1);
    Article newer = new Article("a2", "s", "Newer.[^E1]", older.evidence(), "sig-2", null, AT.plusSeconds(5));
    store.writeWiki(w -> { w.saveArticle(profile, newer, List.of()); w.saveArticle(profile, older, List.of()); return null; });

    assertThat(current("s")).contains(newer);
  }

  @Test void forgettingACitedMemorySuppressesTheArticleAndLeavesItsSubjects() {
    Memory m1 = fact("Kyiv is the capital"), m2 = fact("Lviv is in the west");
    Subject s = subject("s-ukraine", "Ukraine", List.of(), Set.of(m1.id(), m2.id()), 1);
    store.writeWiki(w -> { w.replaceSubjects(profile, List.of(s), AT); w.saveArticle(profile, article("a1", "s-ukraine", m1), List.of()); return null; });

    store.forgetMemory(profile, m1.id());

    assertThat(current("s-ukraine")).isEmpty();
    assertThat(subject("s-ukraine")).isPresent();
    assertThat(jdbc.sql("SELECT memory_id FROM wiki_subject_memories WHERE profile_id=?").param(profile).query(String.class).list())
      .containsExactly(m2.id());
    assertThat(subject("s-ukraine").orElseThrow().memoryIds()).containsExactly(m2.id());
  }

  @Test void anArticleCitingAnAlreadyForgottenMemoryIsStoredSuppressed() {
    Memory m1 = fact("Kyiv is the capital");
    Article written = article("a1", "s", m1);
    store.forgetMemory(profile, m1.id());

    store.writeWiki(w -> { w.saveArticle(profile, written, List.of()); return null; });

    assertThat(current("s")).isEmpty();
    assertThat(jdbc.sql("SELECT body FROM wiki_articles WHERE id='a1'").query(String.class).single()).isEmpty();
  }

  @Test void pastValuesReturnEndedRevisionsOfTheSameFactGroupButNeverForgottenOnes() {
    Memory v0 = keyed("The capital is Kharkiv", "2026-01-01T00:00:00Z");
    Memory v1 = keyed("The capital is Kyiv", "2026-02-01T00:00:00Z");
    store.forgetMemory(profile, v0.id());
    Memory v2 = keyed("The capital is Kyiv city", "2026-03-01T00:00:00Z");
    TemporalSnapshot s = now();

    List<PastValue> past = past(v2, s, 5);

    assertThat(past).extracting(PastValue::memoryId).containsExactly(v1.id());
    PastValue value = past.getFirst();
    assertThat(value.content()).isEqualTo("The capital is Kyiv");
    assertThat(value.type()).isEqualTo("fact");
    assertThat(value.validity()).extracting(TemporalValidity::validTo)
      .containsExactly(Instant.parse("2026-03-01T00:00:00Z"));
    assertThat(past(v2, s, 0)).isEmpty();
  }

  @Test void pastValuesAreNewestEndedFirstAndLimited() {
    Memory v0 = keyed("The capital is Kharkiv", "2026-01-01T00:00:00Z");
    Memory v1 = keyed("The capital is Kyiv", "2026-02-01T00:00:00Z");
    Memory v2 = keyed("The capital is Kyiv city", "2026-03-01T00:00:00Z");
    TemporalSnapshot s = now();

    assertThat(past(v2, s, 5)).extracting(PastValue::memoryId)
      .containsExactly(v1.id(), v0.id());
    assertThat(past(v2, s, 1)).extracting(PastValue::memoryId)
      .containsExactly(v1.id());
  }

  private Memory keyed(String content, String from) {
    return store.store(profile, Memory.of(MemoryType.FACT, content, "s", "capital", "{}")
      .withValidity(Instant.parse(from), null, content)).stored();
  }

  private Subject withState(Subject s, State state, String parent) {
    return new Subject(s.id(), s.kind(), s.title(), s.title(), s.aliases(), s.entityType(), s.entityIds(), s.clusterIds(),
      s.synthesisIds(), s.memoryIds(), s.support(), s.prior(), s.places(), s.share(), state, parent, s.signature());
  }

  private void save(Article article, List<String> consulted) {
    store.writeWiki(w -> { w.saveArticle(profile, article, consulted); return null; });
  }

  private List<String> rows(String sql) { return jdbc.sql(sql).query(String.class).list(); }

  @Test void savingAnArticleReplacesTheSubjectsEarlierArticlesAndTheirCitations() {
    Memory m1 = fact("Kyiv is the capital"), m2 = fact("Lviv is in the west");
    save(article("a1", "s", m1), List.of());
    save(article("a0", "other", m1), List.of());
    Article newer = new Article("a2", "s", "Newer.[^E1]", article("x", "s", m2).evidence(), "sig-2", null, AT.plusSeconds(5));

    save(newer, List.of());

    assertThat(current("s")).contains(newer);
    assertThat(rows("SELECT id FROM wiki_articles ORDER BY id")).containsExactly("a0", "a2");
    assertThat(rows("SELECT article_id||':'||memory_id FROM wiki_article_citations ORDER BY article_id"))
      .containsExactly("a0:" + m1.id(), "a2:" + m2.id());
  }

  @Test void everyConsultedMemoryIsRecordedSoForgettingAnUncitedOneSuppressesTheArticle() {
    Memory cited = fact("Kyiv is the capital"), uncited = fact("Lviv is in the west");
    save(article("a1", "s", cited), List.of(cited.id(), uncited.id()));
    assertThat(rows("SELECT memory_id FROM wiki_article_citations WHERE article_id='a1'"))
      .containsExactlyInAnyOrder(cited.id(), uncited.id());

    store.forgetMemory(profile, uncited.id());

    assertThat(current("s")).isEmpty();
  }

  @Test void replaceSubjectsDropsTheArticlesOfVanishedSubjectsButKeepsHome() {
    Memory m1 = fact("Kyiv is the capital"), m2 = fact("Python has a GIL");
    Subject a = subject("s-a", "Ukraine", List.of(), Set.of(m1.id()), 2);
    Subject b = subject("s-b", "Python", List.of(), Set.of(m2.id()), 1);
    store.writeWiki(w -> { w.replaceSubjects(profile, List.of(a, b), AT); return null; });
    save(article("a-a", "s-a", m1), List.of());
    save(article("a-b", "s-b", m2), List.of());
    save(article("a-home", WikiArticleWriter.HOME, m1), List.of());

    store.writeWiki(w -> { w.replaceSubjects(profile, List.of(a), AT.plusSeconds(60)); return null; });

    assertThat(rows("SELECT id FROM wiki_articles ORDER BY id")).containsExactly("a-a", "a-home");
    assertThat(rows("SELECT DISTINCT article_id FROM wiki_article_citations ORDER BY article_id")).containsExactly("a-a", "a-home");
  }

  @Test void anUnchangedSubjectSetIsNotRewrittenButIsRestamped() {
    Memory m1 = fact("Kyiv is the capital");
    Subject a = subject("s-a", "Ukraine", List.of("ua"), Set.of(m1.id()), 2);
    store.writeWiki(w -> { w.replaceSubjects(profile, List.of(a), AT); return null; });
    jdbc.sql("CREATE TABLE subject_writes(n INTEGER)").update();
    jdbc.sql("CREATE TRIGGER subject_write AFTER INSERT ON wiki_subjects BEGIN INSERT INTO subject_writes VALUES(1); END").update();

    store.writeWiki(w -> { w.replaceSubjects(profile, List.of(a), AT.plusSeconds(60)); return null; });

    assertThat(jdbc.sql("SELECT COUNT(*) FROM subject_writes").query(Integer.class).single()).isZero();
    assertThat(resolvedAt()).isEqualTo(AT.plusSeconds(60));
    assertThat(search("ua")).containsExactly("s-a");

    Subject moved = new Subject(a.id(), a.kind(), a.title(), a.title(), a.aliases(), a.entityType(), a.entityIds(), a.clusterIds(),
      a.synthesisIds(), a.memoryIds(), a.support(), 3.0, 1, 0.0, a.state(), a.parentId(), a.signature());
    store.writeWiki(w -> { w.replaceSubjects(profile, List.of(moved), AT.plusSeconds(120)); return null; });
    assertThat(jdbc.sql("SELECT COUNT(*) FROM subject_writes").query(Integer.class).single()).isEqualTo(1);
    assertThat(subjects()).containsExactly(moved);
  }

  @Test void replaceSubjectsWritesMoreRowsThanOneStatementHolds() {
    Memory m1 = fact("Kyiv is the capital"), m2 = fact("Lviv is in the west");
    List<Subject> many = java.util.stream.IntStream.range(0, 1201)
      .mapToObj(i -> subject("s-%04d".formatted(i), "Subject " + i, List.of("alias" + i), Set.of(m1.id(), m2.id()), 1201 - i))
      .toList();

    store.writeWiki(w -> { w.replaceSubjects(profile, many, AT); return null; });

    assertThat(subjects()).isEqualTo(many);
    assertThat(jdbc.sql("SELECT COUNT(*) FROM wiki_subject_memories").query(Integer.class).single()).isEqualTo(2402);
    assertThat(search("alias1200")).containsExactly("s-1200");
  }

  @Test void pagesGlossaryCountsAndSignaturesReadOnlyWhatTheyName() {
    Memory m1 = fact("Kyiv is the capital"), m2 = fact("Lviv is in the west"), m3 = fact("Odesa is a port");
    Subject page = subject("s-page", "Ukraine", List.of(), Set.of(m1.id(), m2.id()), 3);
    Subject other = subject("s-other", "Poland", List.of(), Set.of(m3.id()), 2);
    Subject glossary = withState(subject("s-gloss", "Kyiv", List.of(), Set.of(m1.id()), 1), State.GLOSSARY, "s-page");
    Subject elsewhere = withState(subject("s-else", "Krakow", List.of(), Set.of(m3.id()), 1), State.GLOSSARY, "s-other");
    Subject hidden = withState(subject("s-hidden", "Odesa", List.of(), Set.of(m3.id()), 0.5), State.HIDDEN, null);
    store.writeWiki(w -> { w.replaceSubjects(profile, List.of(page, other, glossary, elsewhere, hidden), AT); return null; });

    assertThat(store.<List<Subject>>readWiki(w -> w.pages(profile))).containsExactly(page, other);
    assertThat(store.<Map<String, String>>readWiki(w -> w.pageSignatures(profile)))
      .containsExactly(Map.entry("s-page", "sig-s-page"), Map.entry("s-other", "sig-s-other"));
    assertThat(store.<Map<State, Integer>>readWiki(w -> w.stateCounts(profile)))
      .isEqualTo(Map.of(State.PAGE, 2, State.GLOSSARY, 2, State.HIDDEN, 1));
    assertThat(store.<List<Subject>>readWiki(w -> w.glossary(profile, "s-page"))).containsExactly(glossary);
  }

  @Test void articleHeadsAreTheNewestArticleOfEachSubjectWithoutItsEvidence() {
    Memory m1 = fact("Kyiv is the capital"), m2 = fact("Lviv is in the west");
    save(article("a1", "s1", m1), List.of());
    save(article("a2", "s2", m2), List.of());
    store.forgetMemory(profile, m2.id());

    Map<String, ArticleHead> heads = store.readWiki(w -> w.articleHeads(profile));

    assertThat(heads).isEqualTo(Map.of("s1", new ArticleHead("sig-s1", false, false, SERVED),
      "s2", new ArticleHead("sig-s2", true, false, SERVED)));
  }

  @Test void outlineRoundTrips() {
    Outline outline = new Outline(List.of(
        new Section("Places", List.of("s-ukraine"), List.of(new Section("Cities", List.of("s-kyiv"), List.of()))),
        new Section("Other topics", List.of("s-rust"), List.of())),
      Set.of("s-ukraine", "s-kyiv", "s-rust"), "model", SERVED, AT);
    Outline fallback = new Outline(List.of(new Section("Other", List.of("s-rust"), List.of())), Set.of("s-rust"), "fallback", null, AT);

    assertThat(outline()).isEmpty();
    store.writeWiki(w -> { w.saveOutline(profile, outline); return null; });
    assertThat(outline()).contains(outline);
    store.writeWiki(w -> { w.saveOutline(profile, fallback); return null; });
    assertThat(outline()).contains(fallback);
  }

  @Test void profileSampleIdsTakesEveryStrideThEligibleIdAndAtMostN() {
    List<String> all = new java.util.ArrayList<>();
    for (int i = 0; i < 10; i++) all.add(fact("Memory number " + i).id());
    fact("Skipped task note");
    store.insertMemory(profile, Memory.of(MemoryType.TASK, "A task", "s", null, "{}"));
    store.insertMemory(profile, Memory.of(MemoryType.FACT, "From outside", "s", null, HARVESTED));
    List<String> sorted = all.stream().sorted().toList();

    List<String> everything = store.readWiki(w -> w.profileSampleIds(profile, now(), 100));
    assertThat(everything).hasSize(11).isSorted().containsAll(sorted);
    List<String> three = store.readWiki(w -> w.profileSampleIds(profile, now(), 3));
    assertThat(three).hasSize(3).isSorted();
    assertThat(three).containsExactly(everything.get(0), everything.get(4), everything.get(8));
    List<String> none = store.readWiki(w -> w.profileSampleIds(profile, now(), 0));
    assertThat(none).isEmpty();
  }

  @Test void profileSampleIdsOfAnEmptyProfileIsEmpty() {
    List<String> none = store.readWiki(w -> w.profileSampleIds(profile, now(), 5));
    assertThat(none).isEmpty();
  }

  @Test void sampleMemoriesCarryTheOutsideSourceLabelAndOwnOnesNone() {
    Memory own = fact("Mine");
    Memory outside = store.insertMemory(profile, Memory.of(MemoryType.FACT, "From outside", "s", null, HARVESTED));
    Map<String, SampleMemory> found = store.readWiki(w -> w.sampleMemories(profile, List.of(own.id(), outside.id(), "missing")));
    assertThat(found).containsOnlyKeys(own.id(), outside.id());
    assertThat(found.get(own.id()).source()).isNull();
    assertThat(found.get(own.id()).content()).isEqualTo("Mine");
    assertThat(found.get(outside.id()).source())
      .isEqualTo(MemoryOrigins.parse(HARVESTED).orElseThrow().renderLabel());
    Map<String, SampleMemory> none = store.readWiki(w -> w.sampleMemories(profile, List.of()));
    assertThat(none).isEmpty();
  }

  @Test void createdAtReadsOnlyTheCreationTimeOfTheProfilesMemories() {
    Memory a = fact("Mine");
    Map<String, Instant> found = store.readWiki(w -> w.createdAt(profile, List.of(a.id(), "missing")));
    assertThat(found).containsOnlyKeys(a.id());
    assertThat(found.get(a.id())).isNotNull();
    Map<String, Instant> none = store.readWiki(w -> w.createdAt(profile, List.of()));
    assertThat(none).isEmpty();
  }
}
