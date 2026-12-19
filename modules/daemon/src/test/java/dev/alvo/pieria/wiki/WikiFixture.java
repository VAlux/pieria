package dev.alvo.pieria.wiki;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.api.response.SleepResult;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.VerifyMode;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.domain.graph.Entity;
import dev.alvo.pieria.domain.graph.GraphFragment;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.ingestion.IngestProgressListener;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.model.slots.ModelSlots;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.model.slots.TestSlots;
import dev.alvo.pieria.retrieval.DeterministicQueryAnalyzer;
import dev.alvo.pieria.retrieval.RetrievalService;
import dev.alvo.pieria.config.TraceProperties;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.storage.NoOpCodeIndexStore;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import dev.alvo.pieria.task.TaskRegistry;
import dev.alvo.pieria.tools.Hash;
import java.nio.file.Path;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

/**
 * A temp SQLite store with the real wiki services over it, for tests of the wiki's read and task layers. The
 * profile is {@code wiki}; the wiki is enabled with a minimum page support of 2.
 */
public final class WikiFixture implements AutoCloseable {
  public static final String VALID = "Lead sentence.[^E1]\n\n## Details\n\nMore detail.[^E2]";

  public final HikariDataSource ds = new HikariDataSource();
  public final JdbcClient jdbc;
  public final MemoryStore store;
  public final FakeModelGateway model;
  public final TaskRegistry tasks = new TaskRegistry();
  public final WikiStage stage;
  public final WikiBuildService builds;
  public final WikiService service;
  public final String profile;
  public final String name = "wiki";
  private int note;

  public WikiFixture(Path dir, FakeModelGateway model, ModelSlots slots, boolean enabled) {
    ds.setJdbcUrl("jdbc:sqlite:" + dir.resolve("wiki.db") + "?busy_timeout=10000&foreign_keys=on&transaction_mode=IMMEDIATE");
    ds.setMaximumPoolSize(4);
    ds.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(ds).load().migrate();
    jdbc = JdbcClient.create(ds);
    var proxy = new ProxyFactory(new SqliteMemoryStore(jdbc));
    proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(ds), new AnnotationTransactionAttributeSource()));
    store = (MemoryStore) proxy.getProxy();
    profile = store.getOrCreateProfile(name).id();
    this.model = model;
    model.setServingRole(SlotRole.PRIMARY);
    PieriaProperties props = new PieriaProperties(null, null, null,
      new PieriaProperties.Ingestion(10000, 2, 4, VerifyMode.ALWAYS,
        1, 0, 0, false, 3, 3, 32, 5, false, 5000, true, 0.70), WikiTestSupport.retrieval(), null);
    var config = new EffectiveConfigResolver(props, null, new WikiProperties(enabled, 2, 200, 20, 12000, 3000, 300, 0.2, 30, 300, 40, 30));
    var retrieval = new RetrievalService(store, model, new DeterministicQueryAnalyzer(), new NoOpCodeIndexStore(),
      config, TraceProperties.defaults());
    var writer = new WikiArticleWriter(store, model, config, new ArticleEvidence(store, retrieval));
    stage = new WikiStage(store, new TopicCurator(store, model), new OutlineService(store, model, config), writer, config);
    builds = new WikiBuildService(store, config, stage, writer, tasks, slots);
    service = new WikiService(store, config, builds);
    model.articleReply = VALID;
  }

  public WikiFixture(Path dir, FakeModelGateway model, boolean enabled) {
    this(dir, model, TestSlots.of(null, null, null), enabled);
  }

  /** Stores a memory whose graph links the two named tools. */
  public void link(String a, String b, String content) {
    note++;
    store.store(profile, Memory.of(MemoryType.FACT, content + " (note " + note + ")", "s", null,
        "{\"stated_at\":\"2026-01-" + String.format("%02d", note) + "T00:00:00Z\"}"),
      new GraphFragment(List.of(Entity.of("tool", a, null), Entity.of("tool", b, null)),
        List.of(new GraphFragment.EdgeTriple(a, "tool", "works with", b, "tool"))));
  }

  /** Kafka in 5 memories, Postgres in 4 and Redis in 3; each shares memories with both others. */
  public void seedThreeTools() {
    link("kafka", "postgres", "Kafka streams orders into Postgres tables");
    link("kafka", "postgres", "Postgres replication slots feed Kafka connectors");
    link("kafka", "postgres", "Order totals are reconciled between Kafka offsets and Postgres rows");
    link("kafka", "redis", "Kafka consumers warm the Redis cache on deploy");
    link("kafka", "redis", "Redis keys expire after Kafka retention ends");
    link("postgres", "redis", "Postgres query results are memoised in Redis");
  }

  /** The subject id of the named entity's page. */
  public String id(String entity) {
    String entityId = jdbc.sql("SELECT id FROM entities WHERE profile_id=? AND name=?").params(profile, entity)
      .query(String.class).single();
    return Hash.hash128(profile, "subject", entityId);
  }

  /** An outline reply placing the three tools in one section. */
  public String outlineReply() {
    return "{\"sections\":[{\"title\":\"Infrastructure\",\"subjects\":[\"" + id("kafka") + "\",\"" + id("postgres")
      + "\",\"" + id("redis") + "\"]}]}";
  }

  /** Runs the wiki stage, writing up to {@code articles} articles. */
  public SleepResult.Wiki runStage(int articles) {
    return stage.run(profile, articles, () -> false, IngestProgressListener.noop());
  }

  @Override public void close() { ds.close(); }
}
