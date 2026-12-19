package dev.alvo.pieria.cluster;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.api.response.DerivedSource;
import dev.alvo.pieria.api.response.MemoryOrigin;
import dev.alvo.pieria.cluster.ClusterRepository.Member;
import dev.alvo.pieria.domain.memory.IngestOrigin;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.memory.MemoryType;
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
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** A published synthesis records the outside sources it rests on, and hides once any of them is off. */
class ClusterProvenanceTests {

  private static final ServedBy SERVED = new ServedBy(Slot.BIG, SlotRole.PRIMARY, "fake", "fake-large");
  private static final String DOCUMENT_ID = "0123456789abcdef0123456789abcdef";
  private static final String DOCUMENT_SOURCE = "doc-0123456789abcdef";

  @TempDir
  Path temp;

  private HikariDataSource dataSource;
  private JdbcClient jdbc;
  private MemoryStore store;
  private String profile;

  @BeforeEach
  void setUp() {
    dataSource = new HikariDataSource();
    dataSource.setJdbcUrl("jdbc:sqlite:" + temp.resolve("provenance.db") + "?busy_timeout=10000&foreign_keys=on&transaction_mode=IMMEDIATE");
    dataSource.setMaximumPoolSize(4);
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    jdbc = JdbcClient.create(dataSource);
    ProxyFactory proxy = new ProxyFactory(new SqliteMemoryStore(jdbc));
    proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(dataSource), new AnnotationTransactionAttributeSource()));
    store = (MemoryStore) proxy.getProxy();
    profile = store.getOrCreateProfile("provenance").id();
    jdbc.sql("INSERT INTO harvest_sources(id,profile_id,harvester_id,config_json,mode,interval_seconds,status,next_run_at,created_at,synthesis) VALUES(?,?,?,?,?,?,?,?,?,?)")
      .params("jira-a", profile, "jira", "{}", "full", 3600, "active", "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z", 1).update();
    jdbc.sql("INSERT INTO documents(id,profile_id,source,title,trust,session_id,status,added_at) VALUES(?,?,?,?,?,?,?,?)")
      .params(DOCUMENT_ID, profile, "text", "t", "outside", "doc:" + DOCUMENT_ID, "ready", "2026-01-01T00:00:00Z").update();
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

  private Member fromDocument(String content) {
    return member(content, MemoryOrigins.withOrigin("{}", new IngestOrigin(DOCUMENT_SOURCE, "document", "notes.pdf", null)));
  }

  private Member member(String content, String payload) {
    return new Member("memory", store.insertMemory(profile, Memory.of(MemoryType.EVENT, content, "fixture", null, payload)).id());
  }

  private ClusterRepository.Cluster create(String title, Member... members) {
    return store.writeClusters(c -> c.create(profile, title, title + " scope", List.of(members), "test"));
  }

  /** Publishes one claim supported by every original and returns the synthesis memory id. */
  private String publish(ClusterRepository.Cluster group, List<Member> originals, String text) {
    var sources = originals.stream().map(member -> new ClusterRepository.Source(member.id(),
      jdbc.sql("SELECT id FROM assertion_revisions WHERE memory_id=?").param(member.id()).query(String.class).single())).toList();
    String fingerprint = store.readClusters(repo -> repo.fingerprint(profile, group.id()));
    store.writeClusters(repo -> repo.publish(profile, group.id(), group.revision(), fingerprint, text,
      List.of(new ClusterRepository.Claim(text, sources, sources)), "fake-large", "v1", "{}", "test", SERVED));
    return jdbc.sql("SELECT memory_id FROM cluster_syntheses WHERE cluster_id=? ORDER BY recorded_sequence DESC LIMIT 1")
      .param(group.id()).query(String.class).single();
  }

  private Integer ownInputs(String memoryId) {
    return jdbc.sql("SELECT own_inputs FROM derived_memories WHERE memory_id=?").param(memoryId).query(Integer.class).optional().orElse(null);
  }

  private List<String> sources(String memoryId) {
    return jdbc.sql("SELECT source_id FROM memory_sources WHERE memory_id=? ORDER BY source_id").param(memoryId).query(String.class).list();
  }

  private String payload(String memoryId) {
    return jdbc.sql("SELECT payload FROM memories WHERE id=?").param(memoryId).query(String.class).single();
  }

  private boolean visible(ClusterRepository.Cluster group, String memoryId) {
    var snapshot = store.temporalSnapshot(null, null);
    boolean synthesis = store.readClusters(repo -> repo.synthesis(profile, group.id(), snapshot)).isPresent();
    boolean recall = store.eligibleClusterMemory(profile, memoryId, snapshot, false);
    assertThat(recall).isEqualTo(synthesis);
    return synthesis;
  }

  private ClusterRepository.Cluster mixed(Member... extra) {
    return create("Mixed", extra);
  }

  private ClusterRepository.Synthesis synthesis(ClusterRepository.Cluster group) {
    return store.readClusters(repo -> repo.synthesis(profile, group.id(), store.temporalSnapshot(null, null))).orElseThrow();
  }

  @Test
  void theSynthesisReadCarriesTheSourcesItIsDerivedFrom() {
    Member a = own("own one"), b = own("own two"), j = fromJira("jira fact");
    var group = mixed(a, b, j);
    publish(group, List.of(a, b, j), "Own and Jira facts.");

    var read = synthesis(group);

    assertThat(read.derivedFrom()).containsExactly(new DerivedSource("jira-a", "jira", MemoryOrigin.UNTRUSTED));
    assertThat(new tools.jackson.databind.ObjectMapper().valueToTree(read).path("derivedFrom").get(0).path("sourceId").asString())
      .isEqualTo("jira-a");
  }

  @Test
  void anOwnOnlySynthesisReadIsDerivedFromNothing() {
    Member a = own("own one"), b = own("own two"), c = own("own three");
    var group = create("Own", a, b, c);
    publish(group, List.of(a, b, c), "Three own facts.");

    assertThat(synthesis(group).derivedFrom()).isEmpty();
  }

  @Test
  void aHiddenSynthesisIsNotFoundByIdWhileAVisibleOneIs() {
    Member a = own("own one"), b = own("own two"), j = fromJira("jira fact");
    String memory = publish(mixed(a, b, j), List.of(a, b, j), "Own and Jira facts.");
    var profiles = new dev.alvo.pieria.profile.ProfileService(store,
      new org.springframework.beans.factory.support.StaticListableBeanFactory()
        .getBeanProvider(dev.alvo.pieria.harvest.HarvestSourceService.class), null, null);

    assertThat(profiles.get("provenance", memory).id()).isEqualTo(memory);

    jdbc.sql("UPDATE harvest_sources SET synthesis=0 WHERE id='jira-a'").update();

    org.assertj.core.api.Assertions.assertThatThrownBy(() -> profiles.get("provenance", memory))
      .isInstanceOf(dev.alvo.pieria.domain.error.NotFoundException.class);
  }

  @Test
  void anOwnOnlySynthesisRecordsOwnInputsAndNoSources() {
    Member a = own("own one"), b = own("own two"), c = own("own three");
    String memory = publish(create("Own", a, b, c), List.of(a, b, c), "Three own facts.");

    assertThat(ownInputs(memory)).isEqualTo(1);
    assertThat(sources(memory)).isEmpty();
    assertThat(MemoryOrigins.derivedFrom(payload(memory))).isEmpty();
    assertThat(payload(memory)).doesNotContain("derivedFrom");
    assertThat(MemoryOrigins.label(payload(memory))).isEmpty();
  }

  @Test
  void aMixedSynthesisRecordsEverySource() {
    Member a = own("own one"), b = own("own two"), j = fromJira("jira fact"), d = fromDocument("document fact");
    String memory = publish(mixed(a, b, j, d), List.of(a, b, j, d), "Own, Jira and document facts.");

    assertThat(ownInputs(memory)).isEqualTo(1);
    assertThat(sources(memory)).containsExactly(DOCUMENT_SOURCE, "jira-a");
    assertThat(MemoryOrigins.derivedFrom(payload(memory))).containsExactly(
      new DerivedSource(DOCUMENT_SOURCE, "document", MemoryOrigin.UNTRUSTED),
      new DerivedSource("jira-a", "jira", MemoryOrigin.UNTRUSTED));
    assertThat(MemoryOrigins.label(payload(memory))).contains(
      "derived from: untrusted · document · " + DOCUMENT_SOURCE + ", untrusted · jira · jira-a");
  }

  @Test
  void anOutsideOnlySynthesisHasNoOwnInputs() {
    Member a = fromJira("jira one"), b = fromJira("jira two"), c = fromJira("jira three");
    String memory = publish(create("Jira", a, b, c), List.of(a, b, c), "Three Jira facts.");

    assertThat(ownInputs(memory)).isZero();
    assertThat(sources(memory)).containsExactly("jira-a");
  }

  @Test
  void parentProvenanceIncludesItsChildsSources() {
    Member a = own("child own one"), b = own("child own two"), j = fromJira("child jira");
    var child = create("Child", a, b, j);
    publish(child, List.of(a, b, j), "The child rests on Jira.");
    Member c = own("parent own one"), d = own("parent own two"), e = own("parent own three");
    var parent = create("Parent", new Member("cluster", child.id()), c, d, e);
    String memory = publish(parent, List.of(c, d, e), "The parent's own facts.");

    assertThat(ownInputs(memory)).isEqualTo(1);
    assertThat(sources(memory)).containsExactly("jira-a");
  }

  @Test
  void synthesisIsHiddenOnceAnySourceIsSwitchedOff() {
    Member a = own("own one"), b = own("own two"), j = fromJira("jira fact"), d = fromDocument("document fact");
    var group = mixed(a, b, j, d);
    String memory = publish(group, List.of(a, b, j, d), "Own, Jira and document facts.");
    assertThat(visible(group, memory)).isTrue();

    jdbc.sql("UPDATE harvest_sources SET synthesis = 0 WHERE id = 'jira-a'").update();
    assertThat(visible(group, memory)).isFalse();

    jdbc.sql("UPDATE harvest_sources SET synthesis = 1 WHERE id = 'jira-a'").update();
    assertThat(visible(group, memory)).isTrue();

    jdbc.sql("UPDATE documents SET synthesis = 0 WHERE id = ?").param(DOCUMENT_ID).update();
    assertThat(visible(group, memory)).isFalse();
  }

  @Test
  void aSynthesisWhoseSourceRowIsGoneIsHidden() {
    Member a = own("own one"), b = own("own two"), j = fromJira("jira fact");
    var group = mixed(a, b, j);
    String memory = publish(group, List.of(a, b, j), "Own and Jira facts.");

    jdbc.sql("DELETE FROM harvest_sources WHERE id = 'jira-a'").update();

    assertThat(visible(group, memory)).isFalse();
  }

  @Test
  void aParentIsHiddenWhenItsChildsSourceIsSwitchedOff() {
    Member a = own("child own one"), b = own("child own two"), j = fromJira("child jira");
    var child = create("Child", a, b, j);
    publish(child, List.of(a, b, j), "The child rests on Jira.");
    Member c = own("parent own one"), d = own("parent own two"), e = own("parent own three");
    var parent = create("Parent", new Member("cluster", child.id()), c, d, e);
    String memory = publish(parent, List.of(c, d, e), "The parent's own facts.");

    jdbc.sql("UPDATE harvest_sources SET synthesis = 0 WHERE id = 'jira-a'").update();

    assertThat(visible(parent, memory)).isFalse();
  }

  @Test
  void exportListsProvenance() {
    Member a = own("own one"), b = own("own two"), j = fromJira("jira fact");
    String memory = publish(mixed(a, b, j), List.of(a, b, j), "Own and Jira facts.");

    Map<String, Object> archive = store.readClusters(repo -> repo.exportProfile(profile));

    assertThat(archive.get("provenance")).isEqualTo(Map.of(
      "derivedMemories", List.of(Map.of("memoryId", memory, "ownInputs", 1)),
      "memorySources", List.of(Map.of("memoryId", memory, "sourceId", "jira-a"))));
  }

  @Test
  void deletingTheProfileRemovesProvenanceRows() {
    Member a = own("own one"), b = own("own two"), j = fromJira("jira fact");
    publish(mixed(a, b, j), List.of(a, b, j), "Own and Jira facts.");

    store.deleteProfile(profile);

    assertThat(jdbc.sql("SELECT COUNT(*) FROM derived_memories").query(Integer.class).single()).isZero();
    assertThat(jdbc.sql("SELECT COUNT(*) FROM memory_sources").query(Integer.class).single()).isZero();
  }
}
