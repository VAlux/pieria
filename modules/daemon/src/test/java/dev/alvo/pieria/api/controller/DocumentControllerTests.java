package dev.alvo.pieria.api.controller;

import dev.alvo.pieria.api.conversion.DocumentResponseConverter;
import dev.alvo.pieria.api.error.GlobalExceptionHandler;
import dev.alvo.pieria.documents.Document;
import dev.alvo.pieria.documents.DocumentPart;
import dev.alvo.pieria.documents.DocumentService;
import dev.alvo.pieria.documents.DocumentService.Added;
import dev.alvo.pieria.documents.DocumentService.Original;
import dev.alvo.pieria.documents.DocumentSource;
import dev.alvo.pieria.documents.DocumentStatus;
import dev.alvo.pieria.documents.DocumentTrust;
import dev.alvo.pieria.documents.read.DocumentReaders;
import dev.alvo.pieria.documents.read.UnsupportedFormatException;
import dev.alvo.pieria.domain.error.ConflictException;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.error.PayloadTooLargeException;
import org.apache.tomcat.util.http.fileupload.impl.FileSizeLimitExceededException;
import org.apache.tomcat.util.http.fileupload.impl.SizeLimitExceededException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Routing, status codes and headers of the document endpoints, over a stubbed {@link DocumentService}. */
class DocumentControllerTests {
  private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");
  private static final String BASE = "/v1/profiles/p/documents";

  private DocumentService service;
  private MockMvc mvc;

  @BeforeEach
  void setUp() {
    service = Mockito.mock(DocumentService.class);
    DocumentReaders readers = DocumentReaders.standard();
    mvc = MockMvcBuilders.standaloneSetup(new DocumentController(service, new DocumentResponseConverter(readers)),
        new DocumentFormatsController(readers))
      .setControllerAdvice(new GlobalExceptionHandler())
      .build();
  }

  private static Document document(DocumentStatus status) {
    return new Document("d1", "pid", DocumentSource.FILE, "pdf", "Q3.pdf", "Q3.pdf", null, "application/pdf", 12L,
      "sha", DocumentTrust.OUTSIDE, "doc:d1", NOW, status, status == DocumentStatus.FAILED ? "boom" : null, 2, 5,
      "task-1", NOW, null, true);
  }

  @Test
  void uploadReturns202WithOneEntryPerFile() throws Exception {
    when(service.addFiles(eq("p"), any(), eq(true)))
      .thenReturn(List.of(new Added("a", false, NOW), new Added("b", true, NOW)));

    mvc.perform(multipart(BASE)
        .file(new MockMultipartFile("file", "a.md", "text/markdown", "# a".getBytes(StandardCharsets.UTF_8)))
        .file(new MockMultipartFile("file", "b.md", "text/markdown", "# b".getBytes(StandardCharsets.UTF_8)))
        .param("own", "true").param("lastModified", "1000", "2000"))
      .andExpect(status().isAccepted())
      .andExpect(jsonPath("$", hasSize(2)))
      .andExpect(jsonPath("$[0].documentId", is("a")))
      .andExpect(jsonPath("$[0].status", is("added")))
      .andExpect(jsonPath("$[0].fileName", is("a.md")))
      .andExpect(jsonPath("$[1].status", is("duplicate")))
      .andExpect(jsonPath("$[1].addedAt", is("2026-12-05T10:00:00Z")));

    @SuppressWarnings({"unchecked", "rawtypes"})
    org.mockito.ArgumentCaptor<List<DocumentService.Upload>> captor = org.mockito.ArgumentCaptor.forClass((Class) List.class);
    verify(service).addFiles(eq("p"), captor.capture(), eq(true));
    assertThat(captor.getValue()).extracting(DocumentService.Upload::fileName).containsExactly("a.md", "b.md");
    assertThat(captor.getValue()).extracting(DocumentService.Upload::lastModifiedMillis).containsExactly(1000L, 2000L);
  }

  @Test
  void uploadDefaultsToOutsideAndNoModifiedDate() throws Exception {
    when(service.addFiles(eq("p"), any(), eq(false))).thenReturn(List.of(new Added("a", false, NOW)));

    mvc.perform(multipart(BASE).file(new MockMultipartFile("file", "a.md", "text/markdown", new byte[] {'x'})))
      .andExpect(status().isAccepted());

    verify(service).addFiles(eq("p"), any(), eq(false));
  }

  @Test
  void uploadWithoutAFileIs400() throws Exception {
    mvc.perform(multipart(BASE)).andExpect(status().isBadRequest());
  }

  @Test
  void uploadRejectsOver25MbWith413() throws Exception {
    when(service.addFiles(any(), any(), anyBoolean()))
      .thenThrow(new PayloadTooLargeException("big.pdf is larger than the 25 MB limit"));

    mvc.perform(multipart(BASE).file(new MockMultipartFile("file", "big.pdf", "application/pdf", new byte[] {'x'})))
      .andExpect(status().isPayloadTooLarge())
      .andExpect(jsonPath("$.error", is("too_large")))
      .andExpect(jsonPath("$.message", is("big.pdf is larger than the 25 MB limit")));
  }

  @Test
  void springsOwnMultipartLimitAlsoGives413() throws Exception {
    when(service.addFiles(any(), any(), anyBoolean()))
      .thenThrow(new MaxUploadSizeExceededException(-1));

    mvc.perform(multipart(BASE).file(new MockMultipartFile("file", "big.pdf", "application/pdf", new byte[] {'x'})))
      .andExpect(status().isPayloadTooLarge())
      .andExpect(jsonPath("$.error", is("too_large")))
      .andExpect(jsonPath("$.message", is("The upload is larger than 25 MB")));
  }

  @Test
  void aRequestOverTheTotalLimitSaysSoAndHowToFixIt() throws Exception {
    when(service.addFiles(any(), any(), anyBoolean())).thenThrow(new MaxUploadSizeExceededException(-1,
      new IllegalStateException(new SizeLimitExceededException("request too large", 120L << 20, 100L << 20))));

    mvc.perform(multipart(BASE).file(new MockMultipartFile("file", "big.pdf", "application/pdf", new byte[] {'x'})))
      .andExpect(status().isPayloadTooLarge())
      .andExpect(jsonPath("$.error", is("too_large")))
      .andExpect(jsonPath("$.message", is("The upload is larger than 100 MB in total \u2014 add fewer files at a time")));
  }

  @Test
  void aFileOverTheFileLimitIsNamed() throws Exception {
    FileSizeLimitExceededException tooBig = new FileSizeLimitExceededException("file too large", 30L << 20, 25L << 20);
    tooBig.setFileName("big.pdf");
    when(service.addFiles(any(), any(), anyBoolean()))
      .thenThrow(new MaxUploadSizeExceededException(-1, new IllegalStateException(tooBig)));

    mvc.perform(multipart(BASE).file(new MockMultipartFile("file", "big.pdf", "application/pdf", new byte[] {'x'})))
      .andExpect(status().isPayloadTooLarge())
      .andExpect(jsonPath("$.error", is("too_large")))
      .andExpect(jsonPath("$.message", is("big.pdf is larger than the 25 MB limit")));
  }

  @Test
  void unsupportedFileGives415WithTheReaderMessage() throws Exception {
    when(service.addFiles(any(), any(), anyBoolean()))
      .thenThrow(new UnsupportedFormatException("x.exe isn't a supported format. Accepted: PDF, DOCX"));

    mvc.perform(multipart(BASE).file(new MockMultipartFile("file", "x.exe", "application/octet-stream", new byte[] {'x'})))
      .andExpect(status().isUnsupportedMediaType())
      .andExpect(jsonPath("$.error", is("unsupported_format")))
      .andExpect(jsonPath("$.message", is("x.exe isn't a supported format. Accepted: PDF, DOCX")));
  }

  @Test
  void addLinkReturns202() throws Exception {
    when(service.addLink("p", "https://example.com/a")).thenReturn(new Added("l1", false, NOW));

    mvc.perform(post(BASE + "/link").contentType("application/json").content("{\"url\":\"https://example.com/a\"}"))
      .andExpect(status().isAccepted())
      .andExpect(jsonPath("$", hasSize(1)))
      .andExpect(jsonPath("$[0].documentId", is("l1")))
      .andExpect(jsonPath("$[0].status", is("added")))
      .andExpect(jsonPath("$[0].fileName").doesNotExist());
  }

  @Test
  void refusedLinkIs400WithTheMessage() throws Exception {
    when(service.addLink(any(), any())).thenThrow(new IllegalArgumentException("only http and https links are accepted"));

    mvc.perform(post(BASE + "/link").contentType("application/json").content("{\"url\":\"ftp://x\"}"))
      .andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.error", is("bad_request")))
      .andExpect(jsonPath("$.message", is("only http and https links are accepted")));
  }

  @Test
  void blankLinkIs400() throws Exception {
    mvc.perform(post(BASE + "/link").contentType("application/json").content("{\"url\":\" \"}"))
      .andExpect(status().isBadRequest());
  }

  @Test
  void addTextReturns202AndPassesTitleAndOwn() throws Exception {
    when(service.addText("p", "hello", "Greeting", true)).thenReturn(new Added("t1", true, NOW));

    mvc.perform(post(BASE + "/text").contentType("application/json")
        .content("{\"text\":\"hello\",\"title\":\"Greeting\",\"own\":true}"))
      .andExpect(status().isAccepted())
      .andExpect(jsonPath("$[0].documentId", is("t1")))
      .andExpect(jsonPath("$[0].status", is("duplicate")));
  }

  @Test
  void blankTextIs400() throws Exception {
    mvc.perform(post(BASE + "/text").contentType("application/json").content("{\"text\":\"\"}"))
      .andExpect(status().isBadRequest());
  }

  @Test
  void listReturnsThePageWithDefaults() throws Exception {
    when(service.list("p", 50, 0)).thenReturn(new DocumentService.Page(List.of(document(DocumentStatus.READY)), 7));

    mvc.perform(get(BASE))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.total", is(7)))
      .andExpect(jsonPath("$.items", hasSize(1)))
      .andExpect(jsonPath("$.items[0].id", is("d1")))
      .andExpect(jsonPath("$.items[0].source", is("file")))
      .andExpect(jsonPath("$.items[0].format", is("pdf")))
      .andExpect(jsonPath("$.items[0].formatName", is("PDF document")))
      .andExpect(jsonPath("$.items[0].trust", is("outside")))
      .andExpect(jsonPath("$.items[0].status", is("ready")))
      .andExpect(jsonPath("$.items[0].partCount", is(2)))
      .andExpect(jsonPath("$.items[0].memoryCount", is(5)))
      .andExpect(jsonPath("$.items[0].byteSize", is(12)))
      .andExpect(jsonPath("$.items[0].addedAt", is("2026-12-05T10:00:00Z")))
      .andExpect(jsonPath("$.items[0].finishedAt", nullValue()))
      .andExpect(jsonPath("$.items[0].taskId", is("task-1")));
  }

  @Test
  void listPassesLimitAndOffsetAndMapsBadValuesTo400() throws Exception {
    when(service.list("p", 10, 20)).thenReturn(new DocumentService.Page(List.of(), 0));
    mvc.perform(get(BASE).param("limit", "10").param("offset", "20")).andExpect(status().isOk());

    when(service.list(eq("p"), eq(999), anyInt())).thenThrow(new IllegalArgumentException("limit must be between 1 and 200"));
    mvc.perform(get(BASE).param("limit", "999")).andExpect(status().isBadRequest());
  }

  @Test
  void getReturnsTheDocumentWithItsParts() throws Exception {
    when(service.get("p", "d1", true)).thenReturn(new DocumentService.Detail(document(DocumentStatus.READY),
      List.of(new DocumentPart("d1", 0, Map.of("page", 1), "page 1", "hello"))));

    mvc.perform(get(BASE + "/d1"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.document.id", is("d1")))
      .andExpect(jsonPath("$.parts", hasSize(1)))
      .andExpect(jsonPath("$.parts[0].idx", is(0)))
      .andExpect(jsonPath("$.parts[0].locator.page", is(1)))
      .andExpect(jsonPath("$.parts[0].label", is("page 1")))
      .andExpect(jsonPath("$.parts[0].text", is("hello")));
  }

  @Test
  void getWithPartsFalseAsksTheServiceNotToReadThem() throws Exception {
    when(service.get("p", "d1", false)).thenReturn(new DocumentService.Detail(document(DocumentStatus.READY), List.of()));

    mvc.perform(get(BASE + "/d1").param("parts", "false"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.document.id", is("d1")))
      .andExpect(jsonPath("$.parts", hasSize(0)));
    verify(service).get("p", "d1", false);
  }

  @Test
  void unknownDocumentIs404() throws Exception {
    when(service.get(any(), any(), anyBoolean())).thenThrow(NotFoundException.document("zz"));
    when(service.original(any(), any())).thenThrow(NotFoundException.document("zz"));

    mvc.perform(get(BASE + "/zz")).andExpect(status().isNotFound());
    mvc.perform(get(BASE + "/zz/original")).andExpect(status().isNotFound());
  }

  @Test
  void retryOfFailedDocumentReturnsItQueued() throws Exception {
    when(service.retry("p", "d1")).thenReturn(document(DocumentStatus.QUEUED));

    mvc.perform(post(BASE + "/d1/retry"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.status", is("queued")));
  }

  @Test
  void retryOfReadyDocumentGives409() throws Exception {
    when(service.retry("p", "d1")).thenThrow(new ConflictException("Only a failed document can be retried"));

    mvc.perform(post(BASE + "/d1/retry"))
      .andExpect(status().isConflict())
      .andExpect(jsonPath("$.error", is("conflict")));
  }

  @Test
  void forgetReturns204() throws Exception {
    mvc.perform(delete(BASE + "/d1")).andExpect(status().isNoContent());
    verify(service).forget("p", "d1");
  }

  @Test
  void forgetThatCannotStopTheRunningIngestGives409() throws Exception {
    doThrow(new ConflictException("still running")).when(service).forget("p", "d1");

    mvc.perform(delete(BASE + "/d1")).andExpect(status().isConflict());
  }

  @Test
  void originalHeadersForPdfAreInline() throws Exception {
    when(service.original("p", "d1"))
      .thenReturn(new Original(new byte[] {1, 2, 3}, "application/pdf", "Q3 report.pdf", true));

    mvc.perform(get(BASE + "/d1/original"))
      .andExpect(status().isOk())
      .andExpect(header().string("Content-Type", "application/pdf"))
      .andExpect(header().string("X-Content-Type-Options", "nosniff"))
      .andExpect(header().string("Content-Disposition", "inline; filename*=UTF-8''Q3%20report.pdf"))
      .andExpect(header().doesNotExist("Content-Security-Policy"))
      .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().bytes(new byte[] {1, 2, 3}));
  }

  @Test
  void originalHeadersForHtmlAreAttachmentWithSandbox() throws Exception {
    when(service.original("p", "d1"))
      .thenReturn(new Original("<script>x</script>".getBytes(StandardCharsets.UTF_8), "text/html", "page.html", false));

    mvc.perform(get(BASE + "/d1/original"))
      .andExpect(status().isOk())
      .andExpect(header().string("Content-Type", "text/html"))
      .andExpect(header().string("X-Content-Type-Options", "nosniff"))
      .andExpect(header().string("Content-Security-Policy", "sandbox"))
      .andExpect(header().string("Content-Disposition",
        "attachment; filename=\"page.html\"; filename*=UTF-8''page.html"));
  }

  @Test
  void hostileFileNameIsSanitized() throws Exception {
    when(service.original("p", "d1")).thenReturn(
      new Original(new byte[] {1}, "application/octet-stream", "Отчёт \"Q3\"\r\n.pdf", false));

    String disposition = mvc.perform(get(BASE + "/d1/original")).andExpect(status().isOk())
      .andReturn().getResponse().getHeader("Content-Disposition");

    assertThat(disposition).doesNotContain("\r", "\n");
    String quoted = disposition.substring(disposition.indexOf('"') + 1, disposition.lastIndexOf("\";"));
    assertThat(quoted).doesNotContain("\"", "\\", ";").isEqualTo("_____ _Q3___.pdf");
    assertThat(disposition).contains("filename*=UTF-8''%D0%9E%D1%82%D1%87%D1%91%D1%82%20%22Q3%22%0D%0A.pdf");
  }

  @Test
  void formatsEndpointListsAllFourteen() throws Exception {
    mvc.perform(get("/v1/document-formats"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$", hasSize(14)))
      .andExpect(jsonPath("$[?(@.id == 'pdf')].displayName").value("PDF document"))
      .andExpect(jsonPath("$[?(@.id == 'pdf')].inlineViewable").value(true))
      .andExpect(jsonPath("$[0].id", is("pdf")))
      .andExpect(jsonPath("$[0].extensions", is(List.of("pdf"))))
      .andExpect(jsonPath("$[?(@.id == 'html')].inlineViewable").value(false));
  }

  @Test
  void patchDocumentSetsSynthesis() throws Exception {
    when(service.update("p", "d1", false)).thenReturn(document(DocumentStatus.READY).withSynthesis(false));

    mvc.perform(patch(BASE + "/d1").contentType("application/json").content("{\"synthesis\":false}"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.synthesis", is(false)));
  }

  @Test
  void patchUnknownDocumentIs404() throws Exception {
    when(service.update(eq("p"), eq("nope"), any())).thenThrow(new NotFoundException("document not found: nope"));

    mvc.perform(patch(BASE + "/nope").contentType("application/json").content("{\"synthesis\":true}"))
      .andExpect(status().isNotFound());
  }
}
