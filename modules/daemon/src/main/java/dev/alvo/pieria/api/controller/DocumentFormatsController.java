package dev.alvo.pieria.api.controller;

import dev.alvo.pieria.api.response.DocumentFormatResponse;
import dev.alvo.pieria.documents.read.DocumentReaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** The document formats the daemon accepts. */
@RestController
@RequestMapping("/v1/document-formats")
public class DocumentFormatsController {
  private final DocumentReaders readers;

  public DocumentFormatsController(DocumentReaders readers) {
    this.readers = readers;
  }

  @GetMapping
  public List<DocumentFormatResponse> formats() {
    return readers.formats().stream()
      .map(f -> new DocumentFormatResponse(f.id(), f.displayName(), f.extensions(), f.inlineViewable()))
      .toList();
  }
}
