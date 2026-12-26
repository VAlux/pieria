package dev.alvo.pieria.wiki;

import dev.alvo.pieria.api.response.WikiResponse;
import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.model.FakeModelGateway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Articles state the open disputes on their evidence, go stale when those change, and vanish when they state a wrong one. */
class WikiDisputeTests {
  @TempDir Path temp;
  private WikiFixture fx;
  private String kafka;
  private String member;

  @BeforeEach void setUp() {
    fx = new WikiFixture(temp, new FakeModelGateway(), true);
    fx.seedThreeTools();
    fx.model.outlineReply = fx.outlineReply();
    fx.runStage(20);
    kafka = fx.id("kafka");
    member = fx.jdbc.sql("SELECT id FROM memories WHERE content LIKE 'Redis keys expire%'").query(String.class).single();
  }

  @AfterEach void tearDown() { fx.close(); }

  private String counterpart(String content) {
    return fx.store.store(fx.profile, Memory.of(MemoryType.FACT, content, "s", null, "{}")).stored().id();
  }

  private String revision(String id) {
    return fx.store.selectedValidity(id, fx.store.temporalSnapshot(null, null)).getFirst().revisionId();
  }

  private Dispute dispute(String other) {
    return fx.store.openDispute(fx.profile, revision(member), revision(other), "Expiry differs").dispute();
  }

  private WikiResponse.Page page() { return fx.service.page("wiki", kafka); }

  @Test void aDisputeMakesTheArticleStaleWithANoticeUntilItIsRewrittenWithBothSides() {
    assertThat(page().card().article()).isEqualTo("current");
    assertThat(page().conflicts()).isNull();
    assertThat(fx.model.prompts).noneMatch(p -> p.contains("\"conflicts\""));

    dispute(counterpart("Session entries never lapse"));

    assertThat(page().card().article()).isEqualTo("stale");
    assertThat(page().body()).isNotBlank();
    assertThat(page().conflicts()).hasSize(1);

    fx.model.prompts.clear();
    fx.runStage(20);

    assertThat(page().card().article()).isEqualTo("current");
    assertThat(page().conflicts()).hasSize(1);
    String prompt = fx.model.prompts.stream().filter(p -> p.contains("\"conflicts\"")).findFirst().orElseThrow();
    assertThat(prompt).contains("Session entries never lapse", "Redis keys expire", "Expiry differs", "Never choose");
  }

  @Test void explainingHidesAnArticleThatStatedTheDispute() {
    Dispute opened = dispute(counterpart("Session entries never lapse"));
    fx.runStage(20);

    fx.store.explainDispute(fx.profile, opened.id(), opened.version().id(), "Another cluster");

    assertThat(page().body()).isNull();
    fx.model.prompts.clear();
    fx.runStage(20);
    assertThat(page().card().article()).isEqualTo("current");
    assertThat(page().conflicts()).isNull();
    assertThat(fx.model.prompts).isNotEmpty().noneMatch(p -> p.contains("Expiry differs"));
  }

  @Test void forgettingTheCounterpartHidesTheArticle() {
    String other = counterpart("Session entries never lapse");
    dispute(other);
    fx.runStage(20);

    fx.store.forgetMemory(fx.profile, other);

    assertThat(page().body()).isNull();
    assertThat(page().conflicts()).isNull();
    assertThat(fx.jdbc.sql("SELECT COUNT(*) FROM wiki_articles WHERE subject_id='" + kafka + "' AND body<>''").query(Integer.class).single()).isZero();
  }

  @Test void aRunWithNoChangeWritesNothing() {
    dispute(counterpart("Session entries never lapse"));
    fx.runStage(20);
    fx.model.prompts.clear();
    fx.runStage(20);
    assertThat(fx.model.prompts).isEmpty();
  }

  @Test void deletingTheProfileLeavesNoDisputeRows() {
    dispute(counterpart("Session entries never lapse"));
    fx.runStage(20);
    fx.store.deleteProfile(fx.profile);
    assertThat(fx.jdbc.sql("SELECT (SELECT COUNT(*) FROM disputes)+(SELECT COUNT(*) FROM wiki_article_disputes)"
      + "+(SELECT COUNT(*) FROM cluster_synthesis_disputes)").query(Integer.class).single()).isZero();
  }
}
