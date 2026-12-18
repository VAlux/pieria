package dev.alvo.pieria.storage;

import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class SynthesisSchemaTests {
  private static final String PROFILE = "p1";
  private static final String OUTSIDE_DOC = "abcdef0123456789abcdef0123456789";
  private static final String OWN_DOC = "0123456789abcdef0123456789abcdef";

  @TempDir Path temp;
  HikariDataSource ds;
  JdbcClient jdbc;

  @BeforeEach void setup() {
    ds = new HikariDataSource();
    ds.setJdbcUrl("jdbc:sqlite:" + temp.resolve("synthesis.db") + "?busy_timeout=10000&foreign_keys=on");
    ds.setMaximumPoolSize(2);
    Flyway.configure().dataSource(ds).load().migrate();
    jdbc = JdbcClient.create(ds);
    jdbc.sql("INSERT INTO profiles(id,name,created_at) VALUES(?,?,?)").params(PROFILE, "p", "2026-01-01T00:00:00Z").update();
  }

  @AfterEach void close() { ds.close(); }

  private void source(String id, Integer synthesis) {
    String columns = "id,profile_id,harvester_id,config_json,mode,interval_seconds,status,next_run_at,created_at";
    String values = "?,?,?,?,?,?,?,?,?";
    var spec = jdbc.sql("INSERT INTO harvest_sources(" + columns + (synthesis == null ? "" : ",synthesis") + ") VALUES("
      + values + (synthesis == null ? "" : ",?") + ")");
    if (synthesis == null) {
      spec.params(id, PROFILE, "jira", "{}", "full", 3600, "active", "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z").update();
    } else {
      spec.params(id, PROFILE, "jira", "{}", "full", 3600, "active", "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z",
        synthesis).update();
    }
  }

  private void document(String id, String trust) {
    jdbc.sql("INSERT INTO documents(id,profile_id,source,title,trust,session_id,status,added_at) VALUES(?,?,?,?,?,?,?,?)")
      .params(id, PROFILE, "text", "t", trust, "doc:" + id, "ready", "2026-01-01T00:00:00Z").update();
  }

  @Test void synthesisSourcesListsSwitchedOnHarvestSourcesAndOutsideDocuments() {
    source("jira-a", 1);
    source("jira-b", null);
    document(OUTSIDE_DOC, "outside");
    document(OWN_DOC, "own");

    assertThat(jdbc.sql("SELECT source_id FROM synthesis_sources WHERE profile_id = ? ORDER BY source_id")
      .param(PROFILE).query(String.class).list())
      .containsExactly("doc-abcdef0123456789", "jira-a");
  }

  @Test void newHarvestSourcesStartOffAndNewDocumentsStartOn() {
    source("jira-b", null);
    document(OUTSIDE_DOC, "outside");

    assertThat(jdbc.sql("SELECT synthesis FROM harvest_sources WHERE id = 'jira-b'").query(Integer.class).single()).isEqualTo(0);
    assertThat(jdbc.sql("SELECT synthesis FROM documents WHERE id = ?").param(OUTSIDE_DOC).query(Integer.class).single())
      .isEqualTo(1);
  }

  @Test void provenanceTablesExist() {
    assertThat(jdbc.sql("SELECT name FROM sqlite_master WHERE name IN ('derived_memories','memory_sources','idx_memory_sources_source')")
      .query(String.class).list()).hasSize(3);
  }
}
