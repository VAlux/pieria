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
  private static final String CURATE = "You are choosing the topics";
  private static final String CANDIDATES = "Candidates (JSON):";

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

  @Test void resolvesCuratesOutlinesAndWritesHomeThenTopStalePagesByPrior() {
    seedThreeTools();
    model.outlineReply = outlineReply();
    model.articleReply = VALID;
    List<String> phases = new ArrayList<>();

    SleepResult.Wiki result = stage.run(profile, 2, () -> false, (phase, done, total) -> {
      if (!phases.contains(phase)) phases.add(phase);
    });

    assertThat(result).isEqualTo(new SleepResult.Wiki(3, 3, 3, "model", 3, 0, 1, null));
    assertThat(phases).containsExactly("subjects", "curation", "outline", "articles");
    assertThat(article(WikiArticleWriter.HOME)).isPresent();
    assertThat(article(id("kafka"))).isPresent();
    assertThat(article(id("postgres"))).isPresent();
    assertThat(article(id("redis"))).isEmpty();
    assertThat(model.prompts.getFirst()).startsWith(CURATE);
    assertThat(model.prompts.get(1)).doesNotStartWith(ARTICLE).doesNotStartWith(HOME).doesNotStartWith(CURATE);
    assertThat(model.prompts.get(2)).startsWith(HOME);
  }

  @Test void currentArticlesAreNotRewritten() {
    seedThreeTools();
    model.outlineReply = outlineReply();
    model.articleReply = VALID;
    assertThat(run(20).written()).isEqualTo(4);
    int before = model.prompts.size();

    SleepResult.Wiki second = run(20);

    assertThat(second).isEqualTo(new SleepResult.Wiki(3, 3, 0, "kept", 0, 0, 0, null));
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

    assertThat(result).isEqualTo(new SleepResult.Wiki(0, 0, 0, "fallback", 0, 0, 0, null));
    assertThat(model.prompts).isEmpty();
    assertThat(store.readWiki(w -> w.outline(profile)).orElseThrow().sections()).isEmpty();
  }

  @Test void modelOutageStopsWritingButKeepsSubjectsAndOutline() {
    seedThreeTools();
    model.outlineReply = null;
    model.articleReply = null;

    SleepResult.Wiki result = run(20);

    assertThat(result).isEqualTo(new SleepResult.Wiki(3, 3, 3, "fallback", 0, 0, 4, "model-unavailable"));
    assertThat(store.<List<WikiData.Subject>>readWiki(w -> w.subjects(profile))).hasSize(3);
    assertThat(store.readWiki(w -> w.outline(profile)).orElseThrow().source()).isEqualTo("fallback");
    assertThat(prompts(ARTICLE)).isZero();
  }

  @Test void wakeStopsBetweenArticles() {
    seedThreeTools();
    model.outlineReply = outlineReply();
    model.articleReply = VALID;
    AtomicInteger polls = new AtomicInteger();

    // The first poll is curation's, before its only batch; the second is before Home.
    SleepResult.Wiki result = stage.run(profile, 20, () -> polls.getAndIncrement() >= 2, IngestProgressListener.noop());

    assertThat(result).isEqualTo(new SleepResult.Wiki(3, 3, 3, "model", 1, 0, 3, "woke"));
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

    assertThat(result).isEqualTo(new SleepResult.Wiki(3, 3, 3, "model", 1, 0, 3, "cancelled"));
  }

  @Test void invalidArticleCountsAsFailedAndTheRunContinues() {
    use(new UncitedGateway("Redis"));
    seedThreeTools();
    model.outlineReply = outlineReply();
    model.articleReply = VALID;

    SleepResult.Wiki result = run(20);

    assertThat(result).isEqualTo(new SleepResult.Wiki(3, 3, 3, "model", 3, 1, 0, null));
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

    assertThat(result).isEqualTo(new SleepResult.Wiki(3, 3, 3, "model", 0, 0, 4, "model-unavailable"));
    assertThat(prompts(HOME) + prompts(ARTICLE)).isEqualTo(1);
    assertThat(java.time.Duration.ofNanos(System.nanoTime() - started)).isLessThan(java.time.Duration.ofSeconds(8));
  }

  @Test void anArticleThatFailedValidationGoesLastUntilItsSignatureChanges() {
    UncitedGateway gateway = new UncitedGateway("Kafka");
    use(gateway);
    seedThreeTools();
    model.outlineReply = outlineReply();
    model.articleReply = VALID;

    // Home, then Kafka, the page with the highest prior, which fails both attempts.
    assertThat(run(1)).isEqualTo(new SleepResult.Wiki(3, 3, 3, "model", 1, 1, 2, null));
    assertThat(gateway.promptsAbout("Kafka")).isEqualTo(2);

    // Kafka failed at this signature, so Postgres is written first and Kafka waits.
    assertThat(run(1)).isEqualTo(new SleepResult.Wiki(3, 3, 0, "kept", 1, 0, 2, null));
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

    assertThat(result).isEqualTo(new SleepResult.Wiki(3, 3, 3, "model", 0, 0, 3, null));
    assertThat(article(WikiArticleWriter.HOME)).isEmpty();
  }

  // ---- curation ----

  private WikiData.Subject stored(String subjectId) {
    return store.<List<WikiData.Subject>>readWiki(w -> w.subjects(profile)).stream()
      .filter(s -> s.id().equals(subjectId)).findFirst().orElseThrow();
  }

  private String entityId(String entity) {
    return jdbc.sql("SELECT id FROM entities WHERE profile_id=? AND name=?").params(profile, entity)
      .query(String.class).single();
  }

  private long curations() {
    return prompts(CURATE);
  }

  /** The candidates part of the last curation prompt. */
  private String lastCandidates() {
    String prompt = model.prompts.stream().filter(p -> p.startsWith(CURATE)).reduce((a, b) -> b).orElseThrow();
    return prompt.substring(prompt.indexOf(CANDIDATES));
  }

  private static String decision(String id, String action, String into) {
    return "{\"id\":\"" + id + "\",\"action\":\"" + action + "\""
      + (into == null ? "" : ",\"into\":\"" + into + "\"") + ",\"reason\":\"test\"}";
  }

  private static String decisions(String... decisions) {
    return "{\"decisions\":[" + String.join(",", decisions) + "]}";
  }

  @Test void stageWritesPagesOnlyForCuratedTopics() {
    // Alpha in 5 memories, Beta in 3, Gamma in 4, Delta in 2.
    link("alpha", "beta", "Alpha uses Beta for storage");
    link("alpha", "beta", "Beta keeps Alpha snapshots");
    link("alpha", "beta", "Alpha and Beta share a schema");
    link("alpha", "gamma", "Gamma is the scheduler inside Alpha");
    link("alpha", "gamma", "Alpha starts Gamma at boot");
    link("delta", "gamma", "Delta was mentioned next to Gamma");
    link("delta", "gamma", "Gamma logs go to Delta");
    String a = id("alpha");
    model.curationReply = decisions(decision(a, "topic", null), decision(id("beta"), "merge", a),
      decision(id("gamma"), "child", a), decision(id("delta"), "drop", null));
    model.outlineReply = "{\"sections\":[{\"title\":\"Main\",\"subjects\":[\"" + a + "\"]}]}";
    model.articleReply = VALID;

    SleepResult.Wiki result = run(20);

    // Home needs evidence from at least two pages, so only Alpha's article is written.
    assertThat(result).isEqualTo(new SleepResult.Wiki(4, 1, 4, "model", 1, 0, 0, null));
    assertThat(stored(a).state()).isEqualTo(WikiData.State.PAGE);
    // A page carries the memories of what was merged into it and of its children.
    assertThat(stored(a).support()).isEqualTo(7);
    assertThat(stored(a).aliases()).contains("Beta");
    assertThat(stored(id("beta")).state()).isEqualTo(WikiData.State.HIDDEN);
    assertThat(stored(id("gamma")).state()).isEqualTo(WikiData.State.GLOSSARY);
    assertThat(stored(id("gamma")).parentId()).isEqualTo(a);
    assertThat(stored(id("delta")).state()).isEqualTo(WikiData.State.HIDDEN);
    assertThat(article(a)).isPresent();
    assertThat(article(id("beta"))).isEmpty();
    assertThat(article(id("gamma"))).isEmpty();
    assertThat(article(id("delta"))).isEmpty();
    assertThat(prompts(ARTICLE)).isEqualTo(1);
  }

  @Test void aSecondSleepWithNoChangesAsksNothing() {
    seedThreeTools();
    model.outlineReply = outlineReply();
    model.articleReply = VALID;
    // One call carrying all three candidates.
    assertThat(run(20).curated()).isEqualTo(3);
    assertThat(curations()).isEqualTo(1);

    SleepResult.Wiki second = run(20);

    assertThat(second.curated()).isZero();
    assertThat(curations()).isEqualTo(1);
    assertThat(second.pages()).isEqualTo(3);
  }

  @Test void growingOneSubjectByHalfAsksOnlyIt() {
    seedThreeTools();
    model.outlineReply = outlineReply();
    model.articleReply = VALID;
    run(20);
    // Redis goes from 3 memories to 5; the new entities stay below the page support.
    link("redis", "memcached", "Redis replaced Memcached for sessions");
    link("redis", "sentinel", "Sentinel watches the Redis primary");

    SleepResult.Wiki second = run(20);

    assertThat(second.curated()).isEqualTo(1);
    assertThat(curations()).isEqualTo(2);
    assertThat(lastCandidates()).contains(id("redis")).doesNotContain(id("kafka")).doesNotContain(id("postgres"));
  }

  @Test void mergedSubjectsKeepTheirIdsAcrossRuns() {
    // Alpha in 6 memories, Beta in 5.
    for (int i = 0; i < 5; i++) link("alpha", "beta", "Alpha and Beta work together, part " + i);
    link("alpha", "solo", "Alpha once met Solo");
    String a = id("alpha");
    String b = id("beta");
    model.curationReply = decisions(decision(a, "topic", null), decision(b, "merge", a));
    model.outlineReply = "{\"sections\":[{\"title\":\"Main\",\"subjects\":[\"" + a + "\"]}]}";
    model.articleReply = VALID;
    assertThat(run(20).curated()).isEqualTo(2);
    java.util.Map<String, WikiData.Decision> before = store.readWiki(w -> w.decisions(profile));

    // Beta grows past Alpha but by less than half, so its group is resolved first and nothing is asked again.
    link("beta", "memcached", "Beta caches in Memcached");
    link("beta", "sentinel", "Sentinel watches Beta");
    SleepResult.Wiki second = run(20);

    assertThat(second.curated()).isZero();
    assertThat(store.<java.util.Map<String, WikiData.Decision>>readWiki(w -> w.decisions(profile))).isEqualTo(before);
    assertThat(stored(a).state()).isEqualTo(WikiData.State.PAGE);
    assertThat(stored(a).entityIds()).containsExactly(entityId("alpha"));
    assertThat(stored(a).support()).isEqualTo(8);
    assertThat(stored(b).state()).isEqualTo(WikiData.State.HIDDEN);
    assertThat(stored(b).entityIds()).containsExactly(entityId("beta"));
    assertThat(stored(b).support()).isEqualTo(7);
  }

  @Test void curationPhaseIsReportedOnTheLane() {
    seedThreeTools();
    model.outlineReply = outlineReply();
    model.articleReply = VALID;
    List<String> ticks = new ArrayList<>();

    stage.run(profile, 0, () -> false, (phase, done, total) -> ticks.add(phase + " " + done + "/" + total));

    assertThat(ticks).containsSubsequence("subjects 1/1", "curation 0/1", "curation 1/1", "outline 0/1");
  }

  @Test void aFailedCurationKeepsStoredDecisionsAndStillWritesArticles() {
    seedThreeTools();
    model.outlineReply = outlineReply();
    model.articleReply = VALID;
    run(20);
    link("redis", "memcached", "Redis replaced Memcached for sessions");
    link("redis", "sentinel", "Sentinel watches the Redis primary");
    model.curationFailure = true;

    SleepResult.Wiki second = run(20);

    // The failed call still carried Redis.
    assertThat(second.curated()).isEqualTo(1);
    assertThat(second.pages()).isEqualTo(3);
    // Curation reports why it stopped; the writing went on and set no reason of its own.
    assertThat(second.stopped()).isEqualTo("model-unavailable");
    assertThat(second.written()).isEqualTo(2);
  }

  @Test void aFirstRunWithAnUnavailableModelReportsWhyItHasNoPages() {
    seedThreeTools();
    model.curationFailure = true;

    SleepResult.Wiki result = run(20);

    assertThat(result.pages()).isZero();
    assertThat(result.curated()).isEqualTo(3);
    assertThat(result.stopped()).isEqualTo("model-unavailable");
  }

  @Test void curationYieldsToWakeAndTheRunReportsIt() {
    seedThreeTools();
    model.outlineReply = outlineReply();
    model.articleReply = VALID;

    SleepResult.Wiki result = stage.run(profile, 20, () -> true, IngestProgressListener.noop());

    assertThat(prompts(CURATE)).isZero();
    assertThat(prompts(ARTICLE)).isZero();
    assertThat(result.pages()).isZero();
    assertThat(result.stopped()).isEqualTo("woke");
  }

  @Test void anArticleLoopReasonWinsOverCuration() {
    seedThreeTools();
    model.outlineReply = outlineReply();
    model.articleReply = VALID;
    run(20);
    link("redis", "memcached", "Redis replaced Memcached for sessions");
    link("redis", "sentinel", "Sentinel watches the Redis primary");
    model.curationFailure = true;
    AtomicInteger polls = new AtomicInteger();

    // Curation polls once, then fails; the article loop's first poll wakes it.
    SleepResult.Wiki second = stage.run(profile, 20, () -> polls.getAndIncrement() >= 1, IngestProgressListener.noop());

    assertThat(second.stopped()).isEqualTo("woke");
  }

  @Test void candidatesNeedSupportAndCodeNeedsTwice() {
    List<WikiData.Subject> subjects = List.of(
      subject("big", WikiData.Kind.ENTITY, 9, 30.0), subject("code", WikiData.Kind.CODE, 3, 20.0),
      subject("code2", WikiData.Kind.CODE, 4, 19.0), subject("mid", WikiData.Kind.CLUSTER, 2, 10.0),
      subject("tie", WikiData.Kind.ENTITY, 2, 10.0), subject("small", WikiData.Kind.ENTITY, 1, 50.0));

    assertThat(WikiStage.candidates(subjects, 2, 10)).extracting(WikiData.Subject::id)
      .containsExactly("big", "code2", "mid", "tie");
    assertThat(WikiStage.candidates(subjects, 2, 2)).extracting(WikiData.Subject::id)
      .containsExactly("big", "code2");
  }

  @Test void outlineRelatedUsesCentroidNeighbours() {
    List<WikiData.Subject> pages = List.of(
      subject("a", WikiData.Kind.ENTITY, 5, 5.0), subject("b", WikiData.Kind.ENTITY, 5, 4.0),
      subject("c", WikiData.Kind.ENTITY, 5, 3.0), subject("d", WikiData.Kind.ENTITY, 5, 2.0),
      subject("e", WikiData.Kind.ENTITY, 5, 1.0));
    java.util.Map<String, float[]> centroids = java.util.Map.of(
      "a", new float[] {1f, 0f, 0f},
      "b", new float[] {0.9f, 0.1f, 0f},
      "c", new float[] {0.5f, 0.5f, 0f},
      "d", new float[] {0f, 0f, 1f},
      // Not a page: never a neighbour.
      "x", new float[] {1f, 0f, 0f});

    var related = WikiStage.related(pages, centroids);

    assertThat(related.get("a")).containsExactly("b", "c");
    assertThat(related.get("c")).containsExactly("b", "a");
    assertThat(related.get("d")).isEmpty();
    assertThat(related.get("e")).isEmpty();
  }

  private static WikiData.Subject subject(String id, WikiData.Kind kind, int support, double prior) {
    return new WikiData.Subject(id, kind, id, id, List.of(), "", List.of(), List.of(), List.of(), java.util.Set.of(),
      support, prior, 1, 0.0, WikiData.State.HIDDEN, null, "sig-" + id);
  }
}
