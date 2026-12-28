package dev.alvo.pieria.dispute;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.api.request.RevisionRequest;
import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.domain.memory.IngestOrigin;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import org.flywaydb.core.Flyway;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/** A real transactional SQLite store with an outside source, {@code jira-a}, that may feed syntheses. */
public final class DisputeFixture implements AutoCloseable {
  public static final String PAYLOAD = MemoryOrigins.withOrigin("{}", new IngestOrigin("jira-a", "jira", "ACME-1", null));

  private final HikariDataSource dataSource = new HikariDataSource();
  public final PlatformTransactionManager transactions;
  public final JdbcClient jdbc;
  public final MemoryStore store;
  public final String profile;

  public DisputeFixture(Path temp) {
    dataSource.setJdbcUrl("jdbc:sqlite:" + temp.resolve("disputes.db") + "?busy_timeout=10000&foreign_keys=on&transaction_mode=IMMEDIATE");
    dataSource.setMaximumPoolSize(4);
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    transactions = new DataSourceTransactionManager(dataSource);
    jdbc = JdbcClient.create(dataSource);
    ProxyFactory proxy = new ProxyFactory(new SqliteMemoryStore(jdbc));
    proxy.addAdvice(new TransactionInterceptor(transactions, new AnnotationTransactionAttributeSource()));
    store = (MemoryStore) proxy.getProxy();
    profile = store.getOrCreateProfile("work").id();
    jdbc.sql("INSERT INTO harvest_sources(id,profile_id,harvester_id,config_json,mode,interval_seconds,status,next_run_at,created_at,synthesis) VALUES(?,?,?,?,?,?,?,?,?,?)")
      .params("jira-a", profile, "jira", "{}", "full", 3600, "active", "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z", 1).update();
  }

  public String own(String content) {
    return own(profile, content);
  }

  public String own(String profileId, String content) {
    return store.store(profileId, Memory.of(MemoryType.FACT, content, "s", null, "{}")).stored().id();
  }

  public String outside(String content) {
    return store.store(profile, Memory.of(MemoryType.FACT, content, "s", null, PAYLOAD)).stored().id();
  }

  /** Stores {@code content} as a value of {@code key}, valid from {@code from} until {@code to} (null: open). */
  public String keyed(String content, String key, String from, String to) {
    return store.store(profile, Memory.of(MemoryType.FACT, content, "s", key, "{}")
      .withValidity(Instant.parse(from), to == null ? null : Instant.parse(to), null)).stored().id();
  }

  private String ownerOf(String memoryId) {
    return jdbc.sql("SELECT profile_id FROM memories WHERE id=?").param(memoryId).query(String.class).single();
  }

  /** The memory's current assertion revision. */
  public String revision(String memoryId) {
    return store.selectedValidity(memoryId, store.temporalSnapshot(null, null)).getFirst().revisionId();
  }

  public Dispute dispute(String left, String right, String reason) {
    return store.openDispute(ownerOf(left), revision(left), revision(right), reason).dispute();
  }

  /** Corrects the memory's text and returns the memory that replaces it. */
  public String correct(String memoryId, String content) {
    var current = store.selectedValidity(memoryId, store.temporalSnapshot(null, null)).getFirst();
    String owner = ownerOf(memoryId);
    store.revise(owner, memoryId, new RevisionRequest(current.assertionId(), current.revisionId(), content, null, null, null));
    return jdbc.sql("SELECT id FROM memories WHERE content=? AND profile_id=?").params(content, owner).query(String.class).single();
  }

  public void synthesisSwitch(boolean on) {
    jdbc.sql("UPDATE harvest_sources SET synthesis=? WHERE id='jira-a'").param(on ? 1 : 0).update();
  }

  /** The open disputes on {@code memoryIds} now. */
  public List<Dispute.Notice> notices(String... memoryIds) {
    return store.openDisputes(List.of(memoryIds), store.temporalSnapshot(null, null));
  }

  @Override
  public void close() {
    dataSource.close();
  }
}
