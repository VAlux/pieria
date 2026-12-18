package dev.alvo.pieria.harvest;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.cluster.ClusterRepository;
import dev.alvo.pieria.cluster.ClusterRepository.Member;
import dev.alvo.pieria.domain.graph.Entity;
import dev.alvo.pieria.domain.graph.GraphFragment;
import dev.alvo.pieria.domain.memory.IngestOrigin;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Only the person's own memories and those of switched-on outside sources feed clusters and the wiki. */
class SynthesisEligibilityTests {

  @TempDir
  Path temp;

  private HikariDataSource dataSource;
  private JdbcClient jdbc;
  private MemoryStore store;
  private String profile;

  @BeforeEach
  void setUp() {
    dataSource = new HikariDataSource();
    dataSource.setJdbcUrl("jdbc:sqlite:" + temp.resolve("eligibility.db") + "?busy_timeout=10000&foreign_keys=on&transaction_mode=IMMEDIATE");
    dataSource.setMaximumPoolSize(4);
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    jdbc = JdbcClient.create(dataSource);
    ProxyFactory proxy = new ProxyFactory(new SqliteMemoryStore(jdbc));
    proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(dataSource), new AnnotationTransactionAttributeSource()));
    store = (MemoryStore) proxy.getProxy();
    profile = store.getOrCreateProfile("isolation").id();
    source("jira-acme", false);
  }

  private void source(String id, boolean synthesis) {
    jdbc.sql("INSERT INTO harvest_sources(id,profile_id,harvester_id,config_json,mode,interval_seconds,status,next_run_at,created_at,synthesis) VALUES(?,?,?,?,?,?,?,?,?,?)")
      .params(id, profile, "jira", "{}", "full", 3600, "active", "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z", synthesis ? 1 : 0).update();
  }

  private static String stamped(String sourceId) {
    return MemoryOrigins.withOrigin("{}", new IngestOrigin(sourceId, "jira", "1", null));
  }

  @AfterEach
  void tearDown() {
    dataSource.close();
  }

  private Memory insert(String content, String key, String payload) {
    return store.insertMemory(profile, Memory.of(MemoryType.EVENT, content, "fixture", key, payload));
  }

  private static GraphFragment graph(String subject) {
    return new GraphFragment(List.of(Entity.of("tool", subject, null), Entity.of("concept", "sessions", null)),
      List.of(new GraphFragment.EdgeTriple(subject, "tool", "powers", "sessions", "concept")));
  }

  private Memory insertWithGraph(String content, String subject, String payload) {
    return store.store(profile, Memory.of(MemoryType.EVENT, content, "fixture", null, payload), graph(subject)).stored();
  }

  private TemporalSnapshot now() {
    return store.temporalSnapshot(null, null);
  }

  private List<ClusterRepository.Topic> topics() {
    return store.readClusters(repo -> repo.topics(profile, null, 10, now()));
  }

  private List<ClusterRepository.Topic> entityTopics() {
    return store.readClusters(repo -> repo.entityTopics(profile, null, 10, now()));
  }

  @Test
  void clusterTopicsIgnoreASwitchedOffSource() {
    for (int i = 0; i < 3; i++) {
      insert("harvested " + i, "source:jira-acme:key", stamped("jira-acme"));
    }

    assertThat(topics()).isEmpty();
  }

  @Test
  void clusterEntityTopicsIgnoreASwitchedOffSource() {
    for (int i = 0; i < 3; i++) {
      insertWithGraph("harvested " + i, "kafka", stamped("jira-acme"));
    }

    assertThat(entityTopics()).isEmpty();
  }

  @Test
  void entityTopicMembersExcludeHarvestedMemories() {
    for (int i = 0; i < 3; i++) {
      insertWithGraph("own " + i, "redis", "{}");
    }
    Memory harvested = insertWithGraph("harvested", "redis", stamped("jira-acme"));

    assertThat(entityTopics()).isNotEmpty().allSatisfy(topic ->
      assertThat(topic.members()).extracting(Member::id).doesNotContain(harvested.id()));
  }

  @Test
  void clusterSeedsIgnoreASwitchedOffSource() {
    Memory own = insert("own", null, "{}");
    insert("harvested", null, stamped("jira-acme"));

    assertThat(store.<List<String>>readClusters(repo -> repo.discoverySeeds(profile, null, 10, now(), -1, -1)))
      .containsExactly(own.id());
  }

  @Test
  void aSwitchedOffMemoryCannotBeAddedToACluster() {
    Member own = new Member("memory", insert("own", null, "{}").id());
    Member harvested = new Member("memory", insert("harvested", null, stamped("jira-acme")).id());

    assertThatThrownBy(() -> store.writeClusters(repo -> repo.create(profile, "T", "scope", List.of(own, harvested), "test")))
      .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void ownMemoriesStillReachClusters() {
    Member first = new Member("memory", insert("own one", "k.shared", "{}").id());
    Member second = new Member("memory", insert("own two", "k.shared", "{}").id());
    insert("own three", "k.shared", "{}");

    assertThat(topics()).hasSize(1);
    ClusterRepository.Cluster created = store.writeClusters(repo -> repo.create(profile, "T", "scope", List.of(first, second), "test"));
    assertThat(created).isNotNull();
  }

  @Test
  void clusterTopicsIncludeASwitchedOnSource() {
    source("jira-on", true);
    List<String> ids = new java.util.ArrayList<>();
    for (int i = 0; i < 3; i++) {
      ids.add(insert("harvested " + i, "source:jira-on:key", stamped("jira-on")).id());
    }

    assertThat(topics()).hasSize(1);
    assertThat(topics().getFirst().members()).extracting(Member::id).containsExactlyInAnyOrderElementsOf(ids);
  }

  @Test
  void entityTopicsIncludeASwitchedOnSource() {
    source("jira-on", true);
    for (int i = 0; i < 3; i++) {
      insertWithGraph("harvested " + i, "kafka", stamped("jira-on"));
    }

    assertThat(entityTopics()).extracting(ClusterRepository.Topic::title).contains("kafka");
  }

  @Test
  void aSwitchedOnMemoryCanJoinACluster() {
    source("jira-on", true);
    Member own = new Member("memory", insert("own", null, "{}").id());
    Member harvested = new Member("memory", insert("harvested", null, stamped("jira-on")).id());

    ClusterRepository.Cluster created = store.writeClusters(repo -> repo.create(profile, "T", "scope", List.of(own, harvested), "test"));
    assertThat(created).isNotNull();
  }

  @Test
  void discoverySeedsIncludeASwitchedOnSource() {
    source("jira-on", true);
    Memory own = insert("own", null, "{}");
    Memory harvested = insert("harvested", null, stamped("jira-on"));

    assertThat(store.<List<String>>readClusters(repo -> repo.discoverySeeds(profile, null, 10, now(), -1, -1)))
      .containsExactlyInAnyOrder(own.id(), harvested.id());
  }

  @Test
  void aMemoryWhoseSourceRowIsGoneIsNotEligible() {
    for (int i = 0; i < 3; i++) {
      insert("orphan " + i, "source:jira-gone:key", stamped("jira-gone"));
    }
    Memory own = insert("own", null, "{}");

    assertThat(topics()).isEmpty();
    assertThat(store.<List<String>>readClusters(repo -> repo.discoverySeeds(profile, null, 10, now(), -1, -1)))
      .containsExactly(own.id());
  }

  @Test
  void wikiEntityStatsIncludeASwitchedOnSourceOnly() {
    source("jira-on", true);
    for (int i = 0; i < 3; i++) {
      insertWithGraph("on " + i, "kafka", stamped("jira-on"));
      insertWithGraph("off " + i, "rabbit", stamped("jira-acme"));
    }

    var names = store.readWiki(w -> w.entityStats(profile, now())).stream().map(e -> e.name().toLowerCase()).toList();
    assertThat(names).contains("kafka").doesNotContain("rabbit");
  }

  @Test
  void anOutsideDocumentIsEligibleByDefault() {
    String documentId = "abcdef0123456789abcdef0123456789";
    jdbc.sql("INSERT INTO documents(id,profile_id,source,title,trust,session_id,status,added_at) VALUES(?,?,?,?,?,?,?,?)")
      .params(documentId, profile, "text", "t", "outside", "doc:" + documentId, "ready", "2026-01-01T00:00:00Z").update();
    for (int i = 0; i < 3; i++) {
      insert("doc " + i, "source:doc:key", stamped("doc-" + documentId.substring(0, 16)));
    }

    assertThat(topics()).hasSize(1);
  }
}
