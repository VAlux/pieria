package dev.alvo.pieria.wiki;

import static org.assertj.core.api.Assertions.assertThat;

import dev.alvo.pieria.api.response.TemporalValidity;
import dev.alvo.pieria.api.response.WikiResponse.Card;
import dev.alvo.pieria.api.response.WikiResponse.Citation;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import java.time.Instant;
import dev.alvo.pieria.api.response.WikiResponse.Overview;
import dev.alvo.pieria.api.response.WikiResponse.TaskStarted;
import dev.alvo.pieria.task.TaskStatus;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WikiServiceTests {

  @TempDir Path temp;
  WikiFixture fx;
  HeldArticleGateway model = new HeldArticleGateway();

  @AfterEach void close() { fx.close(); }

  private void seeded() {
    fx = new WikiFixture(temp, model, true);
    fx.seedThreeTools();
    model.outlineReply = fx.outlineReply();
  }

  private Card page(Overview overview, String title) {
    return overview.sections().stream().flatMap(s -> s.pages().stream()).filter(c -> c.title().equals(title))
      .findFirst().orElseThrow();
  }

  private void await(UUID task) throws InterruptedException {
    for (int i = 0; i < 200; i++) {
      if (fx.tasks.find(task).orElseThrow().status() != TaskStatus.RUNNING) {
        assertThat(fx.tasks.find(task).orElseThrow().status()).isEqualTo(TaskStatus.SUCCEEDED);
        return;
      }
      Thread.sleep(50);
    }
    throw new AssertionError("task did not finish in time");
  }

  @Test void staleIsReportedWhenSubjectSignatureDiffersFromTheArticles() {
    seeded();
    fx.runStage(20);
    Overview before = fx.service.overview("wiki");
    assertThat(before.home().article()).isEqualTo("current");
    assertThat(page(before, "Kafka").article()).isEqualTo("current");

    // A new memory changes Kafka's signature once the subjects are resolved again; no article is written.
    fx.link("kafka", "zookeeper", "Kafka brokers elect a controller through Zookeeper");
    fx.runStage(0);

    Overview after = fx.service.overview("wiki");
    assertThat(page(after, "Kafka").article()).isEqualTo("stale");
    assertThat(page(after, "Redis").article()).isEqualTo("current");
    assertThat(after.home().article()).isEqualTo("stale");
    var status = fx.service.status("wiki");
    assertThat(status.stale()).isEqualTo(1);
    assertThat(status.current()).isEqualTo(2);
    assertThat(status.absent()).isZero();
    assertThat(status.glossary()).isEqualTo(1);
  }

  @Test void absentWhenNoArticleAndEmptyBeforeAnyOutline() {
    seeded();

    Overview none = fx.service.overview("wiki");
    assertThat(none.sections()).isEmpty();
    assertThat(none.outlineSource()).isNull();
    assertThat(none.home().article()).isEqualTo("absent");

    fx.runStage(0);
    Overview outlined = fx.service.overview("wiki");
    assertThat(outlined.outlineSource()).isEqualTo("model");
    assertThat(page(outlined, "Kafka").article()).isEqualTo("absent");
    assertThat(fx.service.status("wiki").absent()).isEqualTo(3);
  }

  @Test void writingIsReportedWhileAWriteTaskRuns() throws Exception {
    seeded();
    fx.runStage(0);
    String kafka = fx.id("kafka");
    model.hold = new CountDownLatch(1);

    TaskStarted started = fx.builds.write("wiki", kafka, null);

    assertThat(page(fx.service.overview("wiki"), "Kafka").article()).isEqualTo("writing");
    assertThat(page(fx.service.overview("wiki"), "Redis").article()).isEqualTo("absent");
    assertThat(fx.service.status("wiki").writing()).containsExactly(kafka);

    model.hold.countDown();
    await(started.taskId());
    assertThat(page(fx.service.overview("wiki"), "Kafka").article()).isEqualTo("current");
    assertThat(fx.service.status("wiki").writing()).isEmpty();
  }

  @Test void aPastValueIsCitedFromTheArticlesEvidenceOnceItIsNoLongerVisible() {
    seeded();
    fx.runStage(0);
    String kafka = fx.id("kafka");
    Memory old = fx.store.store(fx.profile, Memory.of(MemoryType.FACT, "Kafka ran on version 2", "s", "kafka-version", "{}")
      .withValidity(Instant.parse("2026-01-01T00:00:00Z"), null, "v2")).stored();
    Memory now = fx.store.store(fx.profile, Memory.of(MemoryType.FACT, "Kafka runs on version 3", "s", "kafka-version", "{}")
      .withValidity(Instant.parse("2026-02-01T00:00:00Z"), null, "v3")).stored();
    var ended = List.of(new WikiData.Validity(Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-02-01T00:00:00Z")));
    var article = new WikiData.Article("a1", kafka, "Kafka runs on version 3.[^E1] It ran on version 2.[^E2]",
      List.of(new WikiData.EvidenceItem("E1", now.id(), now.content(), "fact", "direct", List.of(), null),
        new WikiData.EvidenceItem("E2", old.id(), old.content(), "fact", "past", ended, null)),
      "sig", null, Instant.now());
    fx.store.writeWiki(w -> { w.saveArticle(fx.profile, article, List.of()); return null; });

    var citations = fx.service.page("wiki", kafka).citations();

    assertThat(citations).extracting(Citation::ref).containsExactly("E1", "E2");
    assertThat(citations.get(1).excerpt()).isEqualTo("Kafka ran on version 2");
    assertThat(citations.get(1).origin()).isEqualTo("past");
    assertThat(citations.get(1).validity()).extracting(TemporalValidity::validTo)
      .containsExactly(Instant.parse("2026-02-01T00:00:00Z"));
  }

  @Test void searchFusesTitleHitsWithTheSubjectsOfMatchingMemories() {
    seeded();
    fx.link("kafka", "zookeeper", "Brokers elect a controller through quorum voting");
    fx.runStage(0);

    List<Card> byContent = fx.service.search("wiki", "quorum", 20);
    assertThat(byContent).extracting(Card::title).containsExactlyInAnyOrder("Kafka", "Zookeeper");

    assertThat(fx.service.search("wiki", "redi", 20)).extracting(Card::title).contains("Redis");
    assertThat(fx.service.search("wiki", "\"( OR", 20)).isEmpty();
  }

  private WikiData.Article citing(String subjectId, Memory own, Memory a, Memory b) {
    var jira = new dev.alvo.pieria.api.response.MemoryOrigin("jira-a", "jira", "ACME-1", null, "untrusted");
    return new WikiData.Article("a1", subjectId, "x.[^E1][^E2][^E3]", List.of(
      new WikiData.EvidenceItem("E1", own.id(), own.content(), "fact", "direct", List.of(), null),
      new WikiData.EvidenceItem("E2", a.id(), a.content(), "fact", "direct", List.of(), jira),
      new WikiData.EvidenceItem("E3", b.id(), b.content(), "fact", "recall", List.of(), jira)),
      "sig", null, Instant.now());
  }

  private Memory fact(String content) {
    return fx.store.store(fx.profile, Memory.of(MemoryType.FACT, content, "s", null, "{}")).stored();
  }

  @Test void pageListsDistinctOutsideSourcesAndCitationsCarryThem() {
    seeded();
    fx.runStage(0);
    String kafka = fx.id("kafka");
    var article = citing(kafka, fact("Own note"), fact("Ticket one"), fact("Ticket two"));
    fx.store.writeWiki(w -> { w.saveArticle(fx.profile, article, List.of()); return null; });

    var page = fx.service.page("wiki", kafka);

    assertThat(page.outsideSources()).extracting(dev.alvo.pieria.api.response.MemoryOrigin::sourceId)
      .containsExactly("jira-a");
    assertThat(page.citations()).extracting(Citation::ref).containsExactly("E1", "E2", "E3");
    assertThat(page.citations().get(0).source()).isNull();
    assertThat(page.citations().get(1).source()).isNotNull();
  }

  @Test void anOutsidePastValueNoLongerVisibleKeepsItsSourceInCitationsAndOutsideSources() {
    seeded();
    fx.runStage(0);
    String kafka = fx.id("kafka");
    var jira = new dev.alvo.pieria.api.response.MemoryOrigin("jira-a", "jira", "ACME-1", null, "untrusted");
    Memory own = fact("Own note");
    var ended = List.of(new WikiData.Validity(Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-02-01T00:00:00Z")));
    var article = new WikiData.Article("a1", kafka, "x.[^E1][^E2]", List.of(
      new WikiData.EvidenceItem("E1", own.id(), own.content(), "fact", "direct", List.of(), null),
      new WikiData.EvidenceItem("E2", "gone-past", "Kafka ran on version 2", "fact", "past", ended, jira)),
      "sig", null, Instant.now());
    fx.store.writeWiki(w -> { w.saveArticle(fx.profile, article, List.of()); return null; });

    var page = fx.service.page("wiki", kafka);

    assertThat(page.citations().get(1).origin()).isEqualTo("past");
    assertThat(page.citations().get(1).source()).isEqualTo(jira);
    assertThat(page.outsideSources()).containsExactly(jira);
  }

  @Test void ownOnlyArticleHasNoOutsideSources() {
    seeded();
    fx.runStage(0);
    String kafka = fx.id("kafka");
    Memory m = fact("Own note");
    var article = new WikiData.Article("a1", kafka, "x.[^E1]",
      List.of(new WikiData.EvidenceItem("E1", m.id(), m.content(), "fact", "direct", List.of(), null)), "sig", null, Instant.now());
    fx.store.writeWiki(w -> { w.saveArticle(fx.profile, article, List.of()); return null; });

    assertThat(fx.service.page("wiki", kafka).outsideSources()).isEmpty();
  }
}
