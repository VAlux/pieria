package dev.alvo.pieria.api.controller;

import dev.alvo.pieria.api.response.SleepRunListResponse;
import dev.alvo.pieria.api.response.SleepRunResponse;
import dev.alvo.pieria.api.response.SleepStartResponse;
import dev.alvo.pieria.api.response.SleepStatusResponse;
import dev.alvo.pieria.domain.sleep.SleepRun;
import dev.alvo.pieria.domain.sleep.SleepTrigger;
import dev.alvo.pieria.sleep.SleepAlreadyRunningException;
import dev.alvo.pieria.sleep.SleepService;
import dev.alvo.pieria.sleep.SleepStart;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Sleep: settling a profile's never-slept memories into its graph and checking them against older
 * facts. A sleep runs on a background task; the task's result is the run's
 * {@link dev.alvo.pieria.api.response.SleepResult}.
 */
@RestController
@RequestMapping("/v1/profiles/{name}/sleep")
public class SleepController {
  private final SleepService sleep;
  private final Converter<SleepRun, SleepRunResponse> runConverter;

  public SleepController(SleepService sleep, Converter<SleepRun, SleepRunResponse> runConverter) {
    this.sleep = sleep;
    this.runConverter = runConverter;
  }

  /**
   * Start a manual sleep of the newest {@code limit} never-slept memories (all when omitted) and
   * return its task id for {@code GET /v1/tasks/{taskId}}. A {@code 409} with the running task's id
   * when the profile is already sleeping.
   */
  @PostMapping("/async")
  @ResponseStatus(HttpStatus.ACCEPTED)
  public SleepStartResponse sleepAsync(@PathVariable String name,
                                       @RequestParam(name = "limit", required = false) Integer limit) {
    SleepStart started = sleep.start(name, SleepTrigger.MANUAL, limit);
    return new SleepStartResponse(started.taskId().toString(), started.alreadyRunning());
  }

  @ExceptionHandler(SleepAlreadyRunningException.class)
  public ResponseEntity<SleepStartResponse> alreadyRunning(SleepAlreadyRunningException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(new SleepStartResponse(e.taskId().toString(), true));
  }

  @GetMapping
  public SleepStatusResponse status(@PathVariable String name) {
    SleepService.Status status = sleep.status(name);
    return new SleepStatusResponse(status.neverSlept(), status.neverSleptCounted(), status.settings().auto(),
      status.settings().budget(), status.due(), status.notDueReason(),
      status.lastRun() == null ? null : runConverter.convert(status.lastRun()));
  }

  @GetMapping("/runs")
  public SleepRunListResponse runs(@PathVariable String name,
                                   @RequestParam(name = "limit", defaultValue = "20") int limit) {
    return new SleepRunListResponse(sleep.runs(name, limit).stream().map(runConverter::convert).toList());
  }
}
