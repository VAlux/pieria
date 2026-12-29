package dev.alvo.pieria.freshness;

import dev.alvo.pieria.api.controller.FreshnessController;
import dev.alvo.pieria.api.error.GlobalExceptionHandler;
import dev.alvo.pieria.code.CodeIndexingService;
import dev.alvo.pieria.code.CodeIndexingService.SourceFile;
import dev.alvo.pieria.code.CodeParser;
import dev.alvo.pieria.dispute.DisputeFixture;
import dev.alvo.pieria.domain.code.CodeSymbolKind;
import dev.alvo.pieria.domain.freshness.Dependency.Suggestion;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.memory.SourceFilter;
import dev.alvo.pieria.ingestion.IngestProgressListener;
import dev.alvo.pieria.storage.SqliteCodeIndexStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Links offered across a whole space, and accepting or dismissing them in bulk. */
class SuggestionTests {
  private static final String WORK = "/v1/profiles/work", BAR = "src/Bar.java";
  private final ObjectMapper json = new ObjectMapper();
  @TempDir Path temp;
  private Path root;
  private DisputeFixture fx;
  private FreshnessService service;
  private CodeIndexingService indexing;
  private MockMvc mvc;

  /** Finds {@code x.Bar#stop(0)} in a file that has it. */
  private static final class BarParser implements CodeParser {
    @Override public boolean supports(String language) { return true; }

    @Override public ParseResult parse(ParseInput input) {
      return new ParseResult(!input.content().contains("stop()") ? List.of()
        : List.of(new ParsedSymbol(CodeSymbolKind.METHOD, "stop", "x.Bar#stop(0)", "void stop()", "public", 3, 3, null)), List.of(), true);
    }
  }

  @BeforeEach void setUp() throws Exception {
    fx = new DisputeFixture(temp);
    root = Files.createDirectory(temp.resolve("repo"));
    service = new FreshnessService(fx.store);
    indexing = new CodeIndexingService(fx.store, new SqliteCodeIndexStore(fx.jdbc), List.of(new BarParser()), fx.transactions);
    mvc = MockMvcBuilders.standaloneSetup(new FreshnessController(service)).setControllerAdvice(new GlobalExceptionHandler()).build();
    scan(Map.of(BAR, "package x;\nclass Bar {\n  void stop() {}\n}\n"));
  }

  @AfterEach void tearDown() { fx.close(); }

  private void scan(Map<String, String> files) {
    indexing.indexRepository("work", root, null, files.entrySet().stream()
      .map(file -> new SourceFile(file.getKey(), "java", null, file.getValue())).toList(), false, IngestProgressListener.noop());
  }

  private List<Suggestion> all() {
    return service.suggestions("work", null, 200).items();
  }

  private void store(MemoryType type, String content, String session, String key, String payload) {
    fx.store.store(fx.profile, Memory.of(type, content, session, key, payload));
  }

  private JsonNode read(ResultActions actions) throws Exception {
    return json.readTree(actions.andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
  }

  private JsonNode offered() throws Exception {
    return read(mvc.perform(get(WORK + "/dependencies/suggestions"))).path("suggestions");
  }

  private ResultActions send(String path, List<?> items) throws Exception {
    return mvc.perform(post(WORK + path).contentType("application/json").content(json.writeValueAsString(Map.of("items", items))));
  }

  private static Map<String, String> item(JsonNode suggestion) {
    return new HashMap<>(Map.of("revisionId", suggestion.path("revisionId").asString(),
      "target", suggestion.path("target").path("ref").asString(), "fingerprint", suggestion.path("fingerprint").asString()));
  }

  @Test void aNamedFileOrMethodIsOffered() {
    String file = fx.own("Bar.java stops the workers"), method = fx.own("Always call x.Bar#stop before exit");
    fx.own("The bar stops at noon");
    assertThat(all()).extracting(Suggestion::memoryId).containsExactly(method, file);
    assertThat(all()).extracting(s -> s.target().label()).containsExactly("x.Bar#stop(0) in " + BAR, BAR);
    assertThat(service.ofMemory("work", file, null, null, SourceFilter.NONE)).as("an offer links nothing").isEmpty();
  }

  @Test void onlyThePersonsOwnCurrentStatementsAreOffered() {
    fx.outside("An issue names Bar.java");
    store(MemoryType.TASK, "Fix Bar.java", "s", null, "{}");
    store(MemoryType.CLUSTER, "Summary of Bar.java", "s", null, "{}");
    store(MemoryType.EVENT, "Compiling Bar.java failed", "s", "trace:outcome:javac", "{\"source\":\"trace\"}");
    store(MemoryType.INSTRUCTION, "Run javac Bar.java twice", "s", null, "{\"source\":\"trace\"}");
    fx.keyed("Entry point is Bar.java", "entry", "2026-01-01T00:00:00Z", null);
    fx.keyed("Entry point is elsewhere", "entry", "2026-02-01T00:00:00Z", null);
    assertThat(all()).isEmpty();
    store(MemoryType.INSTRUCTION, "Always read Bar.java first", "s", null, "{}");
    store(MemoryType.EVENT, "We rewrote Bar.java", "s", null, "{}");
    assertThat(all()).hasSize(2);
  }

  @Test void aFileTheLastScanDidNotReadIsNotOffered() {
    fx.own("Bar.java one");
    assertThat(all()).hasSize(1);
    scan(Map.of("src/Other.java", "class Other {}"));
    assertThat(all()).isEmpty();
  }

  @Test void pagesCoverEverySuggestionOnceNewestFirst() {
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < 7; i++) {
      expected.addFirst(fx.own("Bar.java fact " + i));
      fx.own("Nothing here " + i);
    }
    List<String> seen = new ArrayList<>();
    String cursor = null;
    do {
      var page = service.suggestions("work", cursor, 2);
      page.items().forEach(s -> seen.add(s.memoryId()));
      cursor = page.nextCursor();
    } while (cursor != null);
    assertThat(seen).isEqualTo(expected);
  }

  @Test void aBulkRequestReportsEachItem() throws Exception {
    String memory = fx.own("Bar.java stops the workers");
    JsonNode suggestion = offered().get(0);
    assertThat(suggestion.path("memory").asString()).isEqualTo("Bar.java stops the workers");
    Map<String, String> good = item(suggestion), stale = item(suggestion), corrected = item(suggestion);
    stale.put("fingerprint", "file:old");
    corrected.put("revisionId", "gone");
    assertThat(read(send("/dependencies", List.of(stale, corrected, good, good))).path("outcomes").valueStream().map(JsonNode::asString))
      .containsExactly("stale", "stale", "linked", "exists");
    assertThat(service.ofMemory("work", memory, null, null, SourceFilter.NONE)).hasSize(1);
    assertThat(offered()).isEmpty();
  }

  @Test void aDecisionHoldsUntilTheMemoryIsCorrected() throws Exception {
    String dismissed = fx.own("Bar.java one");
    send("/dependencies/dismissals", List.of(item(offered().get(0)))).andExpect(status().isNoContent());
    assertThat(offered()).isEmpty();
    String detached = fx.own("Bar.java two");
    send("/dependencies", List.of(item(offered().get(0)))).andExpect(status().isOk());
    var link = service.ofMemory("work", detached, null, null, SourceFilter.NONE).getFirst();
    service.review("work", link.id(), "detach", link.versionId(), link.observationId(), null);
    assertThat(offered()).isEmpty();
    String corrected = fx.correct(dismissed, "Bar.java three");
    assertThat(all()).extracting(Suggestion::memoryId).containsExactly(corrected);
  }

  @Test void forgettingOrDeletingRemovesDismissals() throws Exception {
    String forgotten = fx.own("Bar.java one");
    send("/dependencies/dismissals", List.of(item(offered().get(0)))).andExpect(status().isNoContent());
    fx.store.forgetMemory(fx.profile, forgotten);
    assertThat(dismissals()).isZero();
    fx.own("Bar.java two");
    send("/dependencies/dismissals", List.of(item(offered().get(0)))).andExpect(status().isNoContent());
    assertThat(dismissals()).isOne();
    fx.store.deleteProfile(fx.profile);
    assertThat(dismissals()).isZero();
  }

  private int dismissals() {
    return fx.jdbc.sql("SELECT COUNT(*) FROM dependency_dismissals").query(Integer.class).single();
  }

  @Test void badInputIsRejected() throws Exception {
    fx.own("Bar.java stops the workers");
    Map<String, String> good = item(offered().get(0)), bad = new HashMap<>(good);
    bad.put("target", "nonsense");
    for (String path : List.of("/dependencies", "/dependencies/dismissals")) {
      send(path, Collections.nCopies(201, good)).andExpect(status().isBadRequest());
      send(path, List.of()).andExpect(status().isBadRequest());
      send(path, List.of(bad)).andExpect(status().isBadRequest());
    }
    for (String query : List.of("?limit=0", "?limit=201", "?cursor=!")) {
      mvc.perform(get(WORK + "/dependencies/suggestions" + query)).andExpect(status().isBadRequest());
    }
    mvc.perform(get("/v1/profiles/none/dependencies/suggestions")).andExpect(status().isNotFound());
  }
}
