package dev.alvo.pieria.cluster;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.cluster.ClusterRepository.Member;
import dev.alvo.pieria.domain.memory.IngestOrigin;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.model.ModelGateway;
import dev.alvo.pieria.model.usage.InferenceUsageSink;
import dev.alvo.pieria.retrieval.model.RecallCandidate;
import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.provenance.ClusterSourceSwitch;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Flipping or removing a source reaches the clusters built from it. */
class SourceSwitchTests {

  private static final ServedBy SERVED = new ServedBy(Slot.BIG, SlotRole.PRIMARY, "fake", "fake-large");

  @TempDir
  Path temp;

  private HikariDataSource dataSource;
  private JdbcClient jdbc;
  private MemoryStore store;
  private ClusterSourceSwitch listener;
  private String profile;

  @BeforeEach
  void setUp() {
    dataSource = new HikariDataSource();
    dataSource.setJdbcUrl("jdbc:sqlite:" + temp.resolve("switch.db") + "?busy_timeout=10000&foreign_keys=on&transaction_mode=IMMEDIATE");
    dataSource.setMaximumPoolSize(4);
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    jdbc = JdbcClient.create(dataSource);
    ProxyFactory proxy = new ProxyFactory(new SqliteMemoryStore(jdbc));
    proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(dataSource), new AnnotationTransactionAttributeSource()));
    store = (MemoryStore) proxy.getProxy();
    listener = new ClusterSourceSwitch(store);
    profile = store.getOrCreateProfile("switch").id();
    jdbc.sql("INSERT INTO harvest_sources(id,profile_id,harvester_id,config_json,mode,interval_seconds,status,next_run_at,created_at,synthesis) VALUES(?,?,?,?,?,?,?,?,?,?)")
      .params("jira-a", profile, "jira", "{}", "full", 3600, "active", "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z", 0).update();
  }

  @AfterEach
  void tearDown() {
    dataSource.close();
  }

  private Member own(String content) {
    return member(content, "{}");
  }

  private Member fromJira(String content) {
    return member(content, MemoryOrigins.withOrigin("{}", new IngestOrigin("jira-a", "jira", "ACME-1", null)));
  }

  private Member member(String content, String payload) {
    return new Member("memory", store.insertMemory(profile, Memory.of(MemoryType.EVENT, content, "fixture", null, payload)).id());
  }

  private void setSwitch(boolean on) {
    jdbc.sql("UPDATE harvest_sources SET synthesis=? WHERE id='jira-a'").param(on ? 1 : 0).update();
  }

  private List<String> dirty() {
    return jdbc.sql("SELECT cluster_id FROM cluster_dirty WHERE profile_id=?").param(profile).query(String.class).list();
  }

  /** A cluster over two own and two Jira memories, published while the source is on. */
  private ClusterRepository.Cluster publishedMixed() {
    setSwitch(true);
    List<Member> originals = List.of(own("own one"), own("own two"), fromJira("jira one"), fromJira("jira two"));
    var group = store.writeClusters(c -> c.create(profile, "Mixed", "mixed scope", originals, "test"));
    var sources = originals.stream().map(member -> new ClusterRepository.Source(member.id(),
      jdbc.sql("SELECT id FROM assertion_revisions WHERE memory_id=?").param(member.id()).query(String.class).single())).toList();
    String fingerprint = store.readClusters(repo -> repo.fingerprint(profile, group.id()));
    store.writeClusters(repo -> repo.publish(profile, group.id(), group.revision(), fingerprint, "Mixed facts.",
      List.of(new ClusterRepository.Claim("Mixed facts.", sources, sources)), "fake-large", "v1", "{}", "test", SERVED));
    jdbc.sql("DELETE FROM cluster_dirty").update();
    return group;
  }

  private boolean visible(ClusterRepository.Cluster group) {
    var snapshot = store.temporalSnapshot(null, null);
    return store.readClusters(repo -> repo.synthesis(profile, group.id(), snapshot)).isPresent();
  }

  @Test
  void switchingOnQueuesTheSourcesMemoriesForDiscovery() {
    List<Member> jira = List.of(fromJira("one"), fromJira("two"), fromJira("three"));
    own("mine");
    var snapshot = store.temporalSnapshot(null, null);
    long before = jdbc.sql("SELECT COALESCE(MAX(id),0) FROM cluster_discovery_changes").query(Long.class).single();
    List<String> none = store.readClusters(repo -> repo.discoverySeeds(profile, null, 10, snapshot, before, before + 1000));
    assertThat(none).isEmpty();

    setSwitch(true);
    listener.switched(profile, "jira-a", true);
    listener.switched(profile, "jira-a", true);

    List<String> seeds = store.readClusters(repo -> repo.discoverySeeds(profile, null, 10, snapshot, before, before + 1000));
    assertThat(seeds).containsExactlyInAnyOrderElementsOf(jira.stream().map(Member::id).toList());
  }

  @Test
  void switchingOffDirtiesEveryClusterHoldingTheSource() {
    var group = publishedMixed();
    assertThat(visible(group)).isTrue();

    setSwitch(false);
    listener.switched(profile, "jira-a", false);

    assertThat(dirty()).containsExactly(group.id());
    assertThat(visible(group)).isFalse();
  }

  private final AtomicInteger syntheses = new AtomicInteger();

  /** A model that would publish anything, counting every synthesis it is asked for. */
  private ModelGateway countingModel() {
    return new ModelGateway() {
      @Override public float[] embed(String text) { return new float[] {1, 0, 0}; }
      @Override public String synthesizeRecall(String query, List<RecallCandidate> candidates) { return ""; }
      @Override public boolean validateClusterGroup(String title, String scope, List<ClusterRepository.Evidence> originals) { return true; }
      @Override public boolean validateClusterClaim(String claim, List<ClusterRepository.Evidence> originals) { return true; }
      @Override public boolean validateClusterCoverage(ClusterRepository.Evidence original, String claim) { return true; }
      @Override public ClusterModelInput.Draft synthesizeCluster(ClusterModelInput input) {
        syntheses.incrementAndGet();
        InferenceUsageSink.current().recordServed(SERVED);
        var ids = input.evidence().stream().map(ClusterRepository.Evidence::memoryId).toList();
        return new ClusterModelInput.Draft("summary", List.of(new ClusterModelInput.DraftClaim("Facts.", ids, ids)));
      }
    };
  }

  /** Runs one worker slice of a sleep-triggered run and returns the run as it ended. */
  private ClusterRepository.Run sleepRun() {
    var run = store.writeClusters(repo -> repo.startRun(profile, "sleep"));
    new ClusterWorker(store, new ClusterGenerationService(store, countingModel())).tick();
    return store.readClusters(repo -> repo.run(profile, run.id())).orElseThrow();
  }

  private long discoveryWatermark() {
    return jdbc.sql("SELECT COALESCE(MAX(last_event_id),-1) FROM cluster_discovery_state WHERE profile_id=?")
      .param(profile).query(Long.class).single();
  }

  private List<String> workStatuses(String runId) {
    return jdbc.sql("SELECT status FROM cluster_work_items WHERE run_id=? AND stage='regenerate'")
      .param(runId).query(String.class).list();
  }

  @Test
  void aClusterLeftWithTooFewEligibleOriginalsGoesDormantAndTheRunCompletes() {
    var group = publishedMixed();
    setSwitch(false);
    listener.switched(profile, "jira-a", false);

    var run = sleepRun();

    assertThat(run.state()).isEqualTo("completed");
    assertThat(discoveryWatermark()).isEqualTo(run.eventThrough());
    assertThat(workStatuses(run.id())).containsExactly("dormant");
    assertThat(syntheses).hasValue(0);
    assertThat(dirty()).isEmpty();
    assertThat(visible(group)).isFalse();

    setSwitch(true);
    listener.switched(profile, "jira-a", true);

    assertThat(dirty()).containsExactly(group.id());
    assertThat(visible(group)).isTrue();
  }

  @Test
  void aParentWhoseChildSynthesisIsHiddenGoesDormantAndTheRunCompletes() {
    var child = publishedMixed();
    List<Member> more = List.of(own("own three"), own("own four"), own("own five"));
    List<Member> parentMembers = new ArrayList<>(more);
    parentMembers.add(new Member("cluster", child.id()));
    var parent = store.writeClusters(c -> c.create(profile, "Parent", "parent scope", parentMembers, "test"));
    List<String> originals = new ArrayList<>(store.readClusters(repo -> repo.evidence(profile, parent.id(), null))
      .stream().map(ClusterRepository.Evidence::memoryId).toList());
    var sources = originals.stream().map(id -> new ClusterRepository.Source(id,
      jdbc.sql("SELECT id FROM assertion_revisions WHERE memory_id=?").param(id).query(String.class).single())).toList();
    String fingerprint = store.readClusters(repo -> repo.fingerprint(profile, parent.id()));
    store.writeClusters(repo -> repo.publish(profile, parent.id(), parent.revision(), fingerprint, "Parent facts.",
      List.of(new ClusterRepository.Claim("Parent facts.", sources, sources)), "fake-large", "v1", "{}", "test", SERVED));
    jdbc.sql("DELETE FROM cluster_dirty").update();
    setSwitch(false);
    listener.switched(profile, "jira-a", false);
    assertThat(dirty()).containsExactlyInAnyOrder(child.id(), parent.id());

    var run = sleepRun();

    assertThat(run.state()).isEqualTo("completed");
    assertThat(discoveryWatermark()).isEqualTo(run.eventThrough());
    assertThat(workStatuses(run.id())).containsExactly("dormant", "dormant");
    assertThat(syntheses).hasValue(0);
    assertThat(dirty()).isEmpty();
  }

  @Test
  void switchingBackOnRestoresTheSameSynthesisWithoutRediscovery() {
    var group = publishedMixed();
    setSwitch(false);
    listener.switched(profile, "jira-a", false);
    int revision = jdbc.sql("SELECT current_revision FROM clusters WHERE id=?").param(group.id()).query(Integer.class).single();

    setSwitch(true);
    listener.switched(profile, "jira-a", true);

    assertThat(visible(group)).isTrue();
    assertThat(jdbc.sql("SELECT current_revision FROM clusters WHERE id=?").param(group.id()).query(Integer.class).single())
      .isEqualTo(revision);
  }

  @Test
  void removingASourceKeepingItsMemoriesActsAsSwitchingItOff() {
    var group = publishedMixed();

    jdbc.sql("DELETE FROM harvest_sources WHERE id='jira-a'").update();
    listener.switched(profile, "jira-a", false);

    assertThat(dirty()).containsExactly(group.id());
    assertThat(visible(group)).isFalse();
    assertThat(jdbc.sql("SELECT COUNT(*) FROM memories WHERE origin_source_id='jira-a' AND forgotten=0")
      .query(Integer.class).single()).isEqualTo(2);
  }
}
