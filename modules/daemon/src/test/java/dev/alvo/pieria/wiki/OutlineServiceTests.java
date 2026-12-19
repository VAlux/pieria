package dev.alvo.pieria.wiki;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import dev.alvo.pieria.wiki.WikiData.Kind;
import dev.alvo.pieria.wiki.WikiData.Outline;
import dev.alvo.pieria.wiki.WikiData.Section;
import dev.alvo.pieria.wiki.WikiData.State;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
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

class OutlineServiceTests {
  @TempDir Path temp;
  HikariDataSource ds;
  MemoryStore store;
  String profile;
  FakeModelGateway model;
  OutlineService service;

  @BeforeEach void setup() {
    ds = new HikariDataSource();
    ds.setJdbcUrl("jdbc:sqlite:" + temp.resolve("wiki.db") + "?busy_timeout=10000&foreign_keys=on&transaction_mode=IMMEDIATE");
    ds.setMaximumPoolSize(4);
    ds.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(ds).load().migrate();
    var proxy = new ProxyFactory(new SqliteMemoryStore(JdbcClient.create(ds)));
    proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(ds), new AnnotationTransactionAttributeSource()));
    store = (MemoryStore) proxy.getProxy();
    profile = store.getOrCreateProfile("wiki").id();
    model = new FakeModelGateway();
    model.setServingRole(SlotRole.PRIMARY);
    var properties = new PieriaProperties(null, null, new PieriaProperties.Model(null, null, null), null, null, null);
    service = new OutlineService(store, model, EffectiveConfigResolver.withoutOverrides(properties));
  }

  @AfterEach void close() { ds.close(); }

  private static Subject page(String id) {
    return new Subject(id, Kind.ENTITY, "Page " + id, "Page " + id, List.of(), "tool", List.of(), List.of(), List.of(),
      Set.of("m-" + id), 5, 1.0, 1, 0.0, State.PAGE, null, "sig-" + id);
  }

  private static List<Subject> pages(int from, int to) {
    return IntStream.rangeClosed(from, to).mapToObj(i -> page("p" + i)).toList();
  }

  private static String reply(List<Subject> pages) {
    var ids = new ArrayList<String>();
    pages.forEach(p -> ids.add("\"" + p.id() + "\""));
    return "{\"sections\":[{\"title\":\"All\",\"subjects\":[" + String.join(",", ids) + "]}]}";
  }

  private void seed(List<Subject> pages, String source) {
    var ids = new LinkedHashSet<String>();
    pages.forEach(p -> ids.add(p.id()));
    var outline = new Outline(List.of(new Section("Stored", new ArrayList<>(ids), List.of())), ids, source, null,
      Instant.parse("2026-01-01T00:00:00Z"));
    store.writeWiki(w -> { w.saveOutline(profile, outline); return null; });
  }

  private Outline stored() { return store.readWiki(w -> w.outline(profile)).orElseThrow(); }

  @Test void firstRefreshCallsTheModelAndStoresSourceModel() {
    var pages = pages(1, 4);
    model.outlineReply = reply(pages);

    var result = service.refresh(profile, "wiki", pages, Map.of(), false);

    assertThat(result.action()).isEqualTo("model");
    assertThat(result.outline().source()).isEqualTo("model");
    assertThat(result.outline().generatedBy()).isNotNull();
    assertThat(result.outline().sections()).extracting(Section::title).containsExactly("All");
    assertThat(model.prompts).hasSize(1);
    assertThat(model.prompts.get(0)).contains("wiki").contains("p1");
    assertThat(stored()).isEqualTo(result.outline());
  }

  @Test void smallDriftReconcilesWithoutAModelCall() {
    var existing = pages(1, 10);
    seed(existing, "model");
    var now = new ArrayList<>(existing);
    now.add(page("p11"));

    var result = service.refresh(profile, "wiki", now, Map.of("p11", List.of("p3")), false);

    assertThat(result.action()).isEqualTo("kept");
    assertThat(model.prompts).isEmpty();
    assertThat(result.outline().sections().get(0).subjectIds()).contains("p11");
    // The page set the model saw stays the drift baseline.
    assertThat(result.outline().pageIds()).hasSize(10);
    assertThat(stored().sections().get(0).subjectIds()).contains("p11");
  }

  @Test void driftAboveThresholdRegenerates() {
    var existing = pages(1, 10);
    seed(existing, "model");
    var now = new ArrayList<>(existing.subList(3, 10));
    now.addAll(pages(11, 13));
    model.outlineReply = reply(now);

    var result = service.refresh(profile, "wiki", now, Map.of(), false);

    assertThat(result.action()).isEqualTo("model");
    assertThat(model.prompts).hasSize(1);
  }

  @Test void forceRegeneratesEvenWithoutDrift() {
    var existing = pages(1, 4);
    seed(existing, "model");
    model.outlineReply = reply(existing);

    assertThat(service.refresh(profile, "wiki", existing, Map.of(), true).action()).isEqualTo("model");
    assertThat(model.prompts).hasSize(1);
  }

  @Test void modelFailureKeepsThePreviousOutline() {
    var existing = pages(1, 4);
    seed(existing, "model");
    var now = new ArrayList<>(existing.subList(0, 3));
    now.addAll(pages(5, 6));
    model.outlineReply = null;

    var result = service.refresh(profile, "wiki", now, Map.of("p5", List.of("p1")), false);

    assertThat(result.action()).isEqualTo("kept");
    assertThat(result.outline().source()).isEqualTo("model");
    assertThat(result.outline().sections()).extracting(Section::title).containsExactly("Stored", "Other topics");
    assertThat(result.outline().sections().get(0).subjectIds()).containsExactly("p1", "p2", "p3", "p5");
    assertThat(result.outline().sections().get(1).subjectIds()).containsExactly("p6");
  }

  @Test void invalidModelOutputIsTreatedAsAFailure() {
    var pages = pages(1, 4);
    model.outlineReply = "not json";

    var result = service.refresh(profile, "wiki", pages, Map.of(), false);

    assertThat(result.action()).isEqualTo("fallback");
  }

  @Test void modelFailureWithoutAPreviousOutlineUsesTheFallback() {
    var pages = pages(1, 3);
    model.outlineReply = null;

    var result = service.refresh(profile, "wiki", pages, Map.of(), false);

    assertThat(result.action()).isEqualTo("fallback");
    assertThat(result.outline().source()).isEqualTo("fallback");
    assertThat(result.outline().generatedBy()).isNull();
    assertThat(result.outline().sections()).extracting(Section::title).containsExactly("Topics");
    assertThat(stored().source()).isEqualTo("fallback");
  }

  @Test void fallbackOutlineIsOneTopicsSection() {
    var pages = List.of(
      new Subject("low", Kind.CLUSTER, "Low", "Low", List.of(), "", List.of(), List.of(), List.of(), Set.of("m1"), 5, 1.0,
        1, 0.0, State.PAGE, null, "sig-low"),
      new Subject("high", Kind.CODE, "High", "High", List.of(), "", List.of(), List.of(), List.of(), Set.of("m2"), 5, 9.0,
        1, 0.0, State.PAGE, null, "sig-high"),
      new Subject("mid", Kind.ENTITY, "Mid", "Mid", List.of(), "person", List.of(), List.of(), List.of(), Set.of("m3"), 5,
        4.0, 1, 0.0, State.PAGE, null, "sig-mid"));
    model.outlineReply = null;

    var result = service.refresh(profile, "wiki", pages, Map.of(), false);

    assertThat(result.outline().sections()).extracting(Section::title).containsExactly("Topics");
    assertThat(result.outline().sections().getFirst().subjectIds()).containsExactly("high", "mid", "low");
    assertThat(result.outline().sections().getFirst().sections()).isEmpty();
  }

  @Test void noPagesMakesNoModelCall() {
    var result = service.refresh(profile, "wiki", List.of(), Map.of(), false);

    assertThat(result.action()).isEqualTo("fallback");
    assertThat(result.outline().sections()).isEmpty();
    assertThat(model.prompts).isEmpty();
  }

  @Test void aModelCallThatOutlivesTheTimeoutIsTreatedAsAFailure() {
    var slow = new FakeModelGateway() {
      @Override public String writeWikiOutline(String prompt) {
        try {
          Thread.sleep(10_000);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return super.writeWikiOutline(prompt);
      }
    };
    var pages = pages(1, 3);
    slow.outlineReply = reply(pages);
    var properties = new PieriaProperties(null, null, new PieriaProperties.Model(null, null, null), null, null, null);
    var wiki = new WikiProperties(true, 5, 200, 20, 12000, 3000, 1, 0.2, 30, 300, 40, 30);
    var bounded = new OutlineService(store, slow, new EffectiveConfigResolver(properties, null, wiki));
    long started = System.nanoTime();

    var result = bounded.refresh(profile, "wiki", pages, Map.of(), false);

    assertThat(result.action()).isEqualTo("fallback");
    assertThat(java.time.Duration.ofNanos(System.nanoTime() - started)).isLessThan(java.time.Duration.ofSeconds(5));
    assertThat(stored().source()).isEqualTo("fallback");
  }

  @Test void reconcilingKeepsThePageSetTheModelSawAsTheDriftBaseline() {
    var existing = pages(1, 10);
    seed(existing, "model");
    var now = new ArrayList<>(existing);

    for (int i = 11; i <= 12; i++) {
      now.add(page("p" + i));
      assertThat(service.refresh(profile, "wiki", now, Map.of(), false).action()).isEqualTo("kept");
      assertThat(stored().pageIds()).hasSize(10).doesNotContain("p" + i);
    }
    // 10 of 13 pages in common is a drift of 0.23 from what the model saw, though each step was small.
    now.add(page("p13"));
    model.outlineReply = reply(now);

    assertThat(service.refresh(profile, "wiki", now, Map.of(), false).action()).isEqualTo("model");
    assertThat(stored().pageIds()).hasSize(13);
  }

  @Test void aFallbackOutlineIsReplacedByTheModelOnTheNextRefresh() {
    var existing = pages(1, 4);
    seed(existing, "fallback");
    model.outlineReply = reply(existing);

    var result = service.refresh(profile, "wiki", existing, Map.of(), false);

    assertThat(result.action()).isEqualTo("model");
    assertThat(stored().source()).isEqualTo("model");
  }

  @Test void aFallbackOutlineStaysAFreshFallbackWhileTheModelIsDown() {
    var existing = pages(1, 3);
    seed(existing, "fallback");
    model.outlineReply = null;

    var result = service.refresh(profile, "wiki", existing, Map.of(), false);

    assertThat(result.action()).isEqualTo("fallback");
    assertThat(model.prompts).hasSize(1);
    assertThat(stored().sections()).extracting(Section::title).containsExactly("Topics");
  }

  @Test void theOutlinePromptDropsTheLowestPriorPagesUntilItFitsTheInputBudget() {
    List<Subject> many = IntStream.rangeClosed(1, 40).mapToObj(i -> new Subject("p" + i, Kind.ENTITY,
      "A long page title that takes up room in the prompt, number " + i + " ".repeat(60), "A long page title that takes up room in the prompt, number " + i + " ".repeat(60), List.of(), "tool",
      List.of(), List.of(), List.of(), Set.of("m-p" + i), 5, 100 - i, 1, 0.0, State.PAGE, null, "sig-p" + i)).toList();
    model.outlineReply = reply(many);
    var properties = new PieriaProperties(null, null, new PieriaProperties.Model(null, null, null), null, null, null);
    var wiki = new WikiProperties(true, 5, 200, 20, 1000, 3000, 30, 0.2, 30, 300, 40, 30);
    var budgeted = new OutlineService(store, model, new EffectiveConfigResolver(properties, null, wiki));

    var result = budgeted.refresh(profile, "wiki", many, Map.of(), false);

    String prompt = model.prompts.getFirst();
    assertThat(dev.alvo.pieria.tools.Tokens.estimate(prompt)).isLessThanOrEqualTo(1000);
    assertThat(prompt).contains("\"p1\"").doesNotContain("\"p40\"");
    assertThat(result.action()).isEqualTo("model");
    assertThat(result.outline().pageIds()).hasSize(40);
    assertThat(result.outline().sections().stream().flatMap(s -> s.subjectIds().stream())).hasSize(40);
  }
}
