package dev.alvo.pieria.api.controller;

import dev.alvo.pieria.api.request.FolderLinkRequest;
import dev.alvo.pieria.api.response.FolderLinkResponse;
import dev.alvo.pieria.domain.freshness.FolderLink;
import dev.alvo.pieria.freshness.FolderLinkService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The folders whose work a memory matters to. Files and symbols are dependencies instead, see {@link FreshnessController}. */
@RestController
@RequestMapping("/v1/profiles/{name}")
public class FolderLinkController {

  private final FolderLinkService service;

  public FolderLinkController(FolderLinkService service) {
    this.service = service;
  }

  private static FolderLinkResponse convert(FolderLink link) {
    return new FolderLinkResponse(link.id(), link.memoryId(), link.repository(), link.path(), link.linkedAt());
  }

  @GetMapping("/memories/{memoryId}/folders")
  public FolderLinkResponse.Listing ofMemory(@PathVariable String name, @PathVariable String memoryId,
                                             @RequestParam(required = false) String asOf,
                                             @RequestParam(required = false) String knownAsOf) {
    return new FolderLinkResponse.Listing(service.ofMemory(name, memoryId, asOf, knownAsOf).stream()
      .map(FolderLinkController::convert).toList());
  }

  /** 201 for a new link, 200 with the one already made between the same two. */
  @PostMapping("/memories/{memoryId}/folders")
  public ResponseEntity<FolderLinkResponse> attach(@PathVariable String name, @PathVariable String memoryId,
                                                   @Valid @RequestBody FolderLinkRequest request) {
    var attached = service.attach(name, memoryId, request.revisionId(), request.repositoryId(), request.path());
    return ResponseEntity.status(attached.created() ? HttpStatus.CREATED : HttpStatus.OK).body(convert(attached.link()));
  }

  @DeleteMapping("/folders/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void detach(@PathVariable String name, @PathVariable String id) {
    service.detach(name, id);
  }
}
