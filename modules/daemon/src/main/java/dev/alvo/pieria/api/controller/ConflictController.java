package dev.alvo.pieria.api.controller;

import dev.alvo.pieria.api.conversion.ConflictResponseConverter;
import dev.alvo.pieria.api.request.ConflictCreateRequest;
import dev.alvo.pieria.api.request.ConflictExplainRequest;
import dev.alvo.pieria.api.request.ConflictReopenRequest;
import dev.alvo.pieria.api.response.ConflictListResponse;
import dev.alvo.pieria.api.response.ConflictResponse;
import dev.alvo.pieria.dispute.DisputeService;
import dev.alvo.pieria.domain.memory.SourceFilter;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Contradictions a person reported between two assertions of one space. */
@RestController
@RequestMapping("/v1/profiles/{name}/conflicts")
public class ConflictController {

  private final DisputeService service;

  public ConflictController(DisputeService service) {
    this.service = service;
  }

  /** 201 for a new conflict, 200 with the one already recorded for the same pair in either order. */
  @PostMapping
  public ResponseEntity<ConflictResponse> create(@PathVariable String name, @Valid @RequestBody ConflictCreateRequest request) {
    var opened = service.open(name, request.leftRevisionId(), request.rightRevisionId(), request.reason());
    return ResponseEntity.status(opened.created() ? HttpStatus.CREATED : HttpStatus.OK)
      .body(ConflictResponseConverter.convert(opened.dispute(), name));
  }

  @GetMapping
  public ConflictListResponse list(@PathVariable String name,
                                   @RequestParam(defaultValue = "open") String state,
                                   @RequestParam(required = false) String memory,
                                   @RequestParam(required = false) String asOf,
                                   @RequestParam(required = false) String knownAsOf,
                                   @RequestParam(required = false) List<String> includeSources,
                                   @RequestParam(required = false) List<String> excludeSources,
                                   @RequestParam(defaultValue = "50") int limit,
                                   @RequestParam(required = false) String cursor) {
    var page = service.list(name, state, memory, cursor, limit, asOf, knownAsOf, SourceFilter.of(includeSources, excludeSources));
    return new ConflictListResponse(
      page.disputes().stream().map(dispute -> ConflictResponseConverter.convert(dispute, name)).toList(), page.nextCursor());
  }

  @GetMapping("/{id}")
  public ConflictResponse read(@PathVariable String name, @PathVariable String id,
                               @RequestParam(required = false) String asOf,
                               @RequestParam(required = false) String knownAsOf,
                               @RequestParam(required = false) List<String> includeSources,
                               @RequestParam(required = false) List<String> excludeSources) {
    return ConflictResponseConverter.convert(
      service.read(name, id, asOf, knownAsOf, SourceFilter.of(includeSources, excludeSources)), name);
  }

  @PostMapping("/{id}/explain")
  public ConflictResponse explain(@PathVariable String name, @PathVariable String id,
                                  @Valid @RequestBody ConflictExplainRequest request) {
    return ConflictResponseConverter.convert(service.explain(name, id, request.expectedVersionId(), request.explanation()), name);
  }

  @PostMapping("/{id}/reopen")
  public ConflictResponse reopen(@PathVariable String name, @PathVariable String id,
                                 @Valid @RequestBody ConflictReopenRequest request) {
    return ConflictResponseConverter.convert(service.reopen(name, id, request.expectedVersionId(), request.reason()), name);
  }
}
