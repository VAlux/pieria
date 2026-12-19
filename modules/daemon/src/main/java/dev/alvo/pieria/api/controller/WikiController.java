package dev.alvo.pieria.api.controller;

import dev.alvo.pieria.api.request.WikiWriteRequest;
import dev.alvo.pieria.api.response.WikiCurationResponse;
import dev.alvo.pieria.api.response.WikiResponse.Card;
import dev.alvo.pieria.api.response.WikiResponse.Overview;
import dev.alvo.pieria.api.response.WikiResponse.Page;
import dev.alvo.pieria.api.response.WikiResponse.Status;
import dev.alvo.pieria.api.response.WikiResponse.TaskStarted;
import dev.alvo.pieria.wiki.WikiBuildService;
import dev.alvo.pieria.wiki.WikiException;
import dev.alvo.pieria.wiki.WikiService;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The profile's wiki: outline, status, pages, search, and the tasks that write it. */
@RestController
@RequestMapping("/v1/profiles/{name}/wiki")
public class WikiController {
  private final WikiService wiki;
  private final WikiBuildService builds;

  public WikiController(WikiService wiki, WikiBuildService builds) {
    this.wiki = wiki;
    this.builds = builds;
  }

  @GetMapping({"", "/"})
  public Overview overview(@PathVariable String name) {
    return wiki.overview(name);
  }

  @GetMapping("/status")
  public Status status(@PathVariable String name) {
    return wiki.status(name);
  }

  @GetMapping("/curation")
  public WikiCurationResponse curation(@PathVariable String name) {
    return wiki.curation(name);
  }

  @GetMapping("/pages/{id}")
  public Page page(@PathVariable String name, @PathVariable String id) {
    return wiki.page(name, id);
  }

  @PostMapping("/pages/{id}/write")
  @ResponseStatus(HttpStatus.ACCEPTED)
  public TaskStarted write(@PathVariable String name, @PathVariable String id,
                           @RequestBody(required = false) WikiWriteRequest request) {
    return builds.write(name, id, request == null ? null : request.use());
  }

  @PostMapping("/build")
  @ResponseStatus(HttpStatus.ACCEPTED)
  public TaskStarted build(@PathVariable String name, @RequestParam(required = false) Integer articles,
                           @RequestParam(defaultValue = "false") boolean force) {
    return builds.start(name, articles, force);
  }

  @GetMapping("/search")
  public List<Card> search(@PathVariable String name, @RequestParam(defaultValue = "") String q,
                           @RequestParam(defaultValue = "20") int limit) {
    return wiki.search(name, q, limit);
  }

  @ExceptionHandler(WikiException.class)
  public ResponseEntity<Map<String, String>> error(WikiException e) {
    return ResponseEntity.status(e.status()).header("Cache-Control", "no-store")
      .body(Map.of("code", e.getMessage()));
  }
}
