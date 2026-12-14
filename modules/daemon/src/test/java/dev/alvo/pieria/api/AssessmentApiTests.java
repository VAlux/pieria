package dev.alvo.pieria.api;

import dev.alvo.pieria.api.controller.AssessmentController;
import dev.alvo.pieria.api.error.GlobalExceptionHandler;
import dev.alvo.pieria.domain.importance.Anchor;
import dev.alvo.pieria.domain.importance.Importance;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.importance.AssessmentService;
import dev.alvo.pieria.importance.NowFixture;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.model.slots.TestSlots;
import dev.alvo.pieria.task.TaskRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The assessment endpoints, over the real service and a temp SQLite store. */
class AssessmentApiTests {

  private NowFixture fx;
  private TaskRegistry tasks;
  private MockMvc mvc;
  private Profile p;

  @BeforeEach
  void setUp() throws Exception {
    fx = new NowFixture();
    tasks = new TaskRegistry();
    p = fx.profile("x");
    var service = new AssessmentService(fx.store, tasks, new FakeModelGateway(), JsonMapper.builder().build(),
      TestSlots.of(null, null, null));
    mvc = MockMvcBuilders.standaloneSetup(new AssessmentController(service))
      .setControllerAdvice(new GlobalExceptionHandler())
      .build();
  }

  @AfterEach
  void tearDown() throws Exception {
    tasks.shutdown();
    fx.close();
  }

  @Test
  void statusReturnsTheCountsAsJson() throws Exception {
    fx.assess(p, fx.fact(p, "assessed"), Importance.HIGH, Anchor.NONE);
    fx.fact(p, "waiting");

    mvc.perform(get("/v1/profiles/x/assessment/status"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.queued", is(1)))
      .andExpect(jsonPath("$.failed", is(0)))
      .andExpect(jsonPath("$.assessable", is(2)))
      .andExpect(jsonPath("$.lastAssessedAt", notNullValue()))
      .andExpect(jsonPath("$.runningTaskId", nullValue()));
  }

  @Test
  void reassessReturns202WithTheTaskId() throws Exception {
    fx.assess(p, fx.fact(p, "assessed"), Importance.HIGH, Anchor.NONE);

    mvc.perform(post("/v1/profiles/x/assessment/reassess"))
      .andExpect(status().isAccepted())
      .andExpect(jsonPath("$.taskId", notNullValue()))
      .andExpect(jsonPath("$.alreadyRunning", is(false)))
      .andExpect(jsonPath("$.requeued", is(1)));
  }

  @Test
  void reassessWithAnUnknownRoleIs400() throws Exception {
    mvc.perform(post("/v1/profiles/x/assessment/reassess").contentType("application/json")
        .content("{\"use\":\"secondary\"}"))
      .andExpect(status().isBadRequest());
  }

  @Test
  void reassessWithFallbackAnswers409WhenTheSlotHasNone() throws Exception {
    mvc.perform(post("/v1/profiles/x/assessment/reassess").contentType("application/json")
        .content("{\"use\":\"fallback\"}"))
      .andExpect(status().isConflict())
      .andExpect(jsonPath("$.code", is("no_fallback")));
    mvc.perform(post("/v1/profiles/nobody/assessment/reassess").contentType("application/json")
        .content("{\"use\":\"fallback\"}"))
      .andExpect(status().isNotFound());
  }

  @Test
  void reassessWithPrimaryIsAccepted() throws Exception {
    mvc.perform(post("/v1/profiles/x/assessment/reassess").contentType("application/json")
        .content("{\"use\":\"primary\"}"))
      .andExpect(status().isAccepted());
  }

  @Test
  void reassessWithAnotherUseWhileOneRunsIs409AndTheSameUseJoinsIt() throws Exception {
    fx.assess(p, fx.fact(p, "assessed"), Importance.HIGH, Anchor.NONE);
    mvc.perform(post("/v1/profiles/x/assessment/reassess").contentType("application/json")
        .content("{\"use\":\"primary\"}"))
      .andExpect(status().isAccepted())
      .andExpect(jsonPath("$.alreadyRunning", is(false)));

    mvc.perform(post("/v1/profiles/x/assessment/reassess"))
      .andExpect(status().isConflict())
      .andExpect(jsonPath("$.code", is("reassess_running")))
      .andExpect(jsonPath("$.message", org.hamcrest.Matchers.containsString("primary")));
    mvc.perform(post("/v1/profiles/x/assessment/reassess").contentType("application/json")
        .content("{\"use\":\"primary\"}"))
      .andExpect(status().isAccepted())
      .andExpect(jsonPath("$.alreadyRunning", is(true)));
  }

  @Test
  void unknownProfileIs404() throws Exception {
    mvc.perform(get("/v1/profiles/nobody/assessment/status")).andExpect(status().isNotFound());
    mvc.perform(post("/v1/profiles/nobody/assessment/reassess")).andExpect(status().isNotFound());
  }
}
