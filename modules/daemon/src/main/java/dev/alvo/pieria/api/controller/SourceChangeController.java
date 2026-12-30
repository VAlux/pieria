package dev.alvo.pieria.api.controller;

import dev.alvo.pieria.api.request.SourceChangeRequest;
import dev.alvo.pieria.api.response.SourceChangeResponse;
import dev.alvo.pieria.source.SourceChangeService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Changes at the outside sources of one space. A comparison is decided one at a time, by a person. */
@RestController
@RequestMapping("/v1/profiles/{name}/source-changes")
public class SourceChangeController {

  private final SourceChangeService service;

  public SourceChangeController(SourceChangeService service) {
    this.service = service;
  }

  /** {@code state} can be given more than once. What waits for a decision comes first. */
  @GetMapping
  public SourceChangeResponse.Page list(@PathVariable String name,
                                        @RequestParam(required = false) String source,
                                        @RequestParam(required = false) List<String> state,
                                        @RequestParam(required = false) Boolean pending,
                                        @RequestParam(required = false) String from,
                                        @RequestParam(required = false) String to,
                                        @RequestParam(defaultValue = "50") int limit,
                                        @RequestParam(required = false) String cursor) {
    return service.list(name, source, state, pending, from, to, cursor, limit);
  }

  @GetMapping("/counts")
  public List<SourceChangeResponse.Counts> counts(@PathVariable String name, @RequestParam(required = false) String since) {
    return service.counts(name, since);
  }

  @GetMapping("/{id}")
  public SourceChangeResponse.Comparison compare(@PathVariable String name, @PathVariable String id) {
    return service.compare(name, id);
  }

  @PostMapping("/{id}/preview")
  public SourceChangeResponse.Preview preview(@PathVariable String name, @PathVariable String id,
                                              @Valid @RequestBody SourceChangeRequest request) {
    return service.preview(name, id, request);
  }

  @PostMapping("/{id}/apply")
  public SourceChangeResponse.Applied apply(@PathVariable String name, @PathVariable String id,
                                            @Valid @RequestBody SourceChangeRequest request) {
    return service.apply(name, id, request);
  }
}
