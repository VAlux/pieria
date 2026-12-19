package dev.alvo.pieria.cluster;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.domain.memory.IngestOrigin;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Discovery's neighbour search must neither admit harvested memories nor be crowded out by them. */
class ClusterDiscoveryIsolationTests {

  private static final String STAMPED = MemoryOrigins.withOrigin("{}", new IngestOrigin("jira-acme", "jira", "1", null));
  private static final String SENTENCE = "the storage writer serializes commits with a queue ";

  @TempDir
  Path temp;

  private HikariDataSource dataSource;
  private MemoryStore store;
  private String profile;

  @BeforeEach
  void setUp() {
    dataSource = new HikariDataSource();
    dataSource.setJdbcUrl("jdbc:sqlite:" + temp.resolve("discovery.db"));
    Flyway.configure().dataSource(dataSource).load().migrate();
    store = new SqliteMemoryStore(JdbcClient.create(dataSource));
    profile = store.getOrCreateProfile("discovery").id();
  }

  @AfterEach
  void tearDown() {
    dataSource.close();
  }

  private Memory insert(String content, String payload) {
    return store.insertMemory(profile, Memory.of(MemoryType.EVENT, content, "fixture", null, payload));
  }

  private void source(String id, int synthesis) {
    JdbcClient.create(dataSource).sql("INSERT INTO harvest_sources(id,profile_id,harvester_id,config_json,mode,"
        + "interval_seconds,status,next_run_at,created_at,synthesis) VALUES(?,?,?,?,?,?,?,?,?,?)")
      .params(id, profile, "jira", "{}", "poll", 3600, "idle", "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z", synthesis)
      .update();
  }

  private Memory[] threeOutside() {
    return new Memory[] {
      insert(SENTENCE + "and a longer tail of ticket words here", STAMPED),
      insert(SENTENCE + "and another longer tail of ticket words", STAMPED),
      insert(SENTENCE + "and yet another longer tail of ticket words", STAMPED)};
  }

  @Test
  void outsideMemoriesFromASwitchedOnSourceFormADiscoveryCluster() {
    source("jira-acme", 1);
    Memory[] outside = threeOutside();

    var topic = new ClusterDiscoveryService(store).discover(profile, outside[0].id());

    assertThat(topic).isNotNull();
    assertThat(topic.members()).extracting(ClusterRepository.Member::id)
      .containsExactlyInAnyOrder(outside[0].id(), outside[1].id(), outside[2].id());
  }

  @Test
  void outsideMemoriesFromASwitchedOffSourceFormNoDiscoveryCluster() {
    source("jira-acme", 0);
    Memory[] outside = threeOutside();

    assertThat(new ClusterDiscoveryService(store).discover(profile, outside[0].id())).isNull();
  }

  @Test
  void harvestedNeighboursAreNotAdmittedAndCannotCrowdOutOwnMemories() {
    for (int i = 0; i < 20; i++) {
      insert(SENTENCE + i, STAMPED);
    }
    Memory seed = insert("own " + SENTENCE + "and a longer tail of own words here", "{}");
    Memory second = insert("own " + SENTENCE + "and another longer tail of own words", "{}");
    Memory third = insert("own " + SENTENCE + "and yet another longer tail of own words", "{}");

    var topic = new ClusterDiscoveryService(store).discover(profile, seed.id());

    assertThat(topic).isNotNull();
    assertThat(topic.members()).extracting(ClusterRepository.Member::id)
      .containsExactlyInAnyOrder(seed.id(), second.id(), third.id());
  }
}
