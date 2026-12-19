package dev.alvo.pieria.api.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.alvo.pieria.api.error.GlobalExceptionHandler;
import dev.alvo.pieria.model.slots.TestSlots;
import dev.alvo.pieria.task.TaskStatus;
import dev.alvo.pieria.wiki.WikiFixture;
import dev.alvo.pieria.wiki.HeldArticleGateway;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

class WikiControllerTests {
  private static final String BASE = "/v1/profiles/wiki/wiki";

  @TempDir Path temp;
  WikiFixture fx;
  HeldArticleGateway model = new HeldArticleGateway();
  MockMvc mvc;

  @AfterEach void close() { fx.close(); }

  private void start(boolean enabled) {
    fx = new WikiFixture(temp, model, TestSlots.of(null, null, null), enabled);
    mvc = MockMvcBuilders.standaloneSetup(new WikiController(fx.service, fx.builds))
      .setControllerAdvice(new GlobalExceptionHandler()).build();
  }

  private void seeded() {
    start(true);
    fx.seedThreeTools();
    fx.link("kafka", "zookeeper", "Brokers elect a controller through quorum voting");
    fx.link("alpha", "beta", "Alpha and beta only ever appear together");
    model.outlineReply = fx.outlineReply();
  }

  private void await(String taskId) throws Exception {
    UUID id = UUID.fromString(taskId);
    for (int i = 0; i < 200; i++) {
      if (fx.tasks.find(id).orElseThrow().status() != TaskStatus.RUNNING) {
        assertThat(fx.tasks.find(id).orElseThrow().status()).isEqualTo(TaskStatus.SUCCEEDED);
        return;
      }
      Thread.sleep(50);
    }
    throw new AssertionError("task did not finish in time");
  }

  private String taskId(String body) {
    return JsonMapper.builder().build().readTree(body).get("taskId").asString();
  }

  @Test void overviewReturnsHomeAndNestedSectionsWithArticleStates() throws Exception {
    seeded();
    model.outlineReply = "{\"sections\":[{\"title\":\"Infra\",\"subjects\":[\"" + fx.id("kafka")
      + "\"],\"sections\":[{\"title\":\"Stores\",\"subjects\":[\"" + fx.id("postgres") + "\",\"" + fx.id("redis")
      + "\"]}]}]}";
    fx.runStage(1);

    mvc.perform(get(BASE))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.enabled", is(true)))
      .andExpect(jsonPath("$.outlineSource", is("model")))
      .andExpect(jsonPath("$.home.id", is("home")))
      .andExpect(jsonPath("$.home.title", is("Home")))
      .andExpect(jsonPath("$.home.kind", is("home")))
      .andExpect(jsonPath("$.home.support", is(3)))
      .andExpect(jsonPath("$.home.article", is("current")))
      .andExpect(jsonPath("$.sections[0].title", is("Infra")))
      .andExpect(jsonPath("$.sections[0].pages[0].title", is("Kafka")))
      .andExpect(jsonPath("$.sections[0].pages[0].article", is("current")))
      .andExpect(jsonPath("$.sections[0].pages[0].generatedBy.role", is("primary")))
      .andExpect(jsonPath("$.sections[0].sections[0].title", is("Stores")))
      .andExpect(jsonPath("$.sections[0].sections[0].pages", hasSize(2)))
      .andExpect(jsonPath("$.sections[0].sections[0].pages[0].article", is("absent")));
    mvc.perform(get(BASE + "/status"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.subjects").isNumber())
      .andExpect(jsonPath("$.pages", is(3)))
      .andExpect(jsonPath("$.glossary", is(1)))
      .andExpect(jsonPath("$.current", is(1)))
      .andExpect(jsonPath("$.absent", is(2)))
      .andExpect(jsonPath("$.stale", is(0)))
      .andExpect(jsonPath("$.writing", hasSize(0)));
  }

  private static String decision(String id, String action, String into, String reason) {
    return "{\"id\":\"" + id + "\",\"action\":\"" + action + "\""
      + (into == null ? "" : ",\"into\":\"" + into + "\"") + ",\"reason\":\"" + reason + "\"}";
  }

  @Test void curationEndpointListsDecisionsWithReasonsByPrior() throws Exception {
    start(true);
    fx.seedThreeTools();
    String kafka = fx.id("kafka");
    model.curationReply = "{\"decisions\":[" + decision(kafka, "topic", null, "central")
      + "," + decision(fx.id("postgres"), "merge", kafka, "same family")
      + "," + decision(fx.id("redis"), "drop", null, "too thin") + "]}";
    model.outlineReply = "{\"sections\":[{\"title\":\"Infra\",\"subjects\":[\"" + kafka + "\"]}]}";
    fx.runStage(0);

    mvc.perform(get(BASE + "/curation"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.entries", hasSize(3)))
      .andExpect(jsonPath("$.entries[0].title", is("Kafka")))
      .andExpect(jsonPath("$.entries[0].action", is("topic")))
      .andExpect(jsonPath("$.entries[0].reason", is("central")))
      .andExpect(jsonPath("$.entries[0].waiting", is(false)))
      .andExpect(jsonPath("$.entries[?(@.action == 'merge')].intoTitle").value(org.hamcrest.Matchers.contains("Kafka")))
      .andExpect(jsonPath("$.entries[?(@.action == 'merge')].reason").value(org.hamcrest.Matchers.contains("same family")))
      .andExpect(jsonPath("$.entries[?(@.action == 'drop')].reason").value(org.hamcrest.Matchers.contains("too thin")));
  }

  @Test void aRenamedTopicShowsItsDecidedTitleAndItsRawName() throws Exception {
    start(true);
    fx.seedThreeTools();
    String kafka = fx.id("kafka");
    model.curationReply = "{\"decisions\":[{\"id\":\"" + kafka + "\",\"action\":\"topic\",\"title\":\"Event log\"},"
      + decision(fx.id("postgres"), "topic", null, "central") + "," + decision(fx.id("redis"), "topic", null, "central") + "]}";
    model.outlineReply = fx.outlineReply();
    fx.runStage(0);

    mvc.perform(get(BASE + "/curation"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.entries[?(@.id == '" + kafka + "')].title").value(org.hamcrest.Matchers.contains("Event log")))
      .andExpect(jsonPath("$.entries[?(@.id == '" + kafka + "')].name").value(org.hamcrest.Matchers.contains("Kafka")))
      .andExpect(jsonPath("$.entries[?(@.title == 'Redis')].name").value(org.hamcrest.Matchers.contains("Redis")));
  }

  @Test void anUndecidedCandidateIsWaiting() throws Exception {
    start(true);
    fx.seedThreeTools();
    // The curator accepts a reply that covers most of a batch; Redis is left out.
    model.curationReply = "{\"decisions\":[" + decision(fx.id("kafka"), "topic", null, "central")
      + "," + decision(fx.id("postgres"), "topic", null, "central") + "]}";
    model.outlineReply = fx.outlineReply();
    fx.runStage(0);

    mvc.perform(get(BASE + "/curation"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.entries[?(@.title == 'Redis')].waiting").value(org.hamcrest.Matchers.contains(true)))
      .andExpect(jsonPath("$.entries[?(@.title == 'Redis')].action").value(org.hamcrest.Matchers.contains(nullValue())))
      .andExpect(jsonPath("$.entries[?(@.title == 'Kafka')].waiting").value(org.hamcrest.Matchers.contains(false)));
  }

  @Test void curationIsEmptyWhenTheWikiIsDisabled() throws Exception {
    start(false);

    mvc.perform(get(BASE + "/curation")).andExpect(status().isOk()).andExpect(jsonPath("$.entries", hasSize(0)));
  }

  @Test void curationShowsWhatEachSubjectBecame() throws Exception {
    start(true);
    fx.seedThreeTools();
    String kafka = fx.id("kafka");
    model.curationReply = "{\"decisions\":[" + decision(kafka, "topic", null, "central")
      + "," + decision(fx.id("postgres"), "child", kafka, "part of it")
      + "," + decision(fx.id("redis"), "merge", kafka, "same family") + "]}";
    model.outlineReply = "{\"sections\":[{\"title\":\"Infra\",\"subjects\":[\"" + kafka + "\"]}]}";
    fx.runStage(0);

    mvc.perform(get(BASE + "/curation"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.entries[?(@.title == 'Kafka')].state").value(org.hamcrest.Matchers.contains("page")))
      .andExpect(jsonPath("$.entries[?(@.title == 'Kafka')].parentId").value(org.hamcrest.Matchers.contains(nullValue())))
      .andExpect(jsonPath("$.entries[?(@.title == 'Postgres')].state").value(org.hamcrest.Matchers.contains("glossary")))
      .andExpect(jsonPath("$.entries[?(@.title == 'Postgres')].parentId").value(org.hamcrest.Matchers.contains(kafka)))
      .andExpect(jsonPath("$.entries[?(@.title == 'Postgres')].parentTitle").value(org.hamcrest.Matchers.contains("Kafka")))
      .andExpect(jsonPath("$.entries[?(@.title == 'Redis')].state").value(org.hamcrest.Matchers.contains("hidden")));
  }

  @Test void aStaleOrDanglingDecisionIsWaiting() throws Exception {
    start(true);
    fx.seedThreeTools();
    String kafka = fx.id("kafka");
    String postgres = fx.id("postgres");
    model.curationReply = "{\"decisions\":[" + decision(kafka, "topic", null, "central")
      + "," + decision(postgres, "topic", null, "central") + "," + decision(fx.id("redis"), "topic", null, "central") + "]}";
    model.outlineReply = fx.outlineReply();
    fx.runStage(0);
    var stored = fx.store.<java.util.Map<String, dev.alvo.pieria.wiki.WikiData.Decision>>readWiki(w -> w.decisions(fx.profile));
    var old = stored.get(kafka);
    var dangling = stored.get(postgres);
    fx.store.writeWiki(w -> {
      w.saveDecisions(fx.profile, java.util.List.of(
        new dev.alvo.pieria.wiki.WikiData.Decision(kafka, old.action(), old.title(), null, old.reason(), old.support(),
          old.namesHash(), java.time.Instant.now().minus(java.time.Duration.ofDays(31)), old.generatedBy()),
        new dev.alvo.pieria.wiki.WikiData.Decision(postgres, "merge", null, "gone", dangling.reason(),
          dangling.support(), dangling.namesHash(), java.time.Instant.now(), dangling.generatedBy())));
      return null;
    });

    mvc.perform(get(BASE + "/curation"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.entries[?(@.title == 'Kafka')].waiting").value(org.hamcrest.Matchers.contains(true)))
      .andExpect(jsonPath("$.entries[?(@.title == 'Kafka')].action").value(org.hamcrest.Matchers.contains("topic")))
      .andExpect(jsonPath("$.entries[?(@.title == 'Postgres')].waiting").value(org.hamcrest.Matchers.contains(true)))
      .andExpect(jsonPath("$.entries[?(@.title == 'Redis')].waiting").value(org.hamcrest.Matchers.contains(false)));
  }

  @Test void disabledWikiReturns409OnBuildAndWriteAndEnabledFalseOnReads() throws Exception {
    start(false);

    mvc.perform(get(BASE)).andExpect(status().isOk()).andExpect(jsonPath("$.enabled", is(false)))
      .andExpect(jsonPath("$.sections", hasSize(0)));
    mvc.perform(get(BASE + "/status")).andExpect(jsonPath("$.enabled", is(false)));
    mvc.perform(get(BASE + "/search").param("q", "kafka")).andExpect(status().isOk())
      .andExpect(jsonPath("$", hasSize(0)));
    mvc.perform(post(BASE + "/build")).andExpect(status().isConflict()).andExpect(jsonPath("$.code", is("wiki_disabled")));
    mvc.perform(post(BASE + "/pages/home/write")).andExpect(status().isConflict())
      .andExpect(jsonPath("$.code", is("wiki_disabled")));
  }

  @Test void pageReturnsMarkdownCitationsGlossaryRelatedAndParent() throws Exception {
    seeded();
    fx.runStage(20);

    mvc.perform(get(BASE + "/pages/" + fx.id("kafka")))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.card.title", is("Kafka")))
      .andExpect(jsonPath("$.card.article", is("current")))
      .andExpect(jsonPath("$.body").value(org.hamcrest.Matchers.startsWith("Lead sentence.")))
      .andExpect(jsonPath("$.writtenAt").isNotEmpty())
      .andExpect(jsonPath("$.citations", hasSize(2)))
      .andExpect(jsonPath("$.citations[0].ref", is("E1")))
      .andExpect(jsonPath("$.citations[0].type", is("fact")))
      .andExpect(jsonPath("$.citations[0].origin", is("direct")))
      .andExpect(jsonPath("$.citations[0].excerpt").isNotEmpty())
      .andExpect(jsonPath("$.citations[0].validity").isArray())
      .andExpect(jsonPath("$.glossary[0].title", is("Zookeeper")))
      .andExpect(jsonPath("$.related[?(@.title == 'Postgres')]").exists())
      .andExpect(jsonPath("$.parent", nullValue()));
    mvc.perform(get(BASE + "/pages/home")).andExpect(status().isOk())
      .andExpect(jsonPath("$.card.id", is("home"))).andExpect(jsonPath("$.body").isNotEmpty());
  }

  @Test void glossaryOrHiddenSubjectPageReturns200WithNoBodyAndItsParent() throws Exception {
    seeded();
    fx.runStage(20);

    mvc.perform(get(BASE + "/pages/" + fx.id("zookeeper")))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.body", nullValue()))
      .andExpect(jsonPath("$.parent.title", is("Kafka")))
      .andExpect(jsonPath("$.card.kind", is("entity")));
    mvc.perform(get(BASE + "/pages/" + fx.id("alpha")))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.body", nullValue()))
      .andExpect(jsonPath("$.parent", nullValue()));
  }

  @Test void writingAGlossaryOrHiddenSubjectOrHomeWithoutAnOutlineIs409() throws Exception {
    seeded();
    mvc.perform(post(BASE + "/pages/home/write")).andExpect(status().isConflict())
      .andExpect(jsonPath("$.code", is("no_outline")));
    fx.runStage(0);

    mvc.perform(get(BASE + "/pages/" + fx.id("zookeeper"))).andExpect(jsonPath("$.state", is("glossary")));
    mvc.perform(get(BASE + "/pages/" + fx.id("alpha"))).andExpect(jsonPath("$.state", is("hidden")));
    mvc.perform(get(BASE + "/pages/" + fx.id("kafka"))).andExpect(jsonPath("$.state", is("page")));
    mvc.perform(get(BASE + "/pages/home")).andExpect(jsonPath("$.state", is("page")));
    for (String subject : new String[] {fx.id("zookeeper"), fx.id("alpha")}) {
      mvc.perform(post(BASE + "/pages/" + subject + "/write")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code", is("not_a_page")));
    }
    // The stage's curation and outline calls only: no write was started.
    assertThat(model.prompts).hasSize(2);
    assertThat(fx.builds.writing(fx.profile)).isEmpty();
  }

  @Test void unknownSubjectIs404() throws Exception {
    seeded();
    fx.runStage(0);

    mvc.perform(get(BASE + "/pages/nope")).andExpect(status().isNotFound())
      .andExpect(jsonPath("$.code", is("subject_not_found")));
    mvc.perform(post(BASE + "/pages/nope/write")).andExpect(status().isNotFound());
    mvc.perform(get("/v1/profiles/missing/wiki")).andExpect(status().isNotFound());
  }

  @Test void writeReturns202AndASecondWriteForTheSameSubjectJoinsTheRunningTask() throws Exception {
    seeded();
    fx.runStage(0);
    model.hold = new CountDownLatch(1);

    String first = mvc.perform(post(BASE + "/pages/" + fx.id("kafka") + "/write"))
      .andExpect(status().isAccepted())
      .andExpect(jsonPath("$.alreadyRunning", is(false)))
      .andReturn().getResponse().getContentAsString();
    mvc.perform(post(BASE + "/pages/" + fx.id("kafka") + "/write").contentType(MediaType.APPLICATION_JSON).content("{}"))
      .andExpect(status().isAccepted())
      .andExpect(jsonPath("$.alreadyRunning", is(true)))
      .andExpect(jsonPath("$.taskId", is(taskId(first))));
    // Another subject is its own task.
    mvc.perform(post(BASE + "/pages/" + fx.id("redis") + "/write"))
      .andExpect(jsonPath("$.alreadyRunning", is(false)));

    model.hold.countDown();
    await(taskId(first));
    assertThat(fx.store.<java.util.Optional<?>>readWiki(w -> w.currentArticle(fx.profile, fx.id("kafka")))).isPresent();
  }

  @Test void writeWithUseFallbackWithoutAFallbackIs409NoFallback() throws Exception {
    seeded();
    fx.runStage(0);

    mvc.perform(post(BASE + "/pages/" + fx.id("kafka") + "/write").contentType(MediaType.APPLICATION_JSON)
        .content("{\"use\":\"fallback\"}"))
      .andExpect(status().isConflict()).andExpect(jsonPath("$.code", is("no_fallback")));
    mvc.perform(post(BASE + "/pages/" + fx.id("kafka") + "/write").contentType(MediaType.APPLICATION_JSON)
        .content("{\"use\":\"nonsense\"}"))
      .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code", is("invalid_use")));
  }

  @Test void buildRejectsArticlesOutside0To500With400() throws Exception {
    seeded();

    for (String bad : new String[] {"-1", "501"}) {
      mvc.perform(post(BASE + "/build").param("articles", bad)).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code", is("invalid_articles")));
    }
    String started = mvc.perform(post(BASE + "/build").param("articles", "0")).andExpect(status().isAccepted())
      .andExpect(jsonPath("$.alreadyRunning", is(false))).andReturn().getResponse().getContentAsString();
    await(taskId(started));
    var result = fx.tasks.find(UUID.fromString(taskId(started))).orElseThrow().result();
    assertThat(result.get("written").asInt()).isZero();
    // Kafka, Postgres and Redis were each sent for a decision.
    assertThat(result.get("curated").asInt()).isEqualTo(3);
    assertThat(fx.store.<java.util.Optional<?>>readWiki(w -> w.outline(fx.profile))).isPresent();
  }

  @Test void buildTaskResultReportsWhyCurationStopped() throws Exception {
    seeded();
    model.curationFailure = true;

    String started = mvc.perform(post(BASE + "/build").param("articles", "0")).andExpect(status().isAccepted())
      .andReturn().getResponse().getContentAsString();
    await(taskId(started));

    var result = fx.tasks.find(UUID.fromString(taskId(started))).orElseThrow().result();
    assertThat(result.get("pages").asInt()).isZero();
    assertThat(result.get("stopped").asString()).isEqualTo("model-unavailable");
  }

  @Test void buildWithForceRegeneratesAnOutlineThatHasNotDrifted() throws Exception {
    seeded();
    fx.runStage(0);
    // One curation call and one outline call.
    assertThat(model.prompts).hasSize(2);

    await(taskId(mvc.perform(post(BASE + "/build").param("articles", "0")).andExpect(status().isAccepted())
      .andReturn().getResponse().getContentAsString()));
    assertThat(model.prompts).hasSize(2);

    // Force asks about every candidate again and regenerates the outline.
    await(taskId(mvc.perform(post(BASE + "/build").param("articles", "0").param("force", "true"))
      .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString()));
    assertThat(model.prompts).hasSize(4);
    assertThat(model.prompts.get(2)).startsWith("You are choosing the topics");
  }

  @Test void searchMatchesAliasesAndSubjectsOfMatchingMemoriesLimit50() throws Exception {
    seeded();
    fx.runStage(0);

    mvc.perform(get(BASE + "/search").param("q", "quorum"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$", hasSize(2)))
      .andExpect(jsonPath("$[?(@.title == 'Kafka')]").exists())
      .andExpect(jsonPath("$[?(@.title == 'Zookeeper')]").exists());
    mvc.perform(get(BASE + "/search").param("q", "redi")).andExpect(jsonPath("$[0].title", is("Redis")));
    mvc.perform(get(BASE + "/search").param("q", "quorum").param("limit", "1")).andExpect(jsonPath("$", hasSize(1)));
    mvc.perform(get(BASE + "/search").param("q", "quorum").param("limit", "50")).andExpect(status().isOk());
    mvc.perform(get(BASE + "/search").param("q", "quorum").param("limit", "51")).andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.code", is("invalid_limit")));
    mvc.perform(get(BASE + "/search").param("q", "quorum").param("limit", "0")).andExpect(status().isBadRequest());
    mvc.perform(get(BASE + "/search").param("q", "  ")).andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.code", is("invalid_query")));
    mvc.perform(get(BASE + "/search").param("q", "x".repeat(1001))).andExpect(status().isBadRequest());
    mvc.perform(get(BASE + "/search").param("q", "\"( AND *")).andExpect(status().isOk());
  }
}
