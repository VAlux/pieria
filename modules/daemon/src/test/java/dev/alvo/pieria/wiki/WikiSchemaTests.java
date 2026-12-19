package dev.alvo.pieria.wiki;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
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
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class WikiSchemaTests {
  @TempDir Path temp;
  HikariDataSource ds;
  JdbcClient jdbc;
  MemoryStore store;

  @BeforeEach void setup() {
    ds = new HikariDataSource();
    ds.setJdbcUrl("jdbc:sqlite:" + temp.resolve("wiki.db") + "?busy_timeout=10000&foreign_keys=on&transaction_mode=IMMEDIATE");
    ds.setMaximumPoolSize(2);
    ds.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(ds).load().migrate();
    jdbc = JdbcClient.create(ds);
    var proxy = new ProxyFactory(new SqliteMemoryStore(jdbc));
    proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(ds), new AnnotationTransactionAttributeSource()));
    store = (MemoryStore) proxy.getProxy();
  }

  @AfterEach void close() { ds.close(); }

  private Set<String> names(String type) {
    return Set.copyOf(jdbc.sql("SELECT name FROM sqlite_master WHERE type=?").param(type).query(String.class).list());
  }

  @Test void v20DropsEveryV1WikiObject() {
    Set<String> tables = names("table");
    assertThat(tables).doesNotContainAnyElementsOf(List.of("wiki_changes", "wiki_pages", "wiki_memberships",
      "wiki_links", "wiki_redirects", "wiki_state", "wiki_jobs", "wiki_versions", "wiki_versions_new",
      "wiki_dependencies", "wiki_lock", "wiki_merge_candidates"));
    assertThat(names("trigger")).doesNotContainAnyElementsOf(List.of("wiki_memory_insert", "wiki_memory_change",
      "wiki_revision_insert", "wiki_revision_change", "wiki_edge_insert", "wiki_edge_delete",
      "wiki_cluster_structure_insert", "wiki_cluster_synthesis_insert", "wiki_page_delete"));
  }

  @Test void v20CreatesTheV2Tables() {
    assertThat(names("table")).contains("wiki_subjects", "wiki_subject_memories", "wiki_outline", "wiki_articles",
      "wiki_article_citations", "wiki_fts");
    assertThat(names("trigger")).contains("wiki_forget");
  }

  @Test void insertingAMemoryNoLongerWritesAChangeLog() {
    String profile = store.getOrCreateProfile("p").id();
    store.insertMemory(profile, Memory.of(MemoryType.EVENT, "a thing happened", "fixture", null, null));
    assertThat(names("table")).doesNotContain("wiki_changes");
  }

  @Test void forgettingAMemorySuppressesArticlesCitingIt() {
    String profile = store.getOrCreateProfile("p").id();
    String memory = store.insertMemory(profile, Memory.of(MemoryType.EVENT, "a thing happened", "fixture", null, null)).id();
    jdbc.sql("INSERT INTO wiki_articles(profile_id,id,subject_id,body,evidence,subject_signature,created_at) VALUES(?,?,?,?,?,?,?)")
      .params(profile, "a1", "s1", "body", "[1]", "sig", "2026-01-01T00:00:00Z").update();
    jdbc.sql("INSERT INTO wiki_article_citations(profile_id,article_id,memory_id) VALUES(?,?,?)").params(profile, "a1", memory).update();
    jdbc.sql("INSERT INTO wiki_subject_memories(profile_id,subject_id,memory_id) VALUES(?,?,?)").params(profile, "s1", memory).update();
    jdbc.sql("UPDATE memories SET forgotten=1 WHERE id=?").param(memory).update();
    assertThat(jdbc.sql("SELECT suppressed FROM wiki_articles WHERE id='a1'").query(Integer.class).single()).isEqualTo(1);
    assertThat(jdbc.sql("SELECT body FROM wiki_articles WHERE id='a1'").query(String.class).single()).isEmpty();
    assertThat(jdbc.sql("SELECT count(*) FROM wiki_subject_memories").query(Integer.class).single()).isZero();
  }

  @Test void curationTableAndSubjectColumnsExist() {
    assertThat(names("table")).contains("wiki_curation");
    assertThat(columns("wiki_subjects")).contains("prior", "places", "share").doesNotContain("centrality");
    assertThat(columns("wiki_curation")).containsExactlyInAnyOrder("profile_id", "subject_id", "action", "title",
      "into_id", "reason", "support", "names_hash", "decided_at", "generated_role", "generated_provider",
      "generated_model");
    assertThat(names("index")).contains("wiki_subject_state");
  }

  private Set<String> columns(String table) {
    return Set.copyOf(jdbc.sql("SELECT name FROM pragma_table_info(?)").param(table).query(String.class).list());
  }
}
