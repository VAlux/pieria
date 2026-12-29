package dev.alvo.pieria.api.controller;

import dev.alvo.pieria.api.conversion.DependencyResponseConverter;
import dev.alvo.pieria.api.request.DependencyBulkRequest;
import dev.alvo.pieria.api.request.DependencyCreateRequest;
import dev.alvo.pieria.api.request.DependencyReviewRequest;
import dev.alvo.pieria.api.response.DependencyResponse;
import dev.alvo.pieria.domain.freshness.Dependency;
import dev.alvo.pieria.domain.memory.SourceFilter;
import dev.alvo.pieria.freshness.FreshnessService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** What the memories of one space rest on, and which of it changed since a person last looked. */
@RestController
@RequestMapping("/v1/profiles/{name}")
public class FreshnessController {

  private final FreshnessService service;

  public FreshnessController(FreshnessService service) {
    this.service = service;
  }

  /** {@code state} can be given more than once; without it, everything a person should look at. */
  @GetMapping("/freshness")
  public DependencyResponse.Page list(@PathVariable String name,
                                      @RequestParam(defaultValue = "needs_review,source_missing") List<String> state,
                                      @RequestParam(required = false) String asOf,
                                      @RequestParam(required = false) String knownAsOf,
                                      @RequestParam(required = false) List<String> includeSources,
                                      @RequestParam(required = false) List<String> excludeSources,
                                      @RequestParam(defaultValue = "50") int limit,
                                      @RequestParam(required = false) String cursor) {
    var page = service.list(name, state, cursor, limit, asOf, knownAsOf, SourceFilter.of(includeSources, excludeSources));
    return new DependencyResponse.Page(DependencyResponseConverter.convert(page.dependencies(), name), page.nextCursor());
  }

  @GetMapping("/memories/{memoryId}/dependencies")
  public DependencyResponse.Listing ofMemory(@PathVariable String name, @PathVariable String memoryId,
                                             @RequestParam(required = false) String asOf,
                                             @RequestParam(required = false) String knownAsOf,
                                             @RequestParam(required = false) List<String> includeSources,
                                             @RequestParam(required = false) List<String> excludeSources) {
    return new DependencyResponse.Listing(DependencyResponseConverter.convert(
      service.ofMemory(name, memoryId, asOf, knownAsOf, SourceFilter.of(includeSources, excludeSources)), name));
  }

  /** 201 for a new link, 200 with the one already made between the same two. */
  @PostMapping("/memories/{memoryId}/dependencies")
  public ResponseEntity<DependencyResponse> attach(@PathVariable String name, @PathVariable String memoryId,
                                                   @Valid @RequestBody DependencyCreateRequest request) {
    var attached = service.attach(name, memoryId, request.revisionId(), request.target());
    return ResponseEntity.status(attached.created() ? HttpStatus.CREATED : HttpStatus.OK)
      .body(DependencyResponseConverter.convert(attached.dependency(), name));
  }

  /** What a memory could depend on: matches for {@code q}, or without it what {@code memory} itself points at. */
  @GetMapping("/dependencies/targets")
  public DependencyResponse.Targets targets(@PathVariable String name, @RequestParam(required = false) String q,
                                            @RequestParam(required = false) String memory,
                                            @RequestParam(required = false) List<String> includeSources,
                                            @RequestParam(required = false) List<String> excludeSources) {
    return new DependencyResponse.Targets(service.targets(name, q, memory, SourceFilter.of(includeSources, excludeSources))
      .stream().map(DependencyResponseConverter::target).toList());
  }

  /** Links worth making across the space: code that its own memories name. */
  @GetMapping("/dependencies/suggestions")
  public DependencyResponse.Suggestions suggestions(@PathVariable String name, @RequestParam(defaultValue = "50") int limit,
                                                    @RequestParam(required = false) String cursor) {
    return DependencyResponseConverter.convert(service.suggestions(name, cursor, limit));
  }

  /** Accepts suggestions. Each item has its own outcome, so one that changed meanwhile doesn't fail the others. */
  @PostMapping("/dependencies")
  public DependencyResponse.Outcomes attachAll(@PathVariable String name, @Valid @RequestBody DependencyBulkRequest request) {
    return new DependencyResponse.Outcomes(service.attachAll(name, DependencyResponseConverter.requests(request)).stream()
      .map(Dependency.Outcome::wire).toList());
  }

  @PostMapping("/dependencies/dismissals")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void dismiss(@PathVariable String name, @Valid @RequestBody DependencyBulkRequest request) {
    service.dismiss(name, DependencyResponseConverter.requests(request));
  }

  /** 200 with the link as it is now, or 204 when it was detached. */
  @PostMapping("/dependencies/{id}/review")
  public ResponseEntity<DependencyResponse> review(@PathVariable String name, @PathVariable String id,
                                                   @Valid @RequestBody DependencyReviewRequest request) {
    return service.review(name, id, request.action(), request.expectedVersionId(), request.expectedObservationId(), request.target())
      .map(dependency -> ResponseEntity.ok(DependencyResponseConverter.convert(dependency, name)))
      .orElseGet(() -> ResponseEntity.noContent().build());
  }
}
