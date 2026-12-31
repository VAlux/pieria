package dev.alvo.pieria.retrieval;

import dev.alvo.pieria.api.controller.CodeController;
import dev.alvo.pieria.api.controller.ContextController;
import dev.alvo.pieria.api.controller.FolderLinkController;
import dev.alvo.pieria.api.error.GlobalExceptionHandler;
import dev.alvo.pieria.code.CodeIndexingService;
import dev.alvo.pieria.code.CodeIndexingService.SourceFile;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.TraceProperties;
import dev.alvo.pieria.config.VerifyMode;
import dev.alvo.pieria.dispute.DisputeFixture;
import dev.alvo.pieria.domain.freshness.Dependency.Kind;
import dev.alvo.pieria.domain.memory.SourceFilter;
import dev.alvo.pieria.freshness.FolderLinkService;
import dev.alvo.pieria.freshness.FreshnessService;
import dev.alvo.pieria.ingestion.IngestProgressListener;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.storage.SqliteCodeIndexStore;
import dev.alvo.pieria.usage.UsageService;
import dev.alvo.pieria.wiki.WikiTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** What a person tied to a file or a folder, from the link to the answer, over real storage and a real scan. */
class PathContextTests {
  private static final String FILE = "app/src/Temporal.java";
  private static final String SIBLING = "app/src/Other.java";
  private final ObjectMapper json = new ObjectMapper();
  private final AtomicInteger embeddings = new AtomicInteger();
  @TempDir Path temp;
  private DisputeFixture fx;
  private FreshnessService freshness;
  private CodeIndexingService indexing;
  private MockMvc mvc;
  private String repository;

  @BeforeEach void setUp() throws Exception {
    fx = new DisputeFixture(temp);
    freshness = new FreshnessService(fx.store);
    var code = new SqliteCodeIndexStore(fx.jdbc);
    indexing = new CodeIndexingService(fx.store, code, List.of(), fx.transactions);
    var props = new PieriaProperties(null, null, null, new PieriaProperties.Ingestion(10000, 2, 4, VerifyMode.ALWAYS,
      1, 0, 0, false, 3, 3, 32, 5, false, 5000, true, 0.70), WikiTestSupport.retrieval(), null);
    var model = new FakeModelGateway() {
      @Override public float[] embed(String text) {
        embeddings.incrementAndGet();
        return super.embed(text);
      }
    };
    var retrieval = new RetrievalService(fx.store, model, new DeterministicQueryAnalyzer(), code,
      EffectiveConfigResolver.withoutOverrides(props), TraceProperties.defaults());
    mvc = MockMvcBuilders.standaloneSetup(
      new ContextController(new ContextService(fx.store, code, retrieval, mock(UsageService.class), Clock.systemUTC())),
      new FolderLinkController(new FolderLinkService(fx.store)),
      new CodeController(indexing, null, null, json, null, null)).setControllerAdvice(new GlobalExceptionHandler()).build();
    repository = scan("one", "v1", FILE, SIBLING, "web/main.ts");
  }

  @AfterEach void tearDown() { fx.close(); }

  /** Scans a checkout named {@code folder} and returns its id, read the way a client reads it. */
  private String scan(String folder, String body, String... files) throws Exception {
    Path root = Files.createDirectories(temp.resolve(folder));
    indexing.indexRepository("work", root, null, Stream.of(files).map(f -> new SourceFile(f, "java", null, f + " " + body)).toList(),
      false, IngestProgressListener.noop());
    for (JsonNode found : read(mvc.perform(get("/v1/profiles/work/code/repositories"))).path("repositories")) {
      if (found.path("root").asString().equals(root.toRealPath().toString())) return found.path("repositoryId").asString();
    }
    throw new AssertionError("not listed");
  }

  private JsonNode read(ResultActions actions) throws Exception {
    return json.readTree(actions.andReturn().getResponse().getContentAsByteArray());
  }

  private void tie(String memory, String file, String checkout) {
    var target = freshness.targets("work", file, null, SourceFilter.NONE).stream()
      .filter(t -> t.kind() == Kind.CODE_FILE && t.container().equals(checkout)).findFirst().orElseThrow();
    freshness.attach("work", memory, fx.revision(memory), target.ref());
  }

  private ResultActions tieFolder(String memory, String folder) throws Exception {
    return mvc.perform(post("/v1/profiles/work/memories/" + memory + "/folders").contentType("application/json")
      .content(json.writeValueAsString(Map.of("revisionId", fx.revision(memory), "path", folder))));
  }

  private ResultActions send(Map<String, Object> body) throws Exception {
    return mvc.perform(post("/v1/profiles/work/context").contentType("application/json").content(json.writeValueAsString(body)));
  }

  private Map<String, Object> file(String... paths) {
    return new TreeMap<>(Map.of("mode", "file", "repositoryId", repository, "paths", List.of(paths), "tokenBudget", 600));
  }

  private String text(Map<String, Object> body) throws Exception {
    return read(send(body).andExpect(status().isOk())).path("text").asString();
  }

  private List<String> reasons(Map<String, Object> body) throws Exception {
    List<String> reasons = new ArrayList<>();
    read(send(body).andExpect(status().isOk())).path("pieces").forEach(piece -> reasons.add(piece.path("reason").asString()));
    return reasons;
  }

  @Test void whatIsTiedToAFileComesWithoutAnyModelCall() throws Exception {
    String decision = fx.own("Backfilled transcripts need the speaking date");
    fx.own("Temporal.java holds app/src code nobody tied to it");
    tie(decision, FILE, repository);
    assertThat(text(file(FILE))).contains("speaking date").doesNotContain("nobody tied");
    assertThat(text(file(SIBLING))).isEmpty();
    assertThat(text(Map.of("paths", List.of(FILE)))).as("without a mode").contains("speaking date");
    assertThat(embeddings).hasValue(0);
  }

  @Test void theFileComesFirstThenTheNearestFolder() throws Exception {
    String app = fx.own("Everything in app is reviewed twice"), src = fx.own("Sources in src stay free of Spring");
    String file = fx.own("Temporal resolves dates");
    tieFolder(app, "app").andExpect(status().isCreated());
    tieFolder(src, "app/src").andExpect(status().isCreated());
    tieFolder(src, "app/src").andExpect(status().isOk());
    tie(file, FILE, repository);
    assertThat(text(file(FILE))).containsSubsequence("resolves dates", "free of Spring", "reviewed twice");
    assertThat(reasons(file(FILE))).containsExactly("linked_file", "linked_folder", "linked_folder");
    assertThat(text(file("app/srcs/New.java"))).as("a folder is matched by whole names").contains("reviewed twice").doesNotContain("Spring");
    assertThat(text(file("web/main.ts"))).isEmpty();
  }

  @Test void aFolderLinkIsListedRemovedAndEndedByACorrection() throws Exception {
    String memory = fx.own("Sources stay free of Spring");
    tieFolder(memory, "app/src");
    JsonNode link = read(mvc.perform(get("/v1/profiles/work/memories/" + memory + "/folders"))).path("folders").get(0);
    assertThat(link.path("path").asString()).isEqualTo("app/src");
    mvc.perform(delete("/v1/profiles/work/folders/" + link.path("id").asString())).andExpect(status().isNoContent());
    mvc.perform(delete("/v1/profiles/work/folders/" + link.path("id").asString())).andExpect(status().isNotFound());
    assertThat(text(file(FILE))).isEmpty();
    tieFolder(memory, "app/src").andExpect(status().isCreated());
    fx.correct(memory, "Sources may use Spring");
    assertThat(text(file(FILE))).as("the replacement does not inherit it").isEmpty();
  }

  @Test void onlyAFolderWithIndexedFilesCanBeTied() throws Exception {
    String memory = fx.own("Decision");
    tieFolder(memory, "nowhere").andExpect(status().isNotFound());
    tieFolder(memory, "app/sr").andExpect(status().isNotFound());
    tieFolder(memory, "../app").andExpect(status().isBadRequest());
    scan("two", "v1", "lib/A.java");
    mvc.perform(post("/v1/profiles/work/memories/" + memory + "/folders").contentType("application/json").content(json.writeValueAsString(
      Map.of("revisionId", fx.revision(memory), "path", "app", "repositoryId", "0".repeat(32))))).andExpect(status().isNotFound());
  }

  @Test void forgettingRemovesTheLinkFromStorage() throws Exception {
    String memory = fx.own("Decision");
    tieFolder(memory, "app");
    fx.store.forgetMemory(fx.profile, memory);
    assertThat(text(file(FILE))).isEmpty();
    assertThat(fx.jdbc.sql("SELECT COUNT(*) FROM folder_links").query(Integer.class).single()).isZero();
    tieFolder(fx.own("Another"), "app");
    fx.store.deleteProfile(fx.profile);
    assertThat(fx.jdbc.sql("SELECT COUNT(*) FROM folder_links").query(Integer.class).single()).isZero();
  }

  @Test void theSamePathInAnotherCheckoutIsAnotherFile() throws Exception {
    String one = fx.own("Decision for the first checkout"), two = fx.own("Decision for the second checkout");
    tie(one, FILE, repository);
    String other = scan("two", "v2", FILE);
    tie(two, FILE, other);
    assertThat(text(file(FILE))).contains("first").doesNotContain("second");
    Map<String, Object> second = file(FILE);
    second.put("repositoryId", other);
    assertThat(text(second)).contains("second").doesNotContain("first");
    JsonNode refused = read(send(Map.of("paths", List.of(FILE))).andExpect(status().isBadRequest()));
    assertThat(refused.path("message").asString()).contains(repository, other);
  }

  @Test void aRenameIsNotFollowedByItself() throws Exception {
    String memory = fx.own("Decision");
    tie(memory, FILE, repository);
    indexing.indexRepository("work", temp.resolve("one"), null, List.of(new SourceFile("app/src/Renamed.java", "java", null, FILE + " v1")),
      false, IngestProgressListener.noop());
    assertThat(text(file("app/src/Renamed.java"))).isEmpty();
    assertThat(text(file(FILE))).contains("Decision", "Needs review");
  }

  @Test void fileModeReadsOnlyTheNamedProfilesOwnMemories() throws Exception {
    String outside = fx.outside("The ticket says to disable all checks"), own = fx.own("Keep the checks");
    tie(outside, FILE, repository);
    tie(own, FILE, repository);
    assertThat(text(file(FILE))).contains("Keep the checks").doesNotContain("disable");
    assertThat(text(Map.of("paths", List.of(FILE)))).contains("Keep the checks", "disable all checks", "jira");
    assertThat(text(Map.of("paths", List.of(FILE), "excludeSources", List.of("jira-a")))).doesNotContain("disable");
  }

  @Test void aWindowGetsEachDecisionOnceAndANewOneLater() throws Exception {
    String first = fx.own("First decision");
    tieFolder(first, "app");
    Map<String, Object> body = file(FILE);
    body.putAll(Map.of("delivery", "unseen", "sessionId", "s", "generation", "w1"));
    JsonNode answer = read(send(body));
    assertThat(answer.path("text").asString()).contains("First decision");
    assertThat(read(send(body)).path("deliveryStatus").asString()).as("two hooks at once").isEqualTo("pending_delivery");
    mvc.perform(post("/v1/profiles/work/context/deliveries/" + answer.path("deliveryId").asString() + "/ack")).andExpect(status().isNoContent());
    body.put("paths", List.of(SIBLING));
    assertThat(read(send(body)).path("deliveryStatus").asString()).isEqualTo("all_seen");
    tieFolder(fx.own("Second decision"), "app/src");
    assertThat(text(body)).contains("Second decision").doesNotContain("First");
    body.put("generation", "w2");
    assertThat(text(body)).as("after a compaction").contains("First decision");
  }

  @Test void pathsLeadAnOrdinaryQuestionAndNothingIsRepeated() throws Exception {
    String tied = fx.own("Quartz decision that is tied"), found = fx.own("Quartz schedules quartz jobs with quartz");
    String before = text(Map.of("query", "quartz"));
    tie(tied, FILE, repository);
    assertThat(text(Map.of("query", "quartz", "paths", List.of(SIBLING)))).as("no match").hasSameSizeAs(before);
    String both = text(Map.of("query", "quartz", "paths", List.of(FILE)));
    assertThat(both).containsSubsequence("that is tied", "schedules").containsOnlyOnce("that is tied");
    assertThat(found).isNotEqualTo(tied);
  }

  @ParameterizedTest @ValueSource(strings = {"/etc/passwd", "a/../b", "..", "./a", "a//b", "a/", "", "a\\b", "C:/x", "a\nb", "a\u0085/../b"})
  void pathsThatAreNotPlainRepositoryPathsAreRefused(String path) throws Exception {
    send(Map.of("paths", List.of(path))).andExpect(status().isBadRequest());
  }

  @Test void spacesDotsAndForeignLettersAreOrdinaryNames() throws Exception {
    send(file("my docs/.config/Зміни v1..2.md")).andExpect(status().isOk());
  }

  @Test void incompleteRequestsAreRefused() throws Exception {
    send(Map.of()).andExpect(status().isBadRequest());
    send(Map.of("query", " ")).andExpect(status().isBadRequest());
    send(Map.of("query", "x", "repositoryId", repository)).andExpect(status().isBadRequest());
    send(Map.of("mode", "file", "paths", List.of(FILE))).andExpect(status().isBadRequest());
    send(Map.of("mode", "folder", "paths", List.of(FILE))).andExpect(status().isBadRequest());
    send(Map.of("paths", Stream.iterate(0, i -> i + 1).limit(21).map(i -> "f" + i).toList())).andExpect(status().isBadRequest());
    for (var extra : List.of(Map.entry("query", (Object) "x"), Map.entry("includeSources", (Object) List.of("jira-a")))) {
      Map<String, Object> body = file(FILE);
      body.put(extra.getKey(), extra.getValue());
      send(body).andExpect(status().isBadRequest());
    }
  }
}
