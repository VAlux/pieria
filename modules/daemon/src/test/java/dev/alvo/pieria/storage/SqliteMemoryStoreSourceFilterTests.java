package dev.alvo.pieria.storage;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.domain.memory.Derivation;
import dev.alvo.pieria.domain.memory.IngestOrigin;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.memory.Message;
import dev.alvo.pieria.domain.memory.SourceFilter;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/** Source filters applied in the channel SQL, against a real migrated SQLite file. */
class SqliteMemoryStoreSourceFilterTests {

  private Path dbFile;
  private HikariDataSource dataSource;
  private SqliteMemoryStore store;
  private JdbcClient jdbc;
  private String pid;

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-source-filter-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    Flyway.configure().dataSource(dataSource).load().migrate();
    jdbc = JdbcClient.create(dataSource);
    store = new SqliteMemoryStore(jdbc);
    pid = store.getOrCreateProfile("filter").id();
  }

  @AfterEach
  void tearDown() throws Exception {
    dataSource.close();
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-wal"));
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-shm"));
  }

  private static String stamped(String sourceId) {
    return MemoryOrigins.withOrigin("{}", new IngestOrigin(sourceId, "jira", "1", null));
  }

  private Memory insert(String content, String session, String key, String payload) {
    return store.insertMemory(pid, new Memory(null, session, MemoryType.FACT, content, key, null, false, payload,
      null, Instant.parse("2026-01-01T00:00:00Z")));
  }

  private List<Memory> filtered(SourceFilter filter, Supplier<List<Memory>> query) {
    return store.atSourceFilter(filter, query);
  }

  private static SourceFilter including(String id) {
    return SourceFilter.of(List.of(id), List.of());
  }

  private static SourceFilter excluding(String id) {
    return SourceFilter.of(List.of(), List.of(id));
  }

  @Test
  void ftsExcludeDoesNotStarveTheLimit() {
    for (int i = 0; i < 30; i++) {
      insert("tea note " + i, "s", null, stamped("jira"));
    }
    Memory own = insert("tea preference", "s", null, "{}");

    assertThat(filtered(excluding("jira"), () -> store.searchMemoriesFts(pid, "tea", 1)))
      .extracting(Memory::id).containsExactly(own.id());
  }

  @Test
  void includeAppliesToExactKeyLookup() {
    insert("own value", "s", "key.own", "{}");
    Memory harvested = insert("jira value", "s", "key.jira", stamped("jira"));

    assertThat(filtered(including("jira"), () -> store.exactKeyLookup(pid, List.of("key.own", "key.jira"), 5)))
      .extracting(Memory::id).containsExactly(harvested.id());
  }

  @Test
  void includeAppliesToMessageFts() {
    store.insertMessages(pid, "s1", List.of(new Message(null, "s1", "user", "we discussed oolong", null)));
    insert("own value", "s1", null, "{}");
    Memory harvested = insert("jira value", "s1", null, stamped("jira"));

    assertThat(filtered(including("jira"), () -> store.searchMemoriesByMessageFts(pid, "oolong", 5)))
      .extracting(Memory::id).containsExactly(harvested.id());
  }

  @Test
  void unknownSourceReturnsNothingWithoutError() {
    insert("tea preference", "s", null, "{}");

    assertThat(filtered(including("nope"), () -> store.searchMemoriesFts(pid, "tea", 5))).isEmpty();
  }

  @Test
  void unboundFilterChangesNothing() {
    insert("tea preference", "s", null, "{}");
    insert("tea from jira", "s", null, stamped("jira"));

    assertThat(store.searchMemoriesFts(pid, "tea", 50)).hasSize(2);
  }

  @Test
  void opaquePayloadSurvivesFilteredQueries() {
    Memory opaque = insert("tea opaque", "s", null, "not json at all");

    assertThat(filtered(excluding("jira"), () -> store.searchMemoriesFts(pid, "tea", 5)))
      .extracting(Memory::id).containsExactly(opaque.id());
  }

  /**
   * A memory recorded as derived from {@code sources}, the rows a cluster synthesis gets at publish.
   * The SQL rule reads only those rows, so a plain fact stands in for the synthesis here.
   */
  private Memory derived(String content, boolean ownInputs, String... sources) {
    Memory memory = insert(content, "s", null, "{}");
    jdbc.sql("INSERT INTO derived_memories(memory_id,profile_id,own_inputs) VALUES(?,?,?)")
      .params(memory.id(), pid, ownInputs ? 1 : 0).update();
    for (String source : sources) {
      jdbc.sql("INSERT INTO memory_sources(profile_id,memory_id,source_id) VALUES(?,?,?)")
        .params(pid, memory.id(), source).update();
    }
    return memory;
  }

  private List<String> teaIds(SourceFilter filter) {
    return filtered(filter, () -> store.searchMemoriesFts(pid, "tea", 50)).stream().map(Memory::id).toList();
  }

  @Test
  void ownOnlyRejectsADerivedMemoryWithAnySource() {
    Memory mixed = derived("tea mixed", true, "a");
    Memory outside = derived("tea outside", false, "a");
    Memory ownDerived = derived("tea own derived", true);
    Memory own = insert("tea own", "s", null, "{}");

    assertThat(teaIds(SourceFilter.OWN_ONLY))
      .containsExactlyInAnyOrder(ownDerived.id(), own.id())
      .doesNotContain(mixed.id(), outside.id());
  }

  @Test
  void excludeRejectsADerivedMemoryRestingOnAnExcludedSource() {
    Memory onA = derived("tea on a and b", true, "a", "b");
    Memory onB = derived("tea on b", true, "b");
    Memory ownDerived = derived("tea own derived", true);
    Memory own = insert("tea own", "s", null, "{}");
    insert("tea from a", "s", null, stamped("a"));

    assertThat(teaIds(excluding("a")))
      .containsExactlyInAnyOrder(onB.id(), ownDerived.id(), own.id())
      .doesNotContain(onA.id());
  }

  @Test
  void includeAdmitsADerivedMemoryOnlyWhenEverySourceIsIncludedAndNoOwnInput() {
    Memory onlyA = derived("tea only a", false, "a");
    derived("tea a and own", true, "a");
    derived("tea a and b", false, "a", "b");
    derived("tea own derived", true);
    Memory fromA = insert("tea from a", "s", null, stamped("a"));
    insert("tea own", "s", null, "{}");

    assertThat(teaIds(including("a"))).containsExactlyInAnyOrder(onlyA.id(), fromA.id());
  }

  @Test
  void ownAndAdmitsOwnMemoriesTheListedSourcesAndDerivedMemoriesWithinThem() {
    Memory own = insert("tea own", "s", null, "{}");
    Memory fromA = insert("tea from a", "s", null, stamped("a"));
    insert("tea from b", "s", null, stamped("b"));
    Memory mixedA = derived("tea a and own", true, "a");
    Memory ownDerived = derived("tea own derived", true);
    derived("tea b and own", true, "b");

    assertThat(teaIds(SourceFilter.ownAnd(Set.of("a"))))
      .containsExactlyInAnyOrder(own.id(), fromA.id(), mixedA.id(), ownDerived.id());
  }

  @Test
  void ownAndWithNoSourcesAdmitsOnlyOwnMemories() {
    Memory own = insert("tea own", "s", null, "{}");
    insert("tea from a", "s", null, stamped("a"));
    Memory ownDerived = derived("tea own derived", true);
    derived("tea a and own", true, "a");

    assertThat(teaIds(SourceFilter.ownAnd(Set.of()))).containsExactlyInAnyOrder(own.id(), ownDerived.id());
  }

  @Test
  void ownAndExcludeStillWins() {
    Memory own = insert("tea own", "s", null, "{}");
    insert("tea from a", "s", null, stamped("a"));
    derived("tea a and own", true, "a");

    assertThat(teaIds(new SourceFilter(Set.of("a"), Set.of("a"), false, true))).containsExactly(own.id());
  }

  @Test
  void derivationsReadsEveryDerivedMemoryInOneCallAndSkipsTheRest() {
    Memory mixed = derived("tea mixed", true, "a", "b");
    Memory ownDerived = derived("tea own derived", true);
    Memory own = insert("tea own", "s", null, "{}");

    assertThat(store.derivations(List.of(mixed.id(), ownDerived.id(), own.id(), "missing"))).isEqualTo(Map.of(
      mixed.id(), new Derivation(Set.of("a", "b"), true),
      ownDerived.id(), new Derivation(Set.of(), true)));
    assertThat(store.derivations(List.of())).isEmpty();
  }
}
