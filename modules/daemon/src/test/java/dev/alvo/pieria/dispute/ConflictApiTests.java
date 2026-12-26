package dev.alvo.pieria.dispute;

import dev.alvo.pieria.api.controller.ConflictController;
import dev.alvo.pieria.api.error.GlobalExceptionHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ConflictApiTests {
  private static final String PATH = "/v1/profiles/work/conflicts";
  private final ObjectMapper json = new ObjectMapper();
  @TempDir Path temp;
  private DisputeFixture fx;
  private MockMvc mvc;

  @BeforeEach void setUp() {
    fx = new DisputeFixture(temp);
    mvc = MockMvcBuilders.standaloneSetup(new ConflictController(new DisputeService(fx.store)))
      .setControllerAdvice(new GlobalExceptionHandler()).build();
  }

  @AfterEach void tearDown() { fx.close(); }

  private ResultActions send(String path, Map<String, String> body) throws Exception {
    return mvc.perform(post(PATH + path).contentType("application/json").content(json.writeValueAsString(body)));
  }

  private ResultActions create(String left, String right, String reason) throws Exception {
    return send("", Map.of("leftRevisionId", fx.revision(left), "rightRevisionId", fx.revision(right), "reason", reason));
  }

  private JsonNode body(ResultActions actions) throws Exception {
    return json.readTree(actions.andReturn().getResponse().getContentAsByteArray());
  }

  @Test void aConflictIsCreatedOnceReadExplainedAndReopened() throws Exception {
    String own = fx.own("The office is in Kyiv"), outside = fx.outside("The office is in Lviv");

    JsonNode created = body(create(own, outside, "  Two cities ").andExpect(status().isCreated())
      .andExpect(jsonPath("$.state").value("open")).andExpect(jsonPath("$.profile").value("work"))
      .andExpect(jsonPath("$.version.reason").value("Two cities")).andExpect(jsonPath("$.version.author").value("person"))
      .andExpect(jsonPath("$.versions").doesNotExist()));
    create(outside, own, "again").andExpect(status().isOk()).andExpect(jsonPath("$.id").value(created.path("id").asString()));

    String id = "/" + created.path("id").asString(), version = created.path("version").path("id").asString();
    JsonNode explained = body(send(id + "/explain", Map.of("expectedVersionId", version, "explanation", "It moved"))
      .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("explained")));
    send(id + "/explain", Map.of("expectedVersionId", version, "explanation", "late")).andExpect(status().isConflict());
    send(id + "/reopen", Map.of("expectedVersionId", explained.path("version").path("id").asString(), "reason", "It did not"))
      .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("open"));

    JsonNode read = body(mvc.perform(get(PATH + id)).andExpect(status().isOk()));
    assertThat(read.path("versions").size()).isEqualTo(3);
    JsonNode outsideSide = read.path("left").path("memoryId").asString().equals(outside) ? read.path("left") : read.path("right");
    assertThat(outsideSide.path("excerpt").asString()).isEqualTo("The office is in Lviv");
    assertThat(outsideSide.path("origin").path("sourceId").asString()).isEqualTo("jira-a");
  }

  @Test void badRequestsAreRefused() throws Exception {
    String a = fx.own("A"), b = fx.own("B");
    create(a, b, " ").andExpect(status().isBadRequest());
    create(a, b, "x".repeat(1001)).andExpect(status().isBadRequest());
    create(a, a, "self").andExpect(status().isBadRequest());
    send("", Map.of("leftRevisionId", fx.revision(a), "rightRevisionId", "nope", "reason", "r")).andExpect(status().isNotFound());
    send("/nope/explain", Map.of("expectedVersionId", "v", "explanation", "e")).andExpect(status().isNotFound());
    for (String query : new String[] {"?state=closed", "?limit=0", "?limit=201", "?cursor=!", "?asOf=oops"}) {
      mvc.perform(get(PATH + query)).andExpect(status().isBadRequest());
    }
    mvc.perform(get("/v1/profiles/none/conflicts")).andExpect(status().isNotFound());
  }

  @Test void listsArePagedNewestFirstAndNarrowedWithoutLeakingACount() throws Exception {
    String a = fx.own("A"), b = fx.own("B"), c = fx.outside("C");
    create(a, b, "one");
    create(a, c, "two");

    JsonNode first = body(mvc.perform(get(PATH + "?limit=1")).andExpect(status().isOk()));
    assertThat(first.path("conflicts").get(0).path("version").path("reason").asString()).isEqualTo("two");
    JsonNode second = body(mvc.perform(get(PATH + "?limit=1&cursor=" + first.path("nextCursor").asString())));
    assertThat(second.path("conflicts").get(0).path("version").path("reason").asString()).isEqualTo("one");
    assertThat(second.path("nextCursor").isNull()).isTrue();

    mvc.perform(get(PATH + "?memory=" + b)).andExpect(jsonPath("$.conflicts.length()").value(1));
    // With one shown per page, a hidden second conflict must not even promise another page.
    mvc.perform(get(PATH + "?limit=1&excludeSources=jira-a")).andExpect(jsonPath("$.conflicts.length()").value(1))
      .andExpect(jsonPath("$.conflicts[0].version.reason").value("one")).andExpect(jsonPath("$.nextCursor").isEmpty());
  }
}
