package dev.alvo.pieria.wiki;

import static org.assertj.core.api.Assertions.assertThat;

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
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import dev.alvo.pieria.task.TaskCancelledException;
import dev.alvo.pieria.tools.Hash;
import dev.alvo.pieria.wiki.WikiData.Article;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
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

class WikiStageTests {
  private static final String VALID = "Lead sentence.[^E1]\n\n## Details\n\nMore detail.[^E2]";
  private static final String ARTICLE = "You are writing one wiki article";
  private static final String HOME = "You are writing the home page";

  /** Answers every article about one title without a citation, so it fails validation both times. */
  private static final class UncitedGateway extends FakeModelGateway {
    private final String title;

    UncitedGateway(String title) {
      this.title = title;
    }

    @Override
    public String writeWikiArticle(String prompt, int maxTokens) {
      String reply = super.writeWikiArticle(prompt, maxTokens);
      return about(prompt, title) ? "Prose without any citation." : reply;
    }

    /** Whether {@code prompt} is the article prompt for {@code subject}. */
    static boolean about(String prompt, String subject) {
      if (!prompt.startsWith(ARTICLE)) return false;
      // The subject object comes first in the data; link targets carry titles too.
      int start = prompt.indexOf("\"subject\":{");
      return prompt.substring(start, prompt.indexOf('}', start)).contains("\"title\":\"" + subject + "\"");
    }

    long promptsAbout(String subject) {
      return prompts.stream().filter(p -> about(p, subject)).count();
    }
  }

  @TempDir Path temp;
  HikariDataSource ds;
  JdbcClient jdbc;
  MemoryStore store;
  FakeModelGateway model;
  WikiStage stage;
  String profile;
  int note;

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
    profile = store.getOrCreateProfile("wiki").id();
    use(new FakeModelGateway());
  }

  @AfterEach void close() { ds.close(); }

  private void use(FakeModelGateway gateway) {
    use(gateway, 300);
  }

  private void use(FakeModelGateway gateway, int timeoutSeconds) {
    model = gateway;
    model.setServingRole(SlotRole.PRIMARY);
    PieriaProperties props = new PieriaProperties(null, null, null,
      new PieriaProperties.Ingestion(10000, 2, 4, VerifyMode.ALWAYS,
        1, 0, 0, false, 3, 3, 32, 5, false, 5000, true, 0.70), WikiTestSupport.retrieval(), null);
    var wiki = new WikiProperties(true, 2, 200, 20, 12000, 3000, timeoutSeconds, 0.2, 30, 300, 40, 30);
    stage = WikiTestSupport.stage(store, model, new EffectiveConfigResolver(props, null, wiki));
  }

  /** Stores a memory whose graph links the two named tools. */
  private void link(String a, String b, String content) {
    note++;
    store.store(profile, Memory.of(MemoryType.FACT, content + " (note " + note + ")", "s", null,
        "{\"stated_at\":\"2026-01-" + String.format("%02d", note) + "T00:00:00Z\"}"),
      new GraphFragment(List.of(Entity.of("tool", a, null), Entity.of("tool", b, null)),
        List.of(new GraphFragment.EdgeTriple(a, "tool", "works with", b, "tool"))));
  }

  /** Kafka in 5 memories, Postgres in 4 and Redis in 3; each shares memories with both others. */
  private void seedThreeTools() {
    link("kafka", "postgres", "Kafka streams orders into Postgres tables");
    link("kafka", "postgres", "Postgres replication slots feed Kafka connectors");
    link("kafka", "postgres", "Order totals are reconciled between Kafka offsets and Postgres rows");
    link("kafka", "redis", "Kafka consumers warm the Redis cache on deploy");
    link("kafka", "redis", "Redis keys expire after Kafka retention ends");
    link("postgres", "redis", "Postgres query results are memoised in Redis");
  }

  private String id(String entity) {
    String entityId = jdbc.sql("SELECT id FROM entities WHERE profile_id=? AND name=?").params(profile, entity)
      .query(String.class).single();
    return Hash.hash128(profile, "subject", entityId);
  }

  private String outlineReply() {
    return "{\"sections\":[{\"title\":\"Infrastructure\",\"subjects\":[\"" + id("kafka") + "\",\"" + id("postgres")
      + "\",\"" + id("redis") + "\"]}]}";
  }

  private Optional<Article> article(String subjectId) {
    return store.readWiki(w -> w.currentArticle(profile, subjectId));
  }

  private long prompts(String prefix) {
    return model.prompts.stream().filter(p -> p.startsWith(prefix)).count();
  }

  private SleepResult.Wiki run(int articleLimit) {
    return stage.run(profile, articleLimit, () -> false, IngestProgressListener.noop());
  }

  @Test void resolvesOutlinesAndWritesHomeThenTopStalePagesByCentrality() {
    seedThreeTools();
    model.outlineReply = outlineReply();
    model.articleReply = VALID;
    List<String> phases = new ArrayList<>();

    SleepResult.Wiki result = stage.run(profile, 2, () -> false, (phase, done, total) -> {
      if (!phases.contains(phase)) phases.add(phase);
    });

    assertThat(result).isEqualTo(new SleepResult.Wiki(3, 3, "model", 3, 0, 1, null));
    assertThat(phases).containsExactly("subjects", "outline", "articles");
    assertThat(article(WikiArticleWriter.HOME)).isPresent();
    assertThat(article(id("kafka"))).isPresent();
    assertThat(article(id("postgres"))).isPresent();
    assertThat(article(id("redis"))).isEmpty();
    assertThat(model.prompts.getFirst()).doesNotStartWith(ARTICLE).doesNotStartWith(HOME);
    assertThat(model.prompts.get(1)).startsWith(HOME);
  }

  @Test void currentArticlesAreNotRewritten() {
    seedThreeTools();
    model.outlineReply = outlineReply();
    model.articleReply = VALID;
    assertThat(run(20).written()).isEqualTo(4);
    int before = model.prompts.size();

    SleepResult.Wiki second = run(20);

    assertThat(second).isEqualTo(new SleepResult.Wiki(3, 3, "kept", 0, 0, 0, null));
    assertThat(model.prompts).hasSize(before);
  }

  @Test void aNewMemoryStalesOnlyItsSubjects() {
    seedThreeTools();
    model.outlineReply = outlineReply();
    model.articleReply = VALID;
    run(20);
    String postgres = article(id("postgres")).orElseThrow().id();
    String redis = article(id("redis")).orElseThrow().id();
    String kafka = article(id("kafka")).orElseThrow().id();
    link("kafka", "zookeeper", "Kafka brokers elect a controller through Zookeeper");
    long homes = prompts(HOME);
    long articles = prompts(ARTICLE);

    SleepResult.Wiki second = run(20);

    assertThat(second.written()).isEqualTo(2);
    assertThat(second.pages()).isEqualTo(3);
    assertThat(prompts(HOME)).isEqualTo(homes + 1);
    assertThat(prompts(ARTICLE)).isEqualTo(articles + 1);
    assertThat(article(id("kafka")).orElseThrow().id()).isNotEqualTo(kafka);
    assertThat(article(id("postgres")).orElseThrow().id()).isEqualTo(postgres);
    assertThat(article(id("redis")).orElseThrow().id()).isEqualTo(redis);
  }

  @Test void profileWithNoEdgesYieldsAnEmptyFallbackOutlineAndNoArticles() {
    store.insertMemory(profile, Memory.of(MemoryType.FACT, "A memory with no graph at all", "s", null, "{}"));
    model.articleReply = VALID;

    SleepResult.Wiki result = run(20);

    assertThat(result).isEqualTo(new SleepResult.Wiki(0, 0, "fallback", 0, 0, 0, null));
    assertThat(model.prompts).isEmpty();
    assertThat(store.readWiki(w -> w.outline(profile)).orElseThrow().sections()).isEmpty();
  }

  @Test void modelOutageStopsWritingButKeepsSubjectsAndOutline() {
    seedThreeTools();
    model.outlineReply = null;
    model.articleReply = null;

    SleepResult.Wiki result = run(20);

    assertThat(result).isEqualTo(new SleepResult.Wiki(3, 3, "fallback", 0, 0, 4, "model-unavailable"));
    assertThat(store.<List<WikiData.Subject>>readWiki(w -> w.subjects(profile))).hasSize(3);
    assertThat(store.readWiki(w -> w.outline(profile)).orElseThrow().source()).isEqualTo("fallback");
    assertThat(prompts(ARTICLE)).isZero();
  }

  @Test void wakeStopsBetweenArticles() {
    seedThreeTools();
    model.outlineReply = outlineReply();
    model.articleReply = VALID;
    AtomicInteger polls = new AtomicInteger();

    SleepResult.Wiki result = stage.run(profile, 20, () -> polls.getAndIncrement() >= 1, IngestProgressListener.noop());

    assertThat(result).isEqualTo(new SleepResult.Wiki(3, 3, "model", 1, 0, 3, "woke"));
    assertThat(article(WikiArticleWriter.HOME)).isPresent();
    assertThat(article(id("kafka"))).isEmpty();
  }

  @Test void cancelBetweenArticlesIsReportedAndLeavesTheRestPending() {
    seedThreeTools();
    model.outlineReply = outlineReply();
    model.articleReply = VALID;

    SleepResult.Wiki result = stage.run(profile, 20, () -> false, (phase, done, total) -> {
      if (phase.equals("articles") && done == 1) throw new TaskCancelledException();
    });

    assertThat(result).isEqualTo(new SleepResult.Wiki(3, 3, "model", 1, 0, 3, "cancelled"));
  }

  @Test void invalidArticleCountsAsFailedAndTheRunContinues() {
    use(new UncitedGateway("Redis"));
    seedThreeTools();
    model.outlineReply = outlineReply();
    model.articleReply = VALID;

    SleepResult.Wiki result = run(20);

    assertThat(result).isEqualTo(new SleepResult.Wiki(3, 3, "model", 3, 1, 0, null));
    assertThat(article(id("redis"))).isEmpty();
    assertThat(article(id("kafka"))).isPresent();
    assertThat(article(id("postgres"))).isPresent();
  }

  @Test void anArticleCallThatTimesOutStopsTheRunAsModelUnavailable() {
    var slow = new FakeModelGateway() {
      @Override public String writeWikiArticle(String prompt, int maxTokens) {
        // Recorded before the wait: the cancelled call ends on its own thread, after the run has returned.
        String reply = super.writeWikiArticle(prompt, maxTokens);
        try {
          Thread.sleep(10_000);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return reply;
      }
    };
    use(slow, 1);
    seedThreeTools();
    model.outlineReply = outlineReply();
    model.articleReply = VALID;
    long started = System.nanoTime();

    SleepResult.Wiki result = run(20);

    assertThat(result).isEqualTo(new SleepResult.Wiki(3, 3, "model", 0, 0, 4, "model-unavailable"));
    assertThat(prompts(HOME) + prompts(ARTICLE)).isEqualTo(1);
    assertThat(java.time.Duration.ofNanos(System.nanoTime() - started)).isLessThan(java.time.Duration.ofSeconds(8));
  }

  @Test void anArticleThatFailedValidationGoesLastUntilItsSignatureChanges() {
    UncitedGateway gateway = new UncitedGateway("Kafka");
    use(gateway);
    seedThreeTools();
    model.outlineReply = outlineReply();
    model.articleReply = VALID;

    // Home, then Kafka, the most central page, which fails both attempts.
    assertThat(run(1)).isEqualTo(new SleepResult.Wiki(3, 3, "model", 1, 1, 2, null));
    assertThat(gateway.promptsAbout("Kafka")).isEqualTo(2);

    // Kafka failed at this signature, so Postgres is written first and Kafka waits.
    assertThat(run(1)).isEqualTo(new SleepResult.Wiki(3, 3, "kept", 1, 0, 2, null));
    assertThat(article(id("postgres"))).isPresent();
    assertThat(gateway.promptsAbout("Kafka")).isEqualTo(2);

    // A new memory changes Kafka's signature, which puts it back in prior order.
    link("kafka", "zookeeper", "Kafka brokers elect a controller through Zookeeper");
    run(1);
    assertThat(gateway.promptsAbout("Kafka")).isEqualTo(4);
    assertThat(article(id("redis"))).isEmpty();
  }

  /** Fails the outline call with an error the outline service does not handle. */
  private static final class BrokenOutlineGateway extends FakeModelGateway {
    @Override
    public String writeWikiOutline(String prompt) {
      throw new IllegalStateException("outline blew up");
    }
  }

  @Test void anUnexpectedFailureBeforeWritingIsReportedAsFailed() {
    seedThreeTools();
    use(new BrokenOutlineGateway());

    SleepResult.Wiki result = run(5);

    assertThat(result.stopped()).isEqualTo("failed");
    assertThat(result.outline()).isEqualTo("skipped");
    assertThat(result.written()).isZero();
  }

  @Test void aLimitOfZeroResolvesAndOutlinesButWritesNothingNotEvenHome() {
    seedThreeTools();
    model.outlineReply = outlineReply();
    model.articleReply = VALID;

    SleepResult.Wiki result = run(0);

    assertThat(result).isEqualTo(new SleepResult.Wiki(3, 3, "model", 0, 0, 3, null));
    assertThat(article(WikiArticleWriter.HOME)).isEmpty();
  }
}
