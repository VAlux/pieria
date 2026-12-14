package dev.alvo.pieria.api.controller;

import dev.alvo.pieria.api.response.AssessmentStatusResponse;
import dev.alvo.pieria.api.response.ReassessResponse;
import dev.alvo.pieria.importance.AssessmentService;
import dev.alvo.pieria.model.slots.SlotRole;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Importance assessment progress of a space and its sub-spaces, and the Re-assess action. */
@RestController
@RequestMapping("/v1/profiles/{name}/assessment")
public class AssessmentController {

  /** The optional body of a re-assess: {@code use} is {@code primary} or {@code fallback}. */
  public record Reassess(String use) {
  }

  private final AssessmentService assessment;

  public AssessmentController(AssessmentService assessment) {
    this.assessment = assessment;
  }

  @GetMapping("/status")
  public AssessmentStatusResponse status(@PathVariable String name) {
    AssessmentService.Status status = assessment.status(name);
    return new AssessmentStatusResponse(status.queued(), status.failed(), status.assessable(),
      status.lastAssessedAt() == null ? null : status.lastAssessedAt().toString(),
      status.runningTaskId() == null ? null : status.runningTaskId().toString());
  }

  /** Starts a re-assess and returns its task id for {@code GET /v1/tasks/{taskId}}. */
  @PostMapping("/reassess")
  @ResponseStatus(HttpStatus.ACCEPTED)
  public ReassessResponse reassess(@PathVariable String name, @RequestBody(required = false) Reassess request) {
    SlotRole use = request == null || request.use() == null ? null : SlotRole.fromWire(request.use());
    AssessmentService.ReassessStart start = assessment.reassess(name, use);
    return new ReassessResponse(start.taskId().toString(), start.alreadyRunning(), start.requeued());
  }
}
