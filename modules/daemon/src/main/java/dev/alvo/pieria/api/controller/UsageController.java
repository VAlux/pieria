package dev.alvo.pieria.api.controller;

import dev.alvo.pieria.api.request.UsageReportRequest;
import dev.alvo.pieria.api.response.UsageResponse;
import dev.alvo.pieria.usage.UsageService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** What clients did with one space's memories. Collected only while the space's {@code usage.enabled} is on. */
@RestController
@RequestMapping("/v1/profiles/{name}/usage")
public class UsageController {
  private final UsageService service;

  public UsageController(UsageService service) {
    this.service = service;
  }

  @GetMapping
  public UsageResponse usage(@PathVariable String name, @RequestParam(defaultValue = "7") int days) {
    return service.report(name, days);
  }

  @PostMapping("/events")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void report(@PathVariable String name, @Valid @RequestBody UsageReportRequest request, HttpServletRequest http) {
    service.report(name, ContextController.client(http), request);
  }

  @DeleteMapping
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void clear(@PathVariable String name) {
    service.clear(name);
  }
}
