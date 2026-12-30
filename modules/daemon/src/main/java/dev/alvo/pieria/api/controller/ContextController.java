package dev.alvo.pieria.api.controller;

import dev.alvo.pieria.api.AuditHeaders;
import dev.alvo.pieria.api.request.ContextRequest;
import dev.alvo.pieria.api.response.ContextResponse;
import dev.alvo.pieria.retrieval.ContextException;
import dev.alvo.pieria.retrieval.ContextService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/v1/profiles/{name}/context")
public class ContextController {
  private final ContextService service;

  public ContextController(ContextService service) {
    this.service = service;
  }

  @PostMapping
  public ContextResponse context(@PathVariable String name, @Valid @RequestBody ContextRequest request,
                                 HttpServletRequest http) {
    return service.context(name, request, client(http));
  }

  /** The text reached the client. Repeating this, or sending it too late, changes nothing. */
  @PostMapping("/deliveries/{id}/ack")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void acknowledge(@PathVariable String name, @PathVariable String id, HttpServletRequest http) {
    service.settle(name, client(http), id, true);
  }

  /** The text did not reach the client, so it may be offered again at once. */
  @DeleteMapping("/deliveries/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void release(@PathVariable String name, @PathVariable String id, HttpServletRequest http) {
    service.settle(name, client(http), id, false);
  }

  @DeleteMapping("/sessions/{sessionId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void resetSession(@PathVariable String name, @PathVariable String sessionId, HttpServletRequest http) {
    service.resetSession(name, client(http), sessionId);
  }

  /** The client and harness the caller declares for the audit log. Two harnesses may number their sessions alike. */
  static String client(HttpServletRequest http) {
    return http.getHeader(AuditHeaders.CLIENT) + "/" + http.getHeader(AuditHeaders.HARNESS);
  }

  @PostMapping("/expand")
  public ContextResponse expand(@PathVariable String name, @Valid @RequestBody ContextRequest.Expand request,
                                HttpServletRequest http) {
    return service.expand(name, request, client(http));
  }

  @ExceptionHandler(ContextException.class)
  public ResponseEntity<Map<String, Object>> contextError(ContextException error) {
    boolean expired = error.minimumBudget() == null;
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("error", expired ? "handle_expired" : "budget_too_small");
    body.put("message", error.getMessage());
    if (!expired) body.put("minimumBudget", error.minimumBudget());
    if (error.original() != null) body.put("original", error.original());
    return ResponseEntity.status(expired ? 410 : 422).body(body);
  }
}
