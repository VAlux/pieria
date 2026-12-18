package dev.alvo.pieria.api.controller;

import dev.alvo.pieria.api.request.DocumentLinkRequest;
import dev.alvo.pieria.api.request.DocumentTextRequest;
import dev.alvo.pieria.api.request.UpdateDocumentRequest;
import dev.alvo.pieria.api.response.DocumentAddedResponse;
import dev.alvo.pieria.api.response.DocumentDetailResponse;
import dev.alvo.pieria.api.response.DocumentPageResponse;
import dev.alvo.pieria.api.response.DocumentResponse;
import dev.alvo.pieria.documents.Document;
import dev.alvo.pieria.documents.DocumentService;
import dev.alvo.pieria.documents.DocumentService.Added;
import dev.alvo.pieria.documents.DocumentService.Original;
import dev.alvo.pieria.documents.DocumentService.Upload;
import jakarta.validation.Valid;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Drop-in documents of a space: add files, links and text, read them back, retry and forget them. */
@RestController
@RequestMapping("/v1/profiles/{name}/documents")
public class DocumentController {
  private final DocumentService documents;
  private final Converter<Document, DocumentResponse> converter;

  public DocumentController(DocumentService documents, Converter<Document, DocumentResponse> converter) {
    this.documents = documents;
    this.converter = converter;
  }

  /** One or more {@code file} parts; {@code lastModified} (epoch ms) is parallel to them when sent. */
  @PostMapping(consumes = "multipart/form-data")
  @ResponseStatus(HttpStatus.ACCEPTED)
  public List<DocumentAddedResponse> addFiles(@PathVariable String name,
                                              @RequestParam("file") List<MultipartFile> files,
                                              @RequestParam(name = "own", defaultValue = "false") boolean own,
                                              @RequestParam(name = "lastModified", required = false) List<Long> lastModified) {
    List<Upload> uploads = new ArrayList<>(files.size());
    for (int i = 0; i < files.size(); i++) {
      MultipartFile file = files.get(i);
      Long modified = lastModified != null && i < lastModified.size() ? lastModified.get(i) : null;
      try {
        uploads.add(new Upload(file.getOriginalFilename(), file.getBytes(), modified));
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
    List<Added> added = documents.addFiles(name, uploads, own);
    List<DocumentAddedResponse> response = new ArrayList<>(added.size());
    for (int i = 0; i < added.size(); i++) {
      response.add(added(added.get(i), uploads.get(i).fileName()));
    }
    return response;
  }

  @PostMapping("/link")
  @ResponseStatus(HttpStatus.ACCEPTED)
  public List<DocumentAddedResponse> addLink(@PathVariable String name, @Valid @RequestBody DocumentLinkRequest request) {
    return List.of(added(documents.addLink(name, request.url()), null));
  }

  @PostMapping("/text")
  @ResponseStatus(HttpStatus.ACCEPTED)
  public List<DocumentAddedResponse> addText(@PathVariable String name, @Valid @RequestBody DocumentTextRequest request) {
    return List.of(added(documents.addText(name, request.text(), request.title(), Boolean.TRUE.equals(request.own())), null));
  }

  @GetMapping
  public DocumentPageResponse list(@PathVariable String name,
                                   @RequestParam(name = "limit", defaultValue = "50") int limit,
                                   @RequestParam(name = "offset", defaultValue = "0") int offset) {
    DocumentService.Page page = documents.list(name, limit, offset);
    return new DocumentPageResponse(page.items().stream().map(converter::convert).toList(), page.total());
  }

  @GetMapping("/{id}")
  public DocumentDetailResponse get(@PathVariable String name, @PathVariable String id,
                                    @RequestParam(name = "parts", defaultValue = "true") boolean parts) {
    DocumentService.Detail detail = documents.get(name, id, parts);
    return new DocumentDetailResponse(converter.convert(detail.document()), detail.parts().stream()
      .map(p -> new DocumentDetailResponse.Part(p.idx(), p.locator(), p.label(), p.text())).toList());
  }

  /**
   * The original bytes. A format that opens safely in the browser is served inline; anything else is
   * a sandboxed download. {@code nosniff} always, so the stored media type is the one that counts.
   */
  @GetMapping("/{id}/original")
  public ResponseEntity<byte[]> original(@PathVariable String name, @PathVariable String id) {
    Original original = documents.original(name, id);
    ResponseEntity.BodyBuilder response = ResponseEntity.ok()
      .header(HttpHeaders.CONTENT_TYPE, original.mediaType())
      .header("X-Content-Type-Options", "nosniff");
    String encoded = percentEncode(original.fileName());
    if (original.inline()) {
      response.header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename*=UTF-8''" + encoded);
    } else {
      response.header(HttpHeaders.CONTENT_DISPOSITION,
        "attachment; filename=\"" + asciiFallback(original.fileName()) + "\"; filename*=UTF-8''" + encoded);
      response.header("Content-Security-Policy", "sandbox");
    }
    return response.body(original.bytes());
  }

  @PatchMapping("/{id}")
  public DocumentResponse update(@PathVariable String name, @PathVariable String id,
                                 @RequestBody UpdateDocumentRequest request) {
    return converter.convert(documents.update(name, id, request.synthesis()));
  }

  @PostMapping("/{id}/retry")
  public DocumentResponse retry(@PathVariable String name, @PathVariable String id) {
    return converter.convert(documents.retry(name, id));
  }

  @DeleteMapping("/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void forget(@PathVariable String name, @PathVariable String id) {
    documents.forget(name, id);
  }

  private static DocumentAddedResponse added(Added added, String fileName) {
    return new DocumentAddedResponse(added.documentId(), added.duplicate() ? "duplicate" : "added", fileName,
      added.addedAt().toString());
  }

  /** Anything outside printable ASCII, and the characters that break a quoted value, becomes an underscore. */
  static String asciiFallback(String fileName) {
    StringBuilder out = new StringBuilder(fileName.length());
    for (char c : fileName.toCharArray()) {
      out.append(c < 0x20 || c > 0x7E || c == '"' || c == '\\' || c == ';' ? '_' : c);
    }
    return out.toString();
  }

  /** RFC 5987 {@code ext-value} encoding of the UTF-8 bytes. */
  static String percentEncode(String value) {
    StringBuilder out = new StringBuilder();
    for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
      char c = (char) (b & 0xFF);
      if (c < 0x80 && (Character.isLetterOrDigit(c) || "!#$&+-.^_`|~".indexOf(c) >= 0)) {
        out.append(c);
      } else {
        out.append('%').append(String.format("%02X", b & 0xFF));
      }
    }
    return out.toString();
  }
}
