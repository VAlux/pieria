package dev.alvo.pieria.wiki;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.api.request.RecallMode;
import dev.alvo.pieria.cluster.ClusterRepository;
import dev.alvo.pieria.cluster.ClusterRepository.Member;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.TraceProperties;
import dev.alvo.pieria.config.VerifyMode;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.domain.memory.IngestOrigin;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.retrieval.DeterministicQueryAnalyzer;
import dev.alvo.pieria.retrieval.RetrievalService;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.storage.NoOpCodeIndexStore;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import dev.alvo.pieria.tools.Tokens;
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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import static dev.alvo.pieria.wiki.WikiData.*;
import static org.assertj.core.api.Assertions.assertThat;

class ArticleEvidenceTests {
  private static final String HARVESTED = MemoryOrigins.withOrigin("{}", new IngestOrigin("jira-acme", "jira", "1", null));
  private static final ServedBy SERVED = new ServedBy(Slot.BIG, SlotRole.PRIMARY, "fake", "fake-large");
  private static final WikiProperties CFG = WikiProperties.DEFAULT;
  private static final List<LinkTarget> LINKS = List.of(new LinkTarget("s-other", "Other"));
  private static final List<LinkTarget> GLOSSARY = List.of(new LinkTarget("s-term", "Term"));

  @TempDir Path temp;
  HikariDataSource ds;
  JdbcClient jdbc;
  MemoryStore store;
  ArticleEvidence evidence;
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
    PieriaProperties.Retrieval retrieval = new PieriaProperties.Retrieval(true, 60, 3.0, 1.0, 1.0, 1.0, 0.5, 1.0, 2,
      20, 8, 10, 3000, 0.0, 0.0, 2, 20, 8, "heuristic", RecallMode.SYNTHESIZED, 0.60, 0.78,
      false, 0.4, true, 30, 400, 4000L, 1.0);
    PieriaProperties props = new PieriaProperties(null, null, null,
      new PieriaProperties.Ingestion(10000, 2, 4, VerifyMode.ALWAYS,
        1, 0, 0, false, 3, 3, 32, 5, false, 5000, true, 0.70), retrieval, null);
    RetrievalService retrievalService = new RetrievalService(store, new FakeModelGateway(), new DeterministicQueryAnalyzer(),
      new NoOpCodeIndexStore(), EffectiveConfigResolver.withoutOverrides(props), TraceProperties.defaults());
    evidence = new ArticleEvidence(store, retrievalService);
    profile = store.getOrCreateProfile("wiki").id();
  }

  @AfterEach void close() { ds.close(); }

  private Memory put(String profileId, MemoryType type, String content, String topicKey, String payload) {
    return store.insertMemory(profileId, Memory.of(type, content, "s", topicKey, payload));
  }

  private Memory fact(String content) { return put(profile, MemoryType.FACT, content, null, "{}"); }

  private Memory stated(String content, String statedAt) {
    return put(profile, MemoryType.FACT, content, null, "{\"stated_at\":\"" + statedAt + "\"}");
  }

  private Memory keyed(String content, String from) {
    return store.store(profile, Memory.of(MemoryType.FACT, content, "s", "capital", "{}")
      .withValidity(Instant.parse(from), null, content)).stored();
  }

  private static Subject subject(String title, Set<String> members, List<String> clusterIds) {
    return new Subject("s-subject", Kind.ENTITY, title, title, List.of(), "concept", List.of("e-1"), clusterIds, List.of(),
      members, members.size(), 1.0, 1, 0.0, State.PAGE, null, "sig");
  }

  private ArticleInput gather(Subject subject, WikiProperties cfg) {
    return evidence.gather(profile, "wiki", subject, LINKS, GLOSSARY, cfg);
  }

  private static List<String> ids(ArticleInput input) {
    return input.evidence().stream().map(EvidenceItem::memoryId).toList();
  }

  private static List<String> origins(ArticleInput input) {
    return input.evidence().stream().map(EvidenceItem::origin).toList();
  }

  private static List<String> refs(int n) {
    return IntStream.rangeClosed(1, n).mapToObj(i -> "E" + i).toList();
  }

  @Test void directMembersComeFirstNewestStatedFirst() {
    Memory m1 = stated("Zebras graze in January", "2026-01-10T00:00:00Z");
    Memory m2 = stated("Zebras migrate in March", "2026-03-10T00:00:00Z");

    ArticleInput input = gather(subject("Savanna", Set.of(m1.id(), m2.id()), List.of()), CFG);

    assertThat(ids(input)).containsExactly(m2.id(), m1.id());
    assertThat(input.evidence()).extracting(EvidenceItem::ref).containsExactly("E1", "E2");
    assertThat(origins(input)).containsExactly("direct", "direct");
    assertThat(input.evidence().getFirst().content()).isEqualTo("Zebras migrate in March");
    assertThat(input.evidence().getFirst().type()).isEqualTo("fact");
    assertThat(input.evidence().getFirst().validity()).isNotEmpty();
    assertThat(input.subject().title()).isEqualTo("Savanna");
    assertThat(input.links()).isEqualTo(LINKS);
    assertThat(input.glossary()).isEqualTo(GLOSSARY);
    assertThat(input.outputTokens()).isEqualTo(CFG.outputTokens());
  }

  @Test void recallAddsRelatedMemoriesNotAlreadyPresent() {
    Memory member = fact("Kubernetes runs the production cluster");
    Memory related = fact("We deploy with Kubernetes on Fridays");
    Memory unrelated = fact("Lunch is served at noon");

    ArticleInput input = gather(subject("Kubernetes", Set.of(member.id()), List.of()), CFG);

    assertThat(ids(input)).containsExactly(member.id(), related.id()).doesNotContain(unrelated.id());
    assertThat(origins(input)).containsExactly("direct", "recall");
    assertThat(input.evidence()).extracting(EvidenceItem::ref).containsExactly("E1", "E2");
  }

  private void source(String id, int synthesis) {
    jdbc.sql("INSERT INTO harvest_sources(id,profile_id,harvester_id,config_json,mode,interval_seconds,status,next_run_at,created_at,synthesis) VALUES(?,?,?,?,?,?,?,?,?,?)")
      .params(id, profile, "jira", "{}", "poll", 3600, "idle", "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z", synthesis).update();
  }

  private static final String JIRA_A = MemoryOrigins.withOrigin("{}", new IngestOrigin("jira-a", "jira", "ACME-1", null));

  @Test void evidenceIncludesSwitchedOnSourcesAndCarriesTheirLabel() {
    source("jira-a", 1);
    Memory own1 = fact("Kubernetes runs the production cluster");
    Memory own2 = fact("Kubernetes upgrades happen monthly");
    Memory outside = put(profile, MemoryType.FACT, "Kubernetes ticket was closed", null, JIRA_A);

    ArticleInput input = gather(subject("Kubernetes", Set.of(own1.id()), List.of()), CFG);

    assertThat(ids(input)).containsExactlyInAnyOrder(own1.id(), own2.id(), outside.id());
    assertThat(input.evidence()).filteredOn(e -> e.memoryId().equals(outside.id()))
      .singleElement().satisfies(e -> assertThat(e.source().sourceId()).isEqualTo("jira-a"));
    assertThat(input.evidence()).filteredOn(e -> !e.memoryId().equals(outside.id()))
      .allSatisfy(e -> assertThat(e.source()).isNull());
  }

  @Test void aPastValueFromAnOutsideSourceKeepsItsLabel() {
    source("jira-a", 1);
    Memory old = store.store(profile, Memory.of(MemoryType.FACT, "The capital moved to Lviv", "s", "source:jira-a:capital", JIRA_A)
      .withValidity(Instant.parse("2026-03-01T00:00:00Z"), null, "Lviv")).stored();
    Memory now = store.store(profile, Memory.of(MemoryType.FACT, "The capital moved to Kyiv", "s", "source:jira-a:capital", JIRA_A)
      .withValidity(Instant.parse("2026-04-01T00:00:00Z"), null, "Kyiv")).stored();

    ArticleInput input = gather(subject("Capital", Set.of(now.id()), List.of()), CFG);

    assertThat(ids(input)).containsExactly(now.id(), old.id());
    assertThat(origins(input)).containsExactly("direct", "past");
    assertThat(input.evidence()).allSatisfy(e -> assertThat(e.source()).isNotNull()
      .extracting(dev.alvo.pieria.api.response.MemoryOrigin::sourceId).isEqualTo("jira-a"));
    assertThat(WikiPrompts.article(input))
      .contains("\"origin\":\"past\",\"source\":\"untrusted · jira · ACME-1\",\"content\":\"The capital moved to Lviv\"");
  }

  @Test void evidenceExcludesSwitchedOffSources() {
    source("jira-a", 0);
    Memory own1 = fact("Kubernetes runs the production cluster");
    Memory own2 = fact("Kubernetes upgrades happen monthly");
    Memory outside = put(profile, MemoryType.FACT, "Kubernetes ticket was closed", null, JIRA_A);

    ArticleInput input = gather(subject("Kubernetes", Set.of(own1.id()), List.of()), CFG);

    assertThat(ids(input)).containsExactlyInAnyOrder(own1.id(), own2.id()).doesNotContain(outside.id());
  }

  @Test void recallNeverAddsTraceHarvestedTaskOrChildProfileMemories() {
    String child = store.createProfile("child", profile).id();
    Memory member = fact("Kubernetes runs the production cluster");
    Memory own = fact("Kubernetes upgrades happen monthly");
    Memory trace = put(profile, MemoryType.EVENT, "ran kubernetes rollout", null, "{\"source\":\"trace\"}");
    Memory harvested = put(profile, MemoryType.FACT, "Kubernetes ticket was closed", null, HARVESTED);
    Memory task = put(profile, MemoryType.TASK, "upgrade Kubernetes nodes", null, "{}");
    Memory summary = put(profile, MemoryType.FACT, "Kubernetes client wrapper", "code:summary:k8s", "{}");
    Memory childMemory = put(child, MemoryType.FACT, "Kubernetes in the child profile", null, "{}");

    ArticleInput input = gather(subject("Kubernetes", Set.of(member.id()), List.of()), CFG);

    assertThat(ids(input)).containsExactly(member.id(), own.id())
      .doesNotContain(trace.id(), harvested.id(), task.id(), summary.id(), childMemory.id());
  }

  @Test void pastValuesAreAddedAtMostTwoPerFactGroup() {
    Memory v0 = keyed("The capital moved to Kharkiv", "2026-01-01T00:00:00Z");
    Memory v1 = keyed("The capital moved to Poltava", "2026-02-01T00:00:00Z");
    Memory v2 = keyed("The capital moved to Lviv", "2026-03-01T00:00:00Z");
    Memory v3 = keyed("The capital moved to Kyiv", "2026-04-01T00:00:00Z");

    ArticleInput input = gather(subject("Capital", Set.of(v3.id()), List.of()), CFG);

    assertThat(ids(input)).containsExactly(v3.id(), v2.id(), v1.id()).doesNotContain(v0.id());
    assertThat(origins(input)).containsExactly("direct", "past", "past");
    assertThat(input.evidence()).extracting(EvidenceItem::ref).containsExactly("E1", "E2", "E3");
    assertThat(input.evidence().get(1).validity()).isNotEmpty()
      .allSatisfy(v -> assertThat(v.validTo()).isEqualTo(Instant.parse("2026-04-01T00:00:00Z")));
  }

  @Test void forgottenMemoriesAppearInNoEvidencePath() {
    Memory v0 = keyed("The capital moved to Kharkiv", "2026-01-01T00:00:00Z");
    Memory v1 = keyed("The capital moved to Poltava", "2026-02-01T00:00:00Z");
    Memory v2 = keyed("The capital moved to Kyiv", "2026-03-01T00:00:00Z");
    Memory kept = fact("The capital hosts the parliament");
    Memory goneMember = fact("The capital has a metro");
    Memory goneRecall = fact("The capital floods in spring");
    store.forgetMemory(profile, goneMember.id());
    store.forgetMemory(profile, goneRecall.id());
    store.forgetMemory(profile, v1.id());

    ArticleInput input = gather(subject("Capital", Set.of(v2.id(), goneMember.id()), List.of()), CFG);

    assertThat(ids(input)).contains(v2.id(), kept.id(), v0.id())
      .doesNotContain(goneMember.id(), goneRecall.id(), v1.id());
    assertThat(input.evidence()).extracting(EvidenceItem::ref).containsExactlyElementsOf(refs(input.evidence().size()));
  }

  @Test void thePromptCarriesEachItemsContentAndValidityDatesButNoProvenance() {
    Memory v1 = keyed("The capital moved to Lviv", "2026-03-01T00:00:00Z");
    Memory v2 = keyed("The capital moved to Kyiv", "2026-04-01T00:00:00Z");

    ArticleInput input = gather(subject("Capital", Set.of(v2.id()), List.of()), CFG);
    String prompt = WikiPrompts.article(input);

    assertThat(prompt).contains("\"ref\":\"E2\",\"type\":\"fact\",\"origin\":\"past\",\"content\":\"The capital moved to Lviv\"")
      .contains("\"validFrom\":\"2026-03-01T00:00:00Z\",\"validTo\":\"2026-04-01T00:00:00Z\"")
      .doesNotContain(v1.id()).doesNotContain(v2.id())
      .doesNotContain("assertionId").doesNotContain("revisionId").doesNotContain("sourcePayload")
      .doesNotContain("factGroup").doesNotContain("sourceOccurrence").doesNotContain("recordedFrom");
  }

  @Test void itemsAreDroppedFromTheEndToFitTheInputBudget() {
    WikiProperties tight = new WikiProperties(true, 5, 200, 20, 1000, 3000, 300, 0.2, 30, 300, 40, 30);
    List<Memory> members = new ArrayList<>();
    for (int i = 0; i < 40; i++) {
      String day = Instant.parse("2026-01-01T00:00:00Z").plusSeconds(86_400L * i).toString();
      members.add(stated("Glacier note " + i + " " + "ice ".repeat(60), day));
    }
    Set<String> ids = new HashSet<>();
    members.forEach(m -> ids.add(m.id()));

    ArticleInput input = gather(subject("Glacier", ids, List.of()), tight);

    assertThat(Tokens.estimate(WikiPrompts.article(input))).isLessThanOrEqualTo(1000);
    assertThat(input.evidence()).isNotEmpty().hasSizeLessThan(40);
    assertThat(input.evidence()).extracting(EvidenceItem::ref).containsExactlyElementsOf(refs(input.evidence().size()));
    // The newest are kept; the oldest were dropped from the end.
    assertThat(input.evidence().getFirst().memoryId()).isEqualTo(members.getLast().id());
    assertThat(ids(input)).doesNotContain(members.getFirst().id());
  }

  @Test void clusterClaimsCiteOnlyRefsPresentInEvidence() {
    WikiProperties tight = new WikiProperties(true, 5, 200, 20, 1000, 3000, 300, 0.2, 30, 300, 40, 30);
    Memory m1 = stated("Storage uses one writer", "2026-03-02T00:00:00Z");
    Memory m2 = stated("Storage keeps a write-ahead log", "2026-03-01T00:00:00Z");
    Memory m9 = stated("Storage history " + "detail ".repeat(800), "2026-01-01T00:00:00Z");
    var cluster = store.writeClusters(r -> r.create(profile, "Storage", "storage scope",
      List.of(new Member("memory", m1.id()), new Member("memory", m2.id()), new Member("memory", m9.id())), "test"));
    String fingerprint = store.readClusters(r -> r.fingerprint(profile, cluster.id()));
    var kept = List.of(source(m1), source(m2));
    var dropped = List.of(source(m1), source(m9));
    store.writeClusters(r -> r.publish(profile, cluster.id(), cluster.revision(), fingerprint, "Storage notes",
      List.of(new ClusterRepository.Claim("One writer with a log", kept, kept),
        new ClusterRepository.Claim("History of the writer", dropped, dropped)), "fake-large", "v1", "{}", "test", SERVED));

    ArticleInput input = gather(subject("Storage", Set.of(m1.id(), m2.id(), m9.id()), List.of(cluster.id())), tight);

    assertThat(ids(input)).containsExactly(m1.id(), m2.id());
    assertThat(input.claims()).containsExactly(new ClusterClaim("One writer with a log", List.of("E1", "E2")));
  }

  private ClusterRepository.Source source(Memory m) {
    return new ClusterRepository.Source(m.id(),
      jdbc.sql("SELECT id FROM assertion_revisions WHERE memory_id=?").param(m.id()).query(String.class).single());
  }
}
