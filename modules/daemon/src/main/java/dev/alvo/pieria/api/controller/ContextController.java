package dev.alvo.pieria.api.controller;

import dev.alvo.pieria.api.request.ContextRequest;
import dev.alvo.pieria.api.response.ContextResponse;
import dev.alvo.pieria.retrieval.ContextException;
import dev.alvo.pieria.retrieval.ContextService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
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
  public ContextResponse context(@PathVariable String name, @Valid @RequestBody ContextRequest request) {
    return service.context(name, request);
  }

  @PostMapping("/expand")
  public ContextResponse expand(@PathVariable String name, @Valid @RequestBody ContextRequest.Expand request) {
    return service.expand(name, request);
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
