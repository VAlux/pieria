package dev.alvo.pieria.freshness;

import dev.alvo.pieria.api.controller.FreshnessController;
import dev.alvo.pieria.api.error.GlobalExceptionHandler;
import dev.alvo.pieria.dispute.DisputeFixture;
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

class FreshnessApiTests {
  private static final String PATH = "/v1/profiles/work";
  private final ObjectMapper json = new ObjectMapper();
  @TempDir Path temp;
  private DisputeFixture fx;
  private MockMvc mvc;

  @BeforeEach void setUp() {
    fx = new DisputeFixture(temp);
    mvc = MockMvcBuilders.standaloneSetup(new FreshnessController(new FreshnessService(fx.store)))
      .setControllerAdvice(new GlobalExceptionHandler()).build();
  }

  @AfterEach void tearDown() { fx.close(); }

  private ResultActions send(String path, Map<String, String> body) throws Exception {
    return mvc.perform(post(PATH + path).contentType("application/json").content(json.writeValueAsString(body)));
  }

  private JsonNode body(ResultActions actions) throws Exception {
    return json.readTree(actions.andReturn().getResponse().getContentAsByteArray());
  }

  private ResultActions link(String memory, String text) throws Exception {
    String ref = body(mvc.perform(get(PATH + "/dependencies/targets").param("q", text))).path("targets").get(0).path("ref").asString();
    return send("/memories/" + memory + "/dependencies", Map.of("revisionId", fx.revision(memory), "target", ref));
  }

  private Map<String, String> review(JsonNode shown, String action) {
    return Map.of("action", action, "expectedVersionId", shown.path("versionId").asString(),
      "expectedObservationId", shown.path("observationId").asString());
  }

  @Test void aLinkIsMadeListedReviewedAndDetached() throws Exception {
    String base = fx.own("Budget approved"), claim = fx.own("We launch in May");
    link(claim, "Budget").andExpect(status().isCreated()).andExpect(jsonPath("$.state").value("current"))
      .andExpect(jsonPath("$.memory").value("We launch in May")).andExpect(jsonPath("$.target.kind").value("assertion"))
      .andExpect(jsonPath("$.target.label").value("Budget approved")).andExpect(jsonPath("$.movedTo").doesNotExist());
    link(claim, "Budget").andExpect(status().isOk());
    mvc.perform(get(PATH + "/freshness")).andExpect(status().isOk()).andExpect(jsonPath("$.dependencies").isEmpty())
      .andExpect(jsonPath("$.nextCursor").isEmpty());

    fx.correct(base, "Budget refused");
    JsonNode shown = body(mvc.perform(get(PATH + "/freshness"))).path("dependencies").get(0);
    assertThat(shown.path("state").asString()).isEqualTo("needs_review");
    assertThat(shown.path("reason").asString()).isEqualTo("revised");
    String path = "/dependencies/" + shown.path("id").asString() + "/review";
    JsonNode confirmed = body(send(path, review(shown, "confirm")).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("current")));
    send(path, review(shown, "confirm")).andExpect(status().isConflict());
    send(path, review(confirmed, "detach")).andExpect(status().isNoContent());
    mvc.perform(get(PATH + "/memories/" + claim + "/dependencies")).andExpect(jsonPath("$.dependencies").isEmpty());
  }

  @Test void pagesNewestFirstWithoutATotal() throws Exception {
    fx.own("Base");
    String a = fx.own("Claim A"), b = fx.own("Claim B");
    link(a, "Base").andExpect(status().isCreated());
    link(b, "Base").andExpect(status().isCreated());
    JsonNode first = body(mvc.perform(get(PATH + "/freshness?state=current&limit=1")));
    assertThat(first.path("dependencies").get(0).path("memoryId").asString()).isEqualTo(b);
    JsonNode second = body(mvc.perform(get(PATH + "/freshness?state=current&limit=1&cursor=" + first.path("nextCursor").asString())));
    assertThat(second.path("dependencies").get(0).path("memoryId").asString()).isEqualTo(a);
    assertThat(second.path("nextCursor").isNull()).isTrue();
  }

  @Test void badRequestsAreRefused() throws Exception {
    String memory = fx.own("Claim");
    fx.own("Base");
    for (String query : new String[] {"?state=stale", "?limit=0", "?limit=201", "?cursor=!", "?asOf=oops"}) {
      mvc.perform(get(PATH + "/freshness" + query)).andExpect(status().isBadRequest());
    }
    send("/memories/" + memory + "/dependencies", Map.of("revisionId", fx.revision(memory), "target", "nonsense")).andExpect(status().isBadRequest());
    send("/memories/" + memory + "/dependencies", Map.of("target", "x")).andExpect(status().isBadRequest());
    send("/memories/nope/dependencies", Map.of("revisionId", "r", "target",
      body(mvc.perform(get(PATH + "/dependencies/targets?q=Base"))).path("targets").get(0).path("ref").asString())).andExpect(status().isNotFound());
    JsonNode shown = body(link(memory, "Base"));
    String path = "/dependencies/" + shown.path("id").asString() + "/review";
    send(path, review(shown, "forget")).andExpect(status().isBadRequest());
    send(path, review(shown, "relink")).andExpect(status().isBadRequest());
    send("/dependencies/nope/review", review(shown, "confirm")).andExpect(status().isNotFound());
    mvc.perform(get("/v1/profiles/none/freshness")).andExpect(status().isNotFound());
  }
}
