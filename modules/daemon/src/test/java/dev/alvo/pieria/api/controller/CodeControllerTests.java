package dev.alvo.pieria.api.controller;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.api.request.CodeIndexRequest;
import dev.alvo.pieria.api.request.CodeIndexRequest.FileDto;
import dev.alvo.pieria.api.response.CodeIndexResponse;
import dev.alvo.pieria.api.response.CodeStatusResponse;
import dev.alvo.pieria.code.CodeIndexingService;
import dev.alvo.pieria.code.CodeParser.ParseResult;
import dev.alvo.pieria.code.CodeParser.ParsedSymbol;
import dev.alvo.pieria.code.CodeSummarizationService;
import dev.alvo.pieria.code.FakeCodeParser;
import dev.alvo.pieria.config.CodeSummarizationProperties;
import dev.alvo.pieria.domain.code.CodeSymbolKind;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.storage.SqliteCodeIndexStore;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import dev.alvo.pieria.task.TaskRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import dev.alvo.pieria.api.error.GlobalExceptionHandler;
import dev.alvo.pieria.model.slots.TestSlots;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Tests for {@link CodeController}: the POST endpoint maps the request through the indexing service
 * and returns per-run counts; the status endpoint reflects stored counts and reports absence cleanly.
 */
class CodeControllerTests {

  private Path dbFile;
  private HikariDataSource dataSource;
  private CodeController controller;
  private MockMvc mvc;

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-codectl-test-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();

    JdbcClient jdbc = JdbcClient.create(dataSource);
    SqliteMemoryStore memoryStore = new SqliteMemoryStore(jdbc);
    SqliteCodeIndexStore codeStore = new SqliteCodeIndexStore(jdbc);

    FakeCodeParser parser = new FakeCodeParser("java").register("Bar.java", new ParseResult(
      List.of(
        new ParsedSymbol(CodeSymbolKind.CLASS, "Bar", "Bar", "class Bar", "public", 1, 20, null),
        new ParsedSymbol(CodeSymbolKind.METHOD, "create", "Bar#create", "create()", "public", 5, 9, "Bar")),
      List.of()));

    CodeIndexingService service = new CodeIndexingService(memoryStore, codeStore, List.of(parser),
      new DataSourceTransactionManager(dataSource));
    CodeSummarizationProperties summarizationProperties =
      new CodeSummarizationProperties(false, "module", 20000, 80, 40);
    CodeSummarizationService summarization =
      new CodeSummarizationService(memoryStore, new FakeModelGateway(), summarizationProperties);
    controller = new CodeController(service, summarization, summarizationProperties,
      JsonMapper.builder().build(), new TaskRegistry(), TestSlots.of(null, null, null));
    mvc = MockMvcBuilders.standaloneSetup(controller)
      .setMessageConverters(new org.springframework.http.converter.json.JacksonJsonHttpMessageConverter())
      .setControllerAdvice(new GlobalExceptionHandler()).build();
  }

  @AfterEach
  void tearDown() throws Exception {
    if (dataSource != null) {
      dataSource.close();
    }
    if (dbFile != null) {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-wal"));
      Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-shm"));
    }
  }

  @Test
  void indexReturnsCountsAndStatusReflectsThem() {
    CodeIndexRequest request = new CodeIndexRequest("tree1", false, null, null,
      List.of(new FileDto("Bar.java", "java", "h1", "class Bar {}")));

    CodeIndexResponse response = controller.index("code", request);
    assertThat(response.filesParsed()).isEqualTo(1);
    assertThat(response.symbols()).isEqualTo(2);
    assertThat(response.memoriesStored()).isEqualTo(1);

    // Re-sending the same file is skipped (unchanged); --reindex forces a re-parse.
    CodeIndexResponse unchanged = controller.index("code",
      new CodeIndexRequest("tree1", false, null, null,
        List.of(new FileDto("Bar.java", "java", "h1", "class Bar {}"))));
    assertThat(unchanged.filesSkippedUnchanged()).isEqualTo(1);
    assertThat(unchanged.filesParsed()).isEqualTo(0);

    CodeIndexResponse forced = controller.index("code",
      new CodeIndexRequest("tree1", true, null, null,
        List.of(new FileDto("Bar.java", "java", "h1", "class Bar {}"))));
    assertThat(forced.filesSkippedUnchanged()).isEqualTo(0);
    assertThat(forced.filesParsed()).isEqualTo(1);
    assertThat(forced.memoriesStored()).isZero();

    CodeStatusResponse status = controller.status("code");
    assertThat(status.present()).isTrue();
    assertThat(status.files()).isEqualTo(1);
    assertThat(status.symbols()).isEqualTo(2);
  }

  private static final String FILES = "\"reindex\":false,\"files\":[{\"repoRelPath\":\"Bar.java\",\"language\":\"java\",\"content\":\"class Bar {}\"}]";

  @Test
  void useOtherThanPrimaryOrFallbackIsABadRequest() throws Exception {
    mvc.perform(post("/v1/profiles/code/code/async").contentType("application/json")
        .content("{\"use\":\"secondary\"," + FILES + "}"))
      .andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.error", is("bad_request")))
      .andExpect(jsonPath("$.message", containsString("primary")));
  }

  @Test
  void forcingAFallbackTheSlotDoesNotHaveIsTheSharedNoFallbackConflict() throws Exception {
    mvc.perform(post("/v1/profiles/code/code/async").contentType("application/json")
        .content("{\"use\":\"fallback\",\"summarize\":true," + FILES + "}"))
      .andExpect(status().isConflict())
      .andExpect(jsonPath("$.code", is("no_fallback")))
      .andExpect(jsonPath("$.message", is("The big slot has no fallback")));
  }

  @Test
  void aKnownUseIsAccepted() throws Exception {
    mvc.perform(post("/v1/profiles/code/code/async").contentType("application/json")
        .content("{\"use\":\"primary\",\"summarize\":false," + FILES + "}"))
      .andExpect(status().isAccepted());
  }

  @Test
  void statusForUnknownProfileReportsAbsent() {
    CodeStatusResponse status = controller.status("never-indexed");
    assertThat(status.present()).isFalse();
    assertThat(status.files()).isZero();
  }
}
