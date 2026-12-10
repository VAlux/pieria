# Drop-in Documents Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** The person drops a link, a file in one of 14 formats, or pasted text in the console; Pieria
keeps the original, ingests it in the background, and stamps every resulting memory with a citation
(document + page/slide/section/sheet-rows/chapter) that opens the original.

**Architecture:** A new plain-Java Gradle module `document-readers` holds one reader class per format
behind `DocumentReader`, an explicit registry, and shared safe building blocks. The daemon gains a
`documents` feature (table, on-disk originals, one-at-a-time worker, `DocumentIngestor`) that turns a
document's parts into one message each in session `doc:<id>` and calls the existing
`IngestionService.ingestDetailed` with an optional `IngestCitations`, from which Java stamps
`payload.citation` using the model's `source_message_index`. The console gets an Add drawer, a
Documents screen, a document view and a citation chip.

**Tech Stack:** Java 25, Spring Boot 4.0.6, Gradle Kotlin DSL, SQLite + Flyway, JDK `java.util.zip`
and StAX, jsoup 1.16.1, Apache Tika PDF module 3.3.1; React 19 + TanStack Query + react-router +
vitest in `console/`.

**Spec:** `docs/superpowers/specs/2026-12-04-drop-in-documents-design.md` (read it; section and call
numbers below refer to it).

## Global Constraints

- No new third-party dependency anywhere. jsoup moves into `shared`; Tika's PDF module (with its
  exclusions, copied verbatim) moves from `daemon` into `document-readers`.
- No `AutoDetectParser`, no `ServiceLoader`, no runtime plug-ins; readers are listed explicitly in
  `DocumentReaders.standard()`.
- No charset outside UTF-8, UTF-16, ISO-8859-1 and US-ASCII; Windows-1252 is a 32-entry table in Java.
- `document-readers` has no Spring, storage, model or network code. It depends only on `shared` and
  `org.apache.tika:tika-core:3.3.1` + `org.apache.tika:tika-parser-pdf-module:3.3.1`.
- `shared` stays a plain `java-library`; new HTTP DTOs go in `dev.alvo.pieria.api.request` /
  `dev.alvo.pieria.api.response` (auto-registered for native reflection by `ApiContractFeature`).
- Per-file limit 25 MB (`pieria.documents.max-file-bytes=26214400`), multipart request limit 4× it,
  `spreadsheet-rows-per-part=50`, `fetch-timeout=30s`, fetch connect timeout 10 s, at most 5 redirects.
- Reader safety limits (constants in `ReadLimits.standard()`): 10,000 zip entries; 100 MB per entry
  and 200 MB total uncompressed; OpenDocument repeat runs expand at most 1,000 times and only when
  they hold a value; 2,000,000 non-empty cells per workbook; part text at most 7,000 chars.
- Session id `doc:<documentId>`; outside-document source id `doc-` + first 16 hex chars of the
  document id; harvest source ids starting with `doc-` are rejected.
- Message role `document`; provenance line `<format display name> — <title>, <label>:` then a blank
  line, then the part text.
- Every existing `ingestDetailed` caller passes no citations and must produce byte-identical prompts
  and payloads, except that a model-supplied `citation` payload key is now always removed.
- Controllers: parse → one service call → map. Services take and return domain types.
- Tests named `*Tests`; fakes for the model (`FakeModelGateway`); no production test seams.
- Verify with `./gradlew test` (and `cd console && npm test && npm run typecheck`). Never run
  `nativeCompile`, `nativeDist` or `deployLocal`; the owner runs `nativeCompile` at the end.
- Commit after each task with a plain-sentence message (repository style), on branch
  `feature/m2-drop-in-documents`.

## Review Focus

1. **Upper-case or missing extensions** (`REPORT.PDF`, a download saved as `file`): recognized by
   extension case-insensitively, else by signature. Test in Task 1 (`DocumentReadersTests`).
2. **Spreadsheets with blank or duplicate header cells, or leading empty rows**: blank headers become
   `Column C` (by column letter), duplicates get ` (2)`, leading empty rows are skipped. Test in
   Task 3 (`TableRendererTests`).
3. **A document with no extractable text** (scanned PDF, empty DOCX): the document ends `failed` with
   "no readable text found — scanned PDFs and images need OCR, which isn't supported yet", not
   `ready` with zero memories. Test in Task 15.
4. **Non-ASCII or hostile file names** (`Отчёт "Q3"\r\n.pdf`) in `Content-Disposition`: ASCII
   fallback `filename="_Q3_.pdf"`-style plus RFC 5987 `filename*=UTF-8''…`, never a raw quote or CR/LF.
   Test in Task 17.
5. **The same file twice in one upload, or two concurrent drops**: one document; the second entry is
   `duplicate`. Test in Task 16.

---

## File map

```
modules/document-readers/                       (new module)
  build.gradle.kts
  README.md                                     interface, building blocks, "adding a format"
  src/main/java/dev/alvo/pieria/documents/read/
    DocumentReader.java  DocumentFormat.java  ReadInput.java  ReadDocument.java  ReadPart.java
    ReadLimits.java  Probe.java  UnreadableDocumentException.java  UnsupportedFormatException.java
    DocumentReaders.java                        registry + detection
    support/  SafeZip.java  SafeXml.java  TextDecoding.java  SectionSplitter.java
              TableRenderer.java  OoxmlPackage.java  OdfPackage.java
    formats/  PdfReader.java  DocxReader.java  XlsxReader.java  PptxReader.java
              OdtReader.java  OdsReader.java  OdpReader.java  DelimitedTextReader.java
              PlainTextReader.java  MarkdownReader.java  RtfReader.java  HtmlReader.java  EpubReader.java
  src/test/java/dev/alvo/pieria/documents/read/
    DocumentReaderContractTests.java  DocumentReadersTests.java  Fixtures.java (zip/xml builders)
    support/*Tests.java   formats/<Reader>Tests.java (one per reader class)
  src/test/resources/fixtures/two-pages.pdf     (generated once, see Task 10)

modules/shared/src/main/java/dev/alvo/pieria/
  tools/html/HtmlToMarkdown.java                moved from harvesters
  tools/net/AddressGuard.java                   moved from harvesters, + local-network mode
  api/response/Citation.java  DocumentResponse.java  DocumentDetailResponse.java
  api/response/DocumentAddedResponse.java  DocumentFormatResponse.java
  api/request/DocumentLinkRequest.java  DocumentTextRequest.java

modules/daemon/src/main/
  resources/db/migration/V13__documents.sql
  java/dev/alvo/pieria/domain/memory/  IngestCitations.java  MemoryCitations.java
  java/dev/alvo/pieria/documents/
    Document.java  DocumentPart.java  DocumentSource.java  DocumentTrust.java  DocumentStatus.java
    DocumentStore.java  SqliteDocumentStore.java  DocumentFiles.java  DocumentIdentity.java
    DocumentProperties.java (config/)  LinkFetcher.java  DocumentIngestor.java  DocumentService.java
    DocumentWorker.java  DocumentScheduler.java  DocumentReadersConfig.java
  java/dev/alvo/pieria/harvest/SessionMemories.java   extracted "forget except corrections"
  java/dev/alvo/pieria/api/controller/DocumentController.java  DocumentFormatsController.java
  java/dev/alvo/pieria/api/conversion/DocumentResponseConverter.java

console/src/
  api/documents.ts  api/documents.test.ts
  features/documents/  AddDrawer.tsx  DocumentsPage.tsx  DocumentView.tsx  CitationChip.tsx
                       documents.module.css  *.test.tsx
```

---

## Phase A — the readers module

### Task 1: Module, reader API, registry, contract tests, text decoding and section splitting

**Files:**
- Modify: `settings.gradle.kts` (add `"document-readers"` to both lists)
- Create: `modules/document-readers/build.gradle.kts`, the API files in `documents/read/`,
  `support/TextDecoding.java`, `support/SectionSplitter.java`
- Modify: `modules/daemon/src/main/java/dev/alvo/pieria/onboarding/ContentIngestor.java:136-190`
  (`splitIntoSections` and `hardSplit` delegate to `SectionSplitter`)
- Modify: `modules/daemon/build.gradle.kts` (add `implementation(project(":document-readers"))`)
- Test: `DocumentReaderContractTests.java`, `DocumentReadersTests.java`, `support/TextDecodingTests.java`,
  `support/SectionSplitterTests.java`

**Interfaces:**
- Produces (package `dev.alvo.pieria.documents.read`):
  - `interface DocumentReader { DocumentFormat format(); boolean recognizes(Probe probe); ReadDocument read(ReadInput input); default boolean signatureOnly() { return false; } }`
    (`signatureOnly` = the format has a reliable binary signature, so it may be detected without its extension)
  - `record DocumentFormat(String id, String displayName, List<String> extensions, List<String> mediaTypes, String originalMediaType, boolean inlineViewable)`
  - `record ReadInput(byte[] bytes, String fileName, String url, ReadLimits limits)`
  - `record ReadDocument(String title, Instant date, List<ReadPart> parts)` — title and date nullable
  - `record ReadPart(Map<String, Object> locator, String label, String text)` — locator keys from
    `page, slide, title, sheet, firstRow, lastRow, overview, chapter, section`; insertion-ordered
  - `record ReadLimits(int maxZipEntries, long maxEntryBytes, long maxTotalBytes, int maxRepeat, long maxCells, int maxPartChars, int rowsPerPart)`
    with `static ReadLimits standard()` = `(10_000, 100 MB, 200 MB, 1_000, 2_000_000, 7_000, 50)` and
    `ReadLimits withRowsPerPart(int)`
  - `final class Probe` — `static Probe of(byte[] bytes, String fileName, ReadLimits limits)`;
    `String extension()` (lower-case, no dot, `""` if none); `boolean startsWith(byte... prefix)`;
    `boolean startsWithAscii(String prefix)`; `String headAscii()` (first 8 KB as ISO-8859-1);
    `boolean isZip()`; `List<String> zipEntries()` (in file order; empty for non-zips);
    `String zipEntryText(String name)` (UTF-8 text of `mimetype`, `[Content_Types].xml`,
    `META-INF/container.xml` only, else null). A corrupt zip yields `isZip()==true` with no entries.
  - `class UnreadableDocumentException extends RuntimeException` (message is for people)
  - `class UnsupportedFormatException extends RuntimeException` (message is for people)
  - `final class DocumentReaders` — `static DocumentReaders standard()`; `DocumentReaders(List<DocumentReader>)`;
    `List<DocumentFormat> formats()`; `DocumentReader byId(String formatId)` (throws
    `UnsupportedFormatException`); `DocumentReader forFile(String fileName, byte[] bytes)`;
    `DocumentReader forLink(String contentType, String url, byte[] bytes)`; `DocumentReader forPastedText()`
  - `support.TextDecoding.decode(byte[] bytes) -> String`
  - `support.SectionSplitter`: `record Section(String heading, String text)`;
    `static List<Section> byHeadings(String markdown)` (splits at `#`/`##` lines — today's
    `ContentIngestor.SECTION_HEADING` — heading null for text before the first heading);
    `static List<String> pack(String text, int maxChars)` (today's `hardSplit` logic: paragraph, then
    line, then hard boundary)

- [ ] **Step 1: Create the module.** `build.gradle.kts`: plugins `java-library` and
  `io.spring.dependency-management` with the Spring Boot BOM import (copy `shared`'s header);
  dependencies `api(project(":shared"))`, JUnit/AssertJ test deps as in `shared`. Add the module to
  both lists in `settings.gradle.kts`. Run `./gradlew :document-readers:compileJava` → BUILD SUCCESSFUL.

- [ ] **Step 2: Write the failing tests.**

```java
// TextDecodingTests
@Test void stripsUtf8Bom()         { assertThat(TextDecoding.decode(bytes(0xEF,0xBB,0xBF,'h','i'))).isEqualTo("hi"); }
@Test void decodesUtf16WithBom()   { assertThat(TextDecoding.decode("hé".getBytes(UTF_16))).isEqualTo("hé"); }
@Test void fallsBackToWindows1252(){ assertThat(TextDecoding.decode(bytes(0x93,'q',0x94,' ',0x80))).isEqualTo("“q” €"); }
@Test void refusesBinary()         { assertThatThrownBy(() -> TextDecoding.decode(bytes('a',0,'b')))
                                        .isInstanceOf(UnreadableDocumentException.class); }
// SectionSplitterTests
@Test void splitsAtHeadingsKeepingPreamble() {
  assertThat(SectionSplitter.byHeadings("intro\n# A\none\n## B\ntwo"))
    .containsExactly(new Section(null, "intro"), new Section("A", "# A\none"), new Section("B", "## B\ntwo")); }
@Test void packNeverExceedsMax() { assertThat(SectionSplitter.pack("x".repeat(20_000), 7_000)).allMatch(p -> p.length() <= 7_000).hasSize(3); }
// DocumentReadersTests (uses two stub readers declared in the test: "pdf"-like signature reader and an
// extension-only "txt" reader)
@Test void extensionIsCaseInsensitive()       // forFile("REPORT.PDF", "%PDF-1.7…") -> pdf stub
@Test void unknownExtensionFallsBackToSignature() // forFile("file", "%PDF-…") -> pdf stub
@Test void extensionMustAgreeWithBytes()      // forFile("a.pdf", "hello") -> UnsupportedFormatException
@Test void oleContainerGetsTheLegacyOfficeMessage() // forFile("a.doc", D0 CF 11 E0 …) message contains
                                              // "old Office files (.doc, .xls, .ppt) and password-protected Office files aren't supported yet"
@Test void noTwoReadersClaimTheSameExtension() // over DocumentReaders.standard()
@Test void everyRegisteredReaderHasAContractTest() // for each reader in standard():
   // Class.forName(reader.getClass().getName() + "Tests") exists and extends DocumentReaderContractTests
@Test void linkUsesContentTypeThenUrlExtensionThenSignature()
@Test void pastedTextIsMarkdown()              // forPastedText().format().id() == "md" (add once MarkdownReader exists, Task 3)
```

`DocumentReaderContractTests` (abstract; each reader's test class extends it):

```java
protected abstract DocumentReader reader();
protected abstract List<Fixture> fixtures();          // record Fixture(String fileName, byte[] bytes)
protected abstract List<byte[]> malformed();          // truncated / broken inputs of this format
@Test void recognizesItsOwnFixtures()
@Test void partsAreNonBlankLabelledAndWithinTheSizeLimit()   // text non-blank, label non-blank,
                                                             // text.length() <= limits.maxPartChars()
@Test void readingIsDeterministic()                          // two reads equal
@Test void malformedInputIsUnreadable()                      // only UnreadableDocumentException
@Test void doesNotRecognizeOtherSignatures()                 // "%PDF-1.4", an empty zip, "{\\rtf1",
                                                             // except the reader's own format
```

- [ ] **Step 3: Run** `./gradlew :document-readers:test` → FAIL (classes missing).

- [ ] **Step 4: Implement** the API types, `Probe`, `TextDecoding`, `SectionSplitter` and
  `DocumentReaders`. Detection rules (spec §5.3): a file's extension proposes readers whose
  `format().extensions()` contain it and `recognizes` must agree; no extension match → try readers
  in list order, accepting the first whose `recognizes` is true **and** whose format has a binary
  signature (PDF, zip-based, RTF — expose this as `default boolean signatureOnly() { return false; }`
  on `DocumentReader`, true for those readers); OLE magic `D0 CF 11 E0 A1 B1 1A E1` → the legacy
  message; else `UnsupportedFormatException("this file type isn't supported; supported: " + extension list)`.
  `forLink`: media type (parameters stripped) → reader by `mediaTypes`; `application/octet-stream`
  or blank → URL path extension → signature. Windows-1252 table: map bytes 0x80–0x9F to their
  Unicode code points (undefined 0x81, 0x8D, 0x8F, 0x90, 0x9D → U+FFFD), everything else via
  ISO-8859-1. `standard()` starts as an empty list; each later task adds its reader line.
  Make `ContentIngestor.splitIntoSections` / `hardSplit` delegate to `SectionSplitter` (behaviour
  unchanged; `ContentIngestorTests` must still pass).

- [ ] **Step 5: Run** `./gradlew :document-readers:test :daemon:test --tests '*ContentIngestor*'` → PASS.

- [ ] **Step 6: Commit** "Add the document-readers module with the reader API, registry and contract tests".

---

### Task 2: Move `HtmlToMarkdown` and `AddressGuard` to `shared`; add the local-network mode

**Files:**
- Move: `modules/harvesters/src/main/java/dev/alvo/pieria/harvesters/html/HtmlToMarkdown.java` →
  `modules/shared/src/main/java/dev/alvo/pieria/tools/html/HtmlToMarkdown.java` (and its tests)
- Move: `.../harvesters/html/AddressGuard.java` → `modules/shared/src/main/java/dev/alvo/pieria/tools/net/AddressGuard.java` (and its tests)
- Modify: `modules/shared/build.gradle.kts` (`api("org.jsoup:jsoup:1.16.1")` — `api` because
  `HtmlToMarkdown.convert(Document)` exposes a jsoup type; drop jsoup from `harvesters` and `daemon`); imports in `HtmlHarvester`,
  `IssueThreads`, `StorageFormat`, `TeamsMessages` and their tests.

**Interfaces:**
- Produces: `dev.alvo.pieria.tools.html.HtmlToMarkdown.convert(org.jsoup.nodes.Document) -> String` (unchanged);
  `dev.alvo.pieria.tools.net.AddressGuard` with `enum Mode { PUBLIC_ONLY, LOCAL_NETWORK, ANY }`,
  constructor `AddressGuard(Mode mode)`, the existing `AddressGuard(boolean allowPrivate)` kept as
  `allowPrivate ? ANY : PUBLIC_ONLY`, `accept(String host)` unchanged in contract, `static boolean isBlocked(InetAddress)` unchanged.

- [ ] **Step 1: Write the failing test** in `AddressGuardTests` (shared):

```java
@Test void localNetworkModeAllowsLanButNotLoopbackOrMetadata() {
  AddressGuard guard = new AddressGuard(AddressGuard.Mode.LOCAL_NETWORK);
  assertThatCode(() -> guard.accept("192.168.1.20")).doesNotThrowAnyException();
  assertThatCode(() -> guard.accept("10.0.0.5")).doesNotThrowAnyException();
  for (String host : List.of("127.0.0.1", "::1", "169.254.169.254", "0.0.0.0", "224.0.0.1", "240.0.0.1", "fe80::1"))
    assertThatThrownBy(() -> guard.accept(host)).isInstanceOf(AddressGuard.BlockedAddressException.class);
}
```

- [ ] **Step 2: Run** `./gradlew :shared:test --tests '*AddressGuard*'` → FAIL.
- [ ] **Step 3: Move both classes** (git mv), add `Mode`, fix imports. LOCAL_NETWORK blocks
  loopback, link-local, any-local (unspecified), multicast and reserved (240.0.0.0/4,
  IPv6 `::ffff:`-mapped versions of those, and the embedded-IPv4 cases the class already handles);
  it allows site-local and unique-local (`fc00::/7`).
- [ ] **Step 4: Run** `./gradlew :shared:test :harvesters:test` → PASS (moved tests unchanged except package).
- [ ] **Step 5: Commit** "Move HtmlToMarkdown and AddressGuard to shared and add a local-network mode".

---

### Task 3: Text readers — plain text, Markdown, CSV/TSV — and the table renderer

**Files:**
- Create: `support/TableRenderer.java`, `formats/PlainTextReader.java`, `formats/MarkdownReader.java`,
  `formats/DelimitedTextReader.java`; register `PlainTextReader`, `MarkdownReader`,
  `DelimitedTextReader.csv()`, `DelimitedTextReader.tsv()` in `DocumentReaders.standard()`
- Test: `support/TableRendererTests.java`, `formats/PlainTextReaderTests.java`,
  `formats/MarkdownReaderTests.java`, `formats/DelimitedTextReaderTests.java`

**Interfaces:**
- Consumes: Task 1 API, `TextDecoding`, `SectionSplitter`.
- Produces:
  - `support.TableRenderer` — `record Row(int number, List<String> cells)`;
    `static List<ReadPart> render(String sheetName, List<Row> rows, ReadLimits limits)`;
    `sheetName` null for CSV/TSV. Empty rows are dropped; the first remaining row is the header.
  - Formats: `txt` ("Plain text", `[txt]`, `text/plain`), `md` ("Markdown", `[md, markdown]`,
    `text/markdown`), `csv` ("CSV table", `[csv]`, `text/csv`), `tsv` ("TSV table", `[tsv]`,
    `text/tab-separated-values`). None `inlineViewable`, none `signatureOnly`; `recognizes` = decodable
    by `TextDecoding` without a NUL in the head.

- [ ] **Step 1: Write the failing tests.**

```java
// TableRendererTests
@Test void overviewThenRowGroupsWithHeaders() {
  var rows = List.of(row(1,"Client","Amount","Due"), row(2,"Acme","1200","2026-12-10"), row(3,"Bolt","80",""));
  var parts = TableRenderer.render("Q3", rows, ReadLimits.standard());
  assertThat(parts.get(0).label()).isEqualTo("sheet Q3, overview");
  assertThat(parts.get(0).locator()).containsEntry("sheet","Q3").containsEntry("overview", true);
  assertThat(parts.get(0).text()).contains("Rows: 2").contains("Amount — numbers from 80 to 1200")
                                 .contains("Due — dates from 2026-12-10 to 2026-12-10");
  assertThat(parts.get(1).label()).isEqualTo("sheet Q3, rows 2–3");
  assertThat(parts.get(1).text()).isEqualTo("Row 2 — Client: Acme; Amount: 1200; Due: 2026-12-10\nRow 3 — Client: Bolt; Amount: 80");
}
@Test void groupsAtMostRowsPerPart()       // 120 data rows, rowsPerPart 50 -> labels rows 2–51, 52–101, 102–121
@Test void blankAndDuplicateHeaders()      // header ["", "Name", "Name"] -> "Column A", "Name", "Name (2)"
@Test void skipsLeadingEmptyRows()          // rows 1–2 empty, header at row 3 -> first group "rows 4–…"
@Test void csvHasNoSheetInLabels()          // render(null, …) labels "overview", "rows 2–3"
// DelimitedTextReaderTests (extends contract)
@Test void quotedFieldsWithCommasQuotesAndNewlines() // "a,\"b, \"\"c\"\"\nd\"" -> cells [a, b, "c"\nd]
@Test void semicolonDelimiterDetected()             // "a;b;c\n1;2;3" -> header a,b,c
@Test void headerIsRowOne()                         // first data row labelled from row 2
// MarkdownReaderTests: sections labelled "beginning" / "section Setup"; title = first "# " heading
// PlainTextReaderTests: paragraphs packed to maxPartChars, labels "part 1", "part 2"; title null
```

- [ ] **Step 2: Run** `./gradlew :document-readers:test` → FAIL.
- [ ] **Step 3: Implement.** Overview text: `Sheet: <name>` (omitted for CSV), `Rows: <n>`,
  `Columns: <comma list>`, then one line per column: numeric column (every non-empty value parses as
  `BigDecimal`) → `<col> — numbers from <min> to <max>`; date column (every non-empty value matches
  `\d{4}-\d{2}-\d{2}(T.*)?`) → `<col> — dates from <min> to <max>`; else `<col> — <k> distinct values`.
  Rows: `Row <n> — <header>: <value>; …`, empty cells omitted, rows joined by `\n`, a group closes
  at `rowsPerPart` rows or before exceeding `maxPartChars`. Labels use an en dash (`–`). Count cells
  against `maxCells` (→ `UnreadableDocumentException("the file is too large to read safely")`).
  CSV parser: RFC 4180 by hand; delimiter for `csv` = `;` if the first record has more `;`-fields
  than `,`-fields, else `,`; `tsv` = tab. Markdown/plain text locators: `{section: heading}` /
  `{}`.
- [ ] **Step 4: Run** `./gradlew :document-readers:test` → PASS.
- [ ] **Step 5: Commit** "Read plain text, Markdown, CSV and TSV through a shared table renderer".

---

### Task 4: Safe zip and XML, the Office package helper, and the Word reader

**Files:**
- Create: `support/SafeZip.java`, `support/SafeXml.java`, `support/OoxmlPackage.java`, `formats/DocxReader.java`
- Test: `Fixtures.java` (test helper), `support/SafeZipTests.java`, `support/SafeXmlTests.java`, `formats/DocxReaderTests.java`

**Interfaces:**
- Produces:
  - `support.SafeZip` — `static SafeZip open(byte[] bytes, ReadLimits limits)` (reads all entries
    eagerly within the limits); `List<String> names()`; `byte[] bytes(String name)` (null if absent);
    `String text(String name)` (UTF-8, null if absent). Limit breaches and `ZipException` →
    `UnreadableDocumentException`.
  - `support.SafeXml` — `static XMLStreamReader open(byte[] xml)`; `SUPPORT_DTD=false`,
    `IS_SUPPORTING_EXTERNAL_ENTITIES=false`, `IS_REPLACING_ENTITY_REFERENCES=false`, namespace-aware.
    A `DOCTYPE` → `UnreadableDocumentException`.
  - `support.OoxmlPackage` — `static OoxmlPackage open(SafeZip zip)`; `String mainPartType()` (from
    `[Content_Types].xml` `Override` for `/word/document.xml`, `/xl/workbook.xml` or
    `/ppt/presentation.xml`); `Map<String,String> relationships(String partName)` (rId → resolved
    part path); `String title()`; `Instant modified()` (from `docProps/core.xml`; null if absent).
    `static boolean isOoxml(Probe probe, String mainPartPrefix)` for `recognizes`.
  - Test `Fixtures`: `static byte[] zip(LinkedHashMap<String,String> entries)` (stored order kept),
    `static byte[] docx(String documentXml)`, `static byte[] docx(String documentXml, String stylesXml)`,
    later tasks add `xlsx(...)`, `pptx(...)`, `odf(mimetype, contentXml)`, `epub(...)`.
  - Format `docx`: "Word document", `[docx, docm]`, media types
    `application/vnd.openxmlformats-officedocument.wordprocessingml.document`,
    `application/vnd.ms-word.document.macroEnabled.12`; `signatureOnly` true.

- [ ] **Step 1: Write the failing tests.**

```java
@Test void zipBombIsUnreadable()      // one entry of 101 MB zeros (deflated, small on disk) -> Unreadable
@Test void tooManyEntriesIsUnreadable() // 10_001 empty entries
@Test void dtdIsRefused()             // SafeXml.open("<!DOCTYPE x [<!ENTITY e SYSTEM 'file:///etc/passwd'>]><x>&e;</x>")
// DocxReaderTests (extends contract)
@Test void headingsStartSections() {
  var doc = read(Fixtures.docx(body(p("Intro text"), h("Heading1","Pricing"), p("Ten euros"))));
  assertThat(doc.parts()).extracting(ReadPart::label).containsExactly("beginning", "section Pricing");
  assertThat(doc.parts().get(1).text()).isEqualTo("# Pricing\n\nTen euros");
}
@Test void localizedHeadingStyleResolvedThroughStylesXml() // styleId "berschrift1" named "heading 1"
@Test void tablesRenderAsPipeRows()                        // "a | b\nc | d"
@Test void tabsAndBreaks()                                 // w:tab -> " ", w:br -> "\n"
@Test void titleAndModifiedFromCoreProperties()            // date == Instant.parse("2026-11-02T10:11:12Z")
@Test void macroEnabledContentTypeRecognized()
```

- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implement** per spec §5.4 "Word". Heading level from the style name
  (`heading N` → `#`×N, `Title` → `#`), so the section label is the heading text.
- [ ] **Step 4: Run** `./gradlew :document-readers:test` → PASS.
- [ ] **Step 5: Commit** "Read Word documents with safe zip and XML building blocks".

---

### Task 5: Excel reader

**Files:** Create `formats/XlsxReader.java`; register it. Test `formats/XlsxReaderTests.java`; extend `Fixtures` with `xlsx(...)`.

**Interfaces:**
- Consumes: `SafeZip`, `SafeXml`, `OoxmlPackage`, `TableRenderer`.
- Produces: format `xlsx`: "Spreadsheet", `[xlsx, xlsm]`, media types
  `application/vnd.openxmlformats-officedocument.spreadsheetml.sheet`,
  `application/vnd.ms-excel.sheet.macroEnabled.12`; `signatureOnly` true.

- [ ] **Step 1: Write the failing tests.**

```java
@Test void sharedInlineNumberBooleanAndFormulaCells()   // row renders "Name: Acme; Qty: 3; Paid: TRUE; Total: 36"
@Test void dateCellsBecomeIsoDates()                   // numFmtId 14, value 46000 -> "2025-12-09"
@Test void dateSystem1904()                            // workbookPr date1904="1", value 0 -> "1904-01-01"
@Test void customDateFormatDetected()                  // formatCode "dd/mm/yyyy" is a date; "\"d\"0" is not
@Test void hiddenSheetsSkipped()                       // state="hidden"
@Test void sheetOrderFromWorkbookNotFileNames()        // sheet2.xml listed first -> its parts first
@Test void cellReferencesGiveRowNumbersAndColumns()    // <c r="C14"> lands in column 3 of row 14
```

- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implement** per spec §5.4 "Excel"; serial dates: day 0 = 1899-12-30 (1900 system,
  which already absorbs the 1900 leap-year bug for dates after 1900-03-01) or 1904-01-01; a
  fractional part gives `yyyy-MM-ddTHH:mm`. Rows go to `TableRenderer.render(sheetName, rows, limits)`.
- [ ] **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** "Read Excel workbooks sheet by sheet with converted dates".

---

### Task 6: PowerPoint reader

**Files:** Create `formats/PptxReader.java`; register. Test `formats/PptxReaderTests.java`; `Fixtures.pptx(...)`.

**Interfaces:** format `pptx`: "Presentation", `[pptx, pptm]`, media types
`application/vnd.openxmlformats-officedocument.presentationml.presentation`,
`application/vnd.ms-powerpoint.presentation.macroEnabled.12`; `signatureOnly` true. Part locator
`{slide: n, title: t}` (title omitted when absent); label `slide 5 — Roadmap` or `slide 5`.

- [ ] **Step 1: Write the failing tests.**

```java
@Test void slideOrderFromPresentationXml()  // sldIdLst rId2 -> slide2.xml first; labels "slide 1 — B", "slide 2 — A"
@Test void titleFromTitlePlaceholder()      // p:ph type="ctrTitle"
@Test void notesAppended()                  // text ends with "\n\nNotes:\nSay hello"
@Test void hiddenSlidesSkippedButNumberingKept() // slide 2 show="0" -> labels "slide 1", "slide 3"
@Test void tableCellsAsPipeRows()
```

- [ ] **Step 2: Run** → FAIL. **Step 3: Implement** per spec §5.4 "PowerPoint" (slide numbers are
  positions in `sldIdLst`, counting hidden slides). **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** "Read PowerPoint slides with titles and speaker notes".

---

### Task 7: OpenDocument readers (text, spreadsheet, presentation)

**Files:** Create `support/OdfPackage.java`, `formats/OdtReader.java`, `formats/OdsReader.java`,
`formats/OdpReader.java`; register all three. Tests: one per reader; `Fixtures.odf(String mimetype, String contentXml, String metaXml)`.

**Interfaces:**
- Produces: `support.OdfPackage` — `static boolean isOdf(Probe probe, String mimetype)` (first zip
  entry is `mimetype` with exactly that text); `static OdfPackage open(SafeZip zip)`;
  `byte[] content()`; `String title()`; `Instant date()` (`dc:date`; no offset → UTC).
- Formats: `odt` "OpenDocument text" `application/vnd.oasis.opendocument.text`; `ods` "OpenDocument
  spreadsheet" `…spreadsheet`; `odp` "OpenDocument presentation" `…presentation`; extensions
  `[odt]`, `[ods]`, `[odp]`; `signatureOnly` true. Labels as Word / Excel / PowerPoint.

- [ ] **Step 1: Write the failing tests.**

```java
// Odt: text:h outline-level 2 starts "section Plan"; text:s c="3" gives three spaces; text:line-break "\n"
// Ods:
@Test void repeatedEmptyRowsAreSkipped()      // number-rows-repeated="1048576" empty row -> no rows, no hang
@Test void repeatedValueRunCapped()           // number-columns-repeated="5000" with a value -> Unreadable
@Test void dateValueUsedForDates()            // office:value-type="date" office:date-value="2026-12-10"
@Test void hiddenSheetSkipped()               // table style with table:display="false"
// Odp: draw:page name "Roadmap" -> "slide 1 — Roadmap"; presentation:notes appended as in pptx
```

- [ ] **Step 2: Run** → FAIL. **Step 3: Implement** per spec §5.4 "OpenDocument" and the repeat
  rule of §5.3 (a repeat count over `maxRepeat` on a run with a value → Unreadable; on an empty run →
  skipped). **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** "Read OpenDocument text, spreadsheets and presentations".

---

### Task 8: RTF reader

**Files:** Create `formats/RtfReader.java`; register. Test `formats/RtfReaderTests.java`.

**Interfaces:** format `rtf`: "Rich text document", `[rtf]`, `application/rtf`, `text/rtf`;
`signatureOnly` true (`{\rtf`). Sections from `\outlinelevelN` paragraphs, label `section <text>`;
without outline levels, packed paragraphs labelled `part N`.

- [ ] **Step 1: Write the failing tests.**

```java
@Test void hexEscapesAreWindows1252()   // "{\\rtf1\\ansi caf\\'e9 \\'93q\\'94\\par}" -> "café “q”"
@Test void unicodeEscapesSkipFallback() // "\\uc1\\u8364?" -> "€"
@Test void skipsNonBodyDestinations()   // fonttbl, colortbl, stylesheet, {\\*\\generator x}, pict -> absent
@Test void infoGivesTitleAndDate()      // {\\info{\\title Plan}{\\revtim\\yr2026\\mo11\\dy2\\hr10\\min5}} -> "Plan", 2026-11-02T10:05Z
@Test void outlineLevelsStartSections()
@Test void unbalancedBracesUnreadable()
```

- [ ] **Step 2: Run** → FAIL. **Step 3: Implement** the tokenizer per spec §5.4 "RTF" (group
  stack with per-group `\ucN` and skip state; `\par`/`\line` → `\n`, `\tab` → space; `\revtim`
  without zone read as UTC). **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** "Read RTF with a small tokenizer".

---

### Task 9: HTML and EPUB readers

**Files:** Create `formats/HtmlReader.java`, `formats/EpubReader.java`; register. Tests for both; `Fixtures.epub(...)`.

**Interfaces:**
- Consumes: `HtmlToMarkdown` (shared), `SectionSplitter`, `SafeZip`, `SafeXml`.
- Produces:
  - `html`: "Web page", `[html, htm]`, `text/html`, `application/xhtml+xml`; `recognizes` when the
    first 1 KB (lower-cased, after whitespace/BOM) starts with `<!doctype html`, `<html` or contains
    `<head`; not `signatureOnly`. Title from `<title>`; date null (the service applies fetch time).
    Parse with `Jsoup.parse(new ByteArrayInputStream(bytes), null, url == null ? "" : url)`.
  - `epub`: "E-book", `[epub]`, `application/epub+zip`; `signatureOnly` true. Locator
    `{chapter: name, section: heading}`; label `chapter 4 — The Harbour · section Arrival`, or
    `chapter 4 — The Harbour` for text before the first heading; chapter number = spine position
    (1-based, non-linear items skipped).
  - `HtmlReader` also exposes `static List<ReadPart> sections(String markdown, Map<String,Object> baseLocator, String labelPrefix, ReadLimits limits)` reused by `EpubReader`.

- [ ] **Step 1: Write the failing tests.**

```java
// Html: headings become sections; <script>/<style> text absent; charset from <meta charset="windows-1252">
// Epub:
@Test void spineOrderAndTocNames()      // nav.xhtml names chapter 1 "The Harbour"
@Test void ncxNamesForEpub2()
@Test void firstHeadingWhenNoToc()
@Test void drmRefused()                 // META-INF/encryption.xml with a non-font resource -> message contains "protected by DRM"
@Test void fontObfuscationAllowed()     // encryption.xml listing only fonts/*.otf -> reads fine
```

- [ ] **Step 2: Run** → FAIL. **Step 3: Implement** per spec §5.4 "HTML" and "EPUB". **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** "Read HTML files and EPUB books by chapter and section".

---

### Task 10: PDF reader, Tika moves into the module, onboarding delegates

**Files:**
- Create: `formats/PdfReader.java`; register it **first** in `standard()`.
- Modify: `modules/document-readers/build.gradle.kts` — move the two Tika dependencies with every
  exclusion and comment verbatim from `modules/daemon/build.gradle.kts:29-…`; delete them from the
  daemon's build file (it gets them through `document-readers`).
- Modify: `modules/daemon/src/main/java/dev/alvo/pieria/onboarding/TikaPdfExtractor.java` —
  `extract(Path)` reads the file, calls `PdfReader.read(...)`, joins page texts with `"\n\n"`, title
  from the result (blank if null); keeps throwing `PdfExtractException` on `UnreadableDocumentException`.
- Create: `src/test/resources/fixtures/two-pages.pdf` (two pages: "Alpha page" / "Beta page", title
  "Two Pages"). Generate it once with a throwaway PDFBox snippet in the test sources' `@BeforeAll`
  **only if** no small PDF already exists under `modules/daemon/src/test/resources` — reuse that
  one if it does.
- Test: `formats/PdfReaderTests.java`; existing `TikaPdfExtractorTests` and PDF onboarding tests unchanged.

**Interfaces:** format `pdf`: "PDF document", `[pdf]`, `application/pdf`, `inlineViewable` true,
`signatureOnly` true (`%PDF-`). Locator `{page: n}`, label `page n`. Date `dcterms:modified`, else
`dcterms:created`.

- [ ] **Step 1: Write the failing tests.**

```java
@Test void onePartPerPage()   // labels "page 1", "page 2"; texts contain "Alpha page" / "Beta page"
@Test void titleFromMetadata()
@Test void emptyPagesDropped()  // a page with no text yields no part (scanned PDFs -> zero parts)
```

- [ ] **Step 2: Run** → FAIL. **Step 3: Implement** with `PDFParser` + the same `PDFParserConfig`
  (NO_OCR, IMAGE_STRATEGY.NONE, no inline images) and a SAX `ContentHandler` that starts a new page
  buffer at each `<div class="page">`. **Step 4: Run** `./gradlew :document-readers:test :daemon:test --tests '*Pdf*' --tests '*Onboard*'` → PASS.
- [ ] **Step 5: Run** `./gradlew :document-readers:test` and confirm `DocumentReadersTests.everyRegisteredReaderHasAContractTest`
  and `pastedTextIsMarkdown` pass with all 14 formats registered.
- [ ] **Step 6: Write** `modules/document-readers/README.md`: the interface, the building blocks,
  the limits, and "Adding a format" (spec §5.3, three steps).
- [ ] **Step 7: Commit** "Read PDFs page by page in the readers module and share it with onboarding".

---

## Phase B — the daemon

### Task 11: Schema and document store

**Files:**
- Create: `modules/daemon/src/main/resources/db/migration/V13__documents.sql` (spec §5.2, verbatim, with `label`)
- Create: `documents/Document.java`, `DocumentPart.java`, `DocumentSource.java` (`FILE, LINK, TEXT`),
  `DocumentTrust.java` (`OWN, OUTSIDE`), `DocumentStatus.java` (`QUEUED, READING, INGESTING, READY, FAILED`),
  `DocumentStore.java`, `SqliteDocumentStore.java` (`@Repository`)
- Modify: `storage/SqliteMemoryStore.java:678` — `deleteProfile` also calls `new SqliteDocumentStore(jdbc).deleteProfile(profileId)` (rows only; files in Task 16)
- Test: `documents/SqliteDocumentStoreTests.java` (temp-file SQLite + Flyway, as `HarvestItemIngestorTests.setUp`)

**Interfaces:**
- Produces:
  - `record Document(String id, String profileId, DocumentSource source, String format, String title, String fileName, String url, String mediaType, Long byteSize, String sha256, DocumentTrust trust, String sessionId, Instant documentDate, DocumentStatus status, String error, int partCount, int memoryCount, String taskId, Instant addedAt, Instant finishedAt)`
    with withers `withStatus(DocumentStatus, String error)`, `withTask(String taskId)`,
    `withOriginal(String format, String mediaType, long byteSize, String sha256)`,
    `withRead(String title, Instant documentDate, int partCount)`, `withResult(int memoryCount, Instant finishedAt)`.
    Enums are stored lower-case.
  - `record DocumentPart(String documentId, int idx, Map<String,Object> locator, String label, String text)`
  - `interface DocumentStore`:
    `boolean insertIfAbsent(Document d)`; `void update(Document d)`; `Optional<Document> find(String profileId, String id)`;
    `Optional<Document> findById(String id)`; `List<Document> list(String profileId, int limit, int offset)`;
    `long count(String profileId)`; `Optional<Document> nextQueued()` (oldest `added_at`);
    `int requeueInterrupted()` (`reading`/`ingesting` → `queued`); `void replaceParts(String documentId, List<DocumentPart> parts)`;
    `List<DocumentPart> parts(String documentId)`; `void delete(String id)` (parts then row);
    `void deleteProfile(String profileId)`; `List<String> idsFor(String profileId)`; `String profileName(String profileId)`.

- [ ] **Step 1: Write the failing tests:** `insertIfAbsentIsIdempotent` (second insert returns false,
  one row); `nextQueuedIsOldestFirst`; `requeueInterruptedMovesReadingAndIngesting`;
  `partsRoundTripWithLocatorJson` (locator `{"sheet":"Q3","firstRow":14,"lastRow":63}` back equal);
  `deleteRemovesParts`; `profileDeletionRemovesDocuments` (via `SqliteMemoryStore.deleteProfile`).
- [ ] **Step 2: Run** `./gradlew :daemon:test --tests '*SqliteDocumentStore*'` → FAIL.
- [ ] **Step 3: Implement** with `JdbcClient` in the style of `SqliteHarvestStore`; locator JSON via Jackson.
- [ ] **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** "Store documents and their parts".

---

### Task 12: Citations through ingestion and responses

**Files:**
- Create: `domain/memory/IngestCitations.java`, `domain/memory/MemoryCitations.java`,
  `shared/.../api/response/Citation.java`
- Modify: `ingestion/IngestionService.java` — new 11-argument `ingestDetailed(…, IngestOrigin origin, Integer maxConcurrencyOverride, IngestCitations citations)`;
  the existing 10-argument overload delegates with `null`; thread `citations` to `storeMemory`
  (`:1001`) and, right after the origin line (`:1013`), apply
  `payload = MemoryCitations.withCitation(payload, citations, sourceChunk)`; when
  `citations != null && normalized.size() != citations.parts().size()` throw
  `IllegalStateException("document parts and messages disagree: …")` before extraction.
- Modify: `shared/.../api/response/MemoryResponse.java` (add `@JsonInclude(NON_NULL) Citation citation`
  as the last component, keep every existing constructor/wither, add `withCitation(Citation)`),
  `api/conversion/MemoryResponseConverter.java:30` (`.withCitation(MemoryCitations.parse(memory.payload()).orElse(null))`),
  `shared/.../api/response/NowResponse.java` (`Item` gains a last component `Citation citation`),
  `importance/NowView.java` (`ItemView` gains `Citation citation`), `importance/NowService.java:145`
  (parse it), `api/conversion/NowResponseConverter.java:24`.
- Test: `domain/memory/MemoryCitationsTests.java`, `ingestion/IngestionCitationsTests.java`,
  extend `NowApiTests` and the memory-response converter test.

**Interfaces:**
- Produces:
  - `record IngestCitations(String documentId, String format, String title, String url, List<PartRef> parts)`;
    `record PartRef(Map<String,Object> locator, String label)` nested.
  - `MemoryCitations.withCitation(String payload, IngestCitations citations, Chunk chunk) -> String`:
    always removes a `citation` key; when `citations != null` writes `payload.citation =
    {document_id, format, title, part, label, locator, url}` where `part`/`label`/`locator` are
    present only if `source_message_index` is an int `i` with `chunk.firstMessageIndex() <= i <=
    chunk.lastMessageIndex()` and `i < parts.size()`.
  - `MemoryCitations.parse(String payload) -> Optional<Citation>`
  - `record Citation(String documentId, String format, String title, Integer part, String label, Map<String,Object> locator, String url)` (shared, `@JsonInclude(NON_NULL)` on the record).

- [ ] **Step 1: Write the failing tests.**

```java
// MemoryCitationsTests
@Test void stampsThePartNamedBySourceMessageIndex()   // index 3 in chunk 2..5 -> part 3, label "page 4", locator {page:4}
@Test void outOfChunkIndexGivesDocumentLevelCitation() // index 9 -> citation without part/label/locator
@Test void missingIndexGivesDocumentLevelCitation()
@Test void modelCitationIsAlwaysRemoved()             // payload {"citation":{"document_id":"x"}} with null citations -> no citation key
@Test void parseRoundTrips()
// IngestionCitationsTests (FakeModelGateway subclass whose extractUnified returns a candidate with
// payload {"source_message_index": <first index of the chunk>})
@Test void storedMemoriesCarryTheirPartsCitation()
@Test void withoutCitationsPayloadsAreUnchangedExceptModelCitation() // same transcript as an existing
     // ingest test, compare payloads with and without the new overload's null argument
@Test void partCountMismatchFails()                    // 2 parts for 3 non-blank messages -> IllegalStateException
// NowApiTests: a memory with payload.citation shows it under items[].citation
```

- [ ] **Step 2: Run** `./gradlew :daemon:test --tests '*Citation*' --tests '*NowApi*'` → FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** `./gradlew :daemon:test` → PASS (all existing ingestion, origin and Now tests unchanged).
- [ ] **Step 5: Commit** "Stamp document citations from the source message index and return them".

---

### Task 13: Originals on disk, identity, configuration, reserved source prefix

**Files:**
- Create: `config/DocumentProperties.java`, `documents/DocumentFiles.java`, `documents/DocumentIdentity.java`,
  `documents/DocumentReadersConfig.java` (`@Configuration` exposing `@Bean DocumentReaders documentReaders()` = `standard()`)
- Modify: `harvest/HarvestSourceService.java:59` — reject ids starting with `doc-`:
  `IllegalArgumentException("source ids starting with doc- are reserved for documents")`
- Modify: `modules/daemon/src/main/resources/application.properties` — `spring.servlet.multipart.max-file-size=${pieria.documents.max-file-bytes:26214400}B`,
  `spring.servlet.multipart.max-request-size=104857600B` (4 × 25 MB; note in a comment that it
  tracks the per-file limit), and the config-file mapping for `pieria.documents.*` wherever the
  other `pieria.*` keys are mapped from the TOML config (follow `pieria.importance`).
- Test: `documents/DocumentFilesTests.java`, `documents/DocumentIdentityTests.java`, `HarvestSourceServiceTests` (new case)

**Interfaces:**
- Produces:
  - `@ConfigurationProperties("pieria.documents") record DocumentProperties(@DefaultValue("26214400") long maxFileBytes, @DefaultValue("50") int spreadsheetRowsPerPart, @DefaultValue("PT30S") Duration fetchTimeout, @DefaultValue("2000") long pollMs, @DefaultValue("true") boolean schedulerEnabled, @DefaultValue("false") boolean allowLoopbackFetch)`
    (`allowLoopbackFetch` is undocumented and only set by tests' property overrides).
  - `DocumentFiles(AppDataPathResolver paths)`: `void write(String profileId, String documentId, byte[] bytes)`
    (temp file + `ATOMIC_MOVE` under `<root>/documents/<profileId>/`), `byte[] read(String profileId, String documentId)`,
    `boolean exists(String profileId, String documentId)`, `void delete(String profileId, String documentId)`,
    `void deleteProfile(String profileId)` (recursive).
  - `DocumentIdentity`: `static String forBytes(byte[] b)` = `"bytes:" + Hash.sha256Hex(b)`;
    `static String normalizeUrl(String url)`; `static String forUrl(String url)` = `"url:" + normalizeUrl(url)`;
    `static String documentId(String profileId, String identity)` = `Hash.hash128(profileId, "doc", identity)`;
    `static String sourceId(String documentId)` = `"doc-" + documentId.substring(0, 16)`;
    `static String sessionId(String documentId)` = `"doc:" + documentId`.

- [ ] **Step 1: Write the failing tests:** `normalizeUrl("HTTPS://Example.COM:443/a?b=1#frag")` ==
  `"https://example.com/a?b=1"`; `http://x:80/` → `http://x/`; `sourceId` matches
  `MemoryOrigin.SOURCE_ID_REGEX`; `writeIsAtomicAndReadable`; `deleteProfileRemovesTheFolder`;
  `docPrefixReservedForDocuments` in `HarvestSourceServiceTests`.
- [ ] **Step 2: Run** → FAIL. **Step 3: Implement.** **Step 4: Run** `./gradlew :daemon:test` → PASS.
- [ ] **Step 5: Commit** "Keep document originals on disk and reserve the doc- source prefix".

---

### Task 14: Link fetcher

**Files:** Create `documents/LinkFetcher.java` (`@Component`). Test `documents/LinkFetcherTests.java`
(JDK `com.sun.net.httpserver.HttpServer` on 127.0.0.1, fetcher built with `allowLoopbackFetch=true`).

**Interfaces:**
- Consumes: `AddressGuard` (`LOCAL_NETWORK`, or `ANY` when `allowLoopbackFetch`), `DocumentProperties`.
- Produces: `Fetched fetch(String url)`; `record Fetched(String finalUrl, String contentType, byte[] body, Instant fetchedAt)`;
  `class LinkFetchException extends RuntimeException` (message for people). Also
  `void check(String url)` used by the service at submit time (scheme http/https, host passes the guard;
  failures → `IllegalArgumentException` → 400).

- [ ] **Step 1: Write the failing tests:** `followsUpToFiveRedirects` (5 ok, 6th →
  "too many redirects"); `checksEveryRedirectHop` (fetcher in LOCAL_NETWORK mode: a redirect to
  `http://127.0.0.1:<port>/` → `LinkFetchException` naming the refused address — run the first hop
  against a `HttpServer` bound to the machine's non-loopback LAN address if one exists, else
  `assumeTrue` skip); `bodyCapEnforced` (server streams `max-file-bytes + 1` → "larger than 25 MB");
  `rejectsNonHttpSchemes` (`file:///etc/passwd`, `ftp://x` → `IllegalArgumentException` from `check`);
  `returnsContentTypeAndBytes`.
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implement** with `HttpClient` (`connectTimeout` 10 s, `followRedirects(NEVER)`),
  request timeout `fetchTimeout`, `User-Agent: Pieria/1.0`, `BodyHandlers.ofInputStream()` read
  with a cap; redirects resolved against the current URL; each hop's host goes through the guard.
- [ ] **Step 4: Run** → PASS. **Step 5: Commit** "Fetch dropped links with an address guard, redirect and size caps".

---

### Task 15: Document ingestor

**Files:**
- Create: `harvest/SessionMemories.java` — extract `isUsersOwnText` and the forget loop from
  `HarvestItemIngestor` (`:254`, `:332-338`); `HarvestItemIngestor` calls it (behaviour unchanged).
- Create: `documents/DocumentIngestor.java` (`@Component`)
- Test: `documents/DocumentIngestorTests.java` (real SQLite stores + `FakeModelGateway` subclass, as in `HarvestItemIngestorTests`)

**Interfaces:**
- Consumes: `DocumentStore`, `DocumentFiles`, `DocumentReaders`, `LinkFetcher`, `IngestionService`
  (Task 12 overload), `MemoryStore`, `HarvestProperties.extractionConcurrency()`, `DocumentProperties`,
  `DocumentIdentity`, `IngestCitations`.
- Produces:
  - `SessionMemories.forgetExceptCorrections(MemoryStore store, String profileId, String sessionId)`;
    `SessionMemories.isUsersOwnText(MemoryStore store, String profileId, String memoryId)`.
  - `DocumentIngestor.run(String documentId, TaskProgress progress) -> JsonNode`
    (result `{documentId, status, partCount, memoryCount}`).

Flow (spec §5.6–5.7): load → clean start (`forgetExceptCorrections`, `deleteSessionMessages`,
`clearChunkLedger`, `replaceParts(id, [])`) → `READING` (link without bytes: `fetch`, write the
original, `forLink` picks the reader, `withOriginal(...)`, date = fetch time) → `read` with
`ReadLimits.standard().withRowsPerPart(props.spreadsheetRowsPerPart())` → zero parts → `FAILED`
with the Review-Focus-3 message → store parts, `withRead(title ?? existing, date, n)` (link: keep
fetch time; else reader date ?? existing `documentDate`) → `INGESTING` → messages
`new Message(null, sessionId, "document", provenance + "\n\n" + text, date)` → `ingestDetailed(profileName, sessionId, messages, null, GraphMode.DEFERRED, ChunkLedgerMode.DISABLED, progress.lane("document"), origin, harvest.extractionConcurrency(), citations)`
→ `READY` with `memoryCount = activeMemoryIdsInSession(...).size()`. Origin for `OUTSIDE`:
`new IngestOrigin(DocumentIdentity.sourceId(id), "document", title, url)`; `OWN`: null.
`TaskCancelledException` propagates (status left for the service); any other exception →
`FAILED` with the `UnreadableDocumentException`/`UnsupportedFormatException`/`LinkFetchException`
message, else "the file could not be read".

- [ ] **Step 1: Write the failing tests.**

```java
@Test void outsideDocumentGetsOriginCitationsAndOnlyFactsOrEvents() // gateway emits an INSTRUCTION; stored as FACT,
     // payload.origin.source_id == "doc-…", payload.citation.label == "section Pricing"
@Test void ownDocumentHasNoOriginAndKeepsTypes()
@Test void documentDateReachesStatedAt()            // documentDate 2026-11-02 -> payload.stated_at starts "2026-11-02"
@Test void noTextFailsWithTheOcrMessage()           // empty .md file
@Test void retryStartsCleanButKeepsCorrections()    // run, correct one memory, run again ->
     // old non-correction memories forgotten, correction still active, memoryCount reflects the new run
@Test void unreadableFileFailsWithTheReadersMessage() // .docx bytes that are a broken zip
@Test void harvestDeletionStillKeepsCorrections()     // existing HarvestItemIngestorTests still pass
```

- [ ] **Step 2: Run** → FAIL. **Step 3: Implement.** **Step 4: Run** `./gradlew :daemon:test --tests '*DocumentIngestor*' --tests '*HarvestItemIngestor*'` → PASS.
- [ ] **Step 5: Commit** "Ingest documents part by part with citations and a clean restart".

---

### Task 16: Document service, worker and scheduler

**Files:**
- Create: `documents/DocumentService.java`, `documents/DocumentWorker.java`, `documents/DocumentScheduler.java`
- Modify: `profile/ProfileService.java:91-100` — after the store delete, `documentFiles.deleteProfile(profile.id())`
  (inject `DocumentFiles`)
- Test: `documents/DocumentServiceTests.java`, `documents/DocumentWorkerTests.java`

**Interfaces:**
- Produces (`DocumentService`, domain types only):
  - `record Added(String documentId, boolean duplicate, Instant addedAt)`
  - `List<Added> addFiles(String profile, List<Upload> uploads, boolean own)`;
    `record Upload(String fileName, byte[] bytes, Long lastModifiedMillis)` — each upload: size
    over `maxFileBytes` → `PayloadTooLargeException` (new domain exception, mapped to 413 in Task 17);
    `readers.forFile` (→ `UnsupportedFormatException`, mapped to 415); identity, `insertIfAbsent`,
    write the original **before** insert when new; document date = `lastModified` else now.
  - `Added addLink(String profile, String url)` — `fetcher.check(url)`; `source=LINK`, `format=null`, title = URL, trust `OUTSIDE`.
  - `Added addText(String profile, String text, String title, boolean own)` — format `md`, media
    type `text/markdown`, title = given, else first non-blank line cut to 80 chars.
  - `Page list(String profile, int limit, int offset)` (`record Page(List<Document> items, long total)`);
    `Detail get(String profile, String id)` (`record Detail(Document document, List<DocumentPart> parts)`);
    `Original original(String profile, String id)` (`record Original(byte[] bytes, String mediaType, String fileName, boolean inline)`);
    `Document retry(String profile, String id)` (only `FAILED` → `QUEUED`, else `ConflictException`);
    `void forget(String profile, String id)` (cancel running task via `TaskRegistry.cancel`,
    `forgetExceptCorrections`, `deleteSessionMessages`, `clearChunkLedger`, `store.delete`, `files.delete`).
    Unknown profile or document → `NotFoundException`. All `add*` call `worker.wake()`.
  - `DocumentWorker.drainOnce() -> boolean` (true if it started one): returns false while one is in
    flight; else `nextQueued()` → `withTask`, `TaskRegistry.submit("document", profileName, p -> { try { return ingestor.run(id, p); } finally { inFlight.set(null); wake(); } })`.
    `wake()` triggers `drainOnce()` on a virtual thread.
  - `DocumentScheduler` (`@ConditionalOnProperty(prefix="pieria.documents", name="scheduler-enabled", matchIfMissing=true)`):
    `@Scheduled(fixedDelayString="${pieria.documents.poll-ms:2000}") drain()`;
    `@EventListener(ApplicationReadyEvent.class) requeue()` → `store.requeueInterrupted()` then `drain()`.
    Set `pieria.documents.scheduler-enabled=false` in the test properties alongside the other schedulers.

- [ ] **Step 1: Write the failing tests.**

```java
@Test void sameBytesTwiceIsADuplicate()                 // second addFiles -> duplicate, one row, one file
@Test void sameFileTwiceInOneUpload()                   // uploads [a.md, a.md] -> [added, duplicate]
@Test void concurrentDropsMakeOneDocument()             // 8 threads addFiles same bytes -> exactly 1 not-duplicate
@Test void sameUrlNormalizedIsADuplicate()              // "https://X.com/a#x" then "https://x.com/a"
@Test void oversizedFileRejected() @Test void unsupportedFileRejected()
@Test void pastedTextTitleIsFirstLine()
@Test void retryOnlyFromFailed()                        // READY -> ConflictException
@Test void forgetRemovesMemoriesMessagesPartsAndFileButKeepsCorrections()
@Test void profileDeletionRemovesFiles()
@Test void workerRunsOneAtATime()                       // two queued; ingestor stub blocks on a latch; second not started until first finishes
@Test void requeueOnStartupResumesInterrupted()
```

- [ ] **Step 2: Run** → FAIL. **Step 3: Implement.** **Step 4: Run** `./gradlew :daemon:test` → PASS.
- [ ] **Step 5: Commit** "Add, list, retry and forget documents one at a time in the background".

---

### Task 17: REST endpoints

**Files:**
- Create: `api/controller/DocumentController.java` (`/v1/profiles/{name}/documents…`),
  `api/controller/DocumentFormatsController.java` (`/v1/document-formats`),
  `api/conversion/DocumentResponseConverter.java`, shared DTOs listed in the file map.
- Modify: `api/error/GlobalExceptionHandler.java` — `PayloadTooLargeException` and
  `MaxUploadSizeExceededException` → 413 `{"error":"too_large","message":"…larger than 25 MB"}`;
  `UnsupportedFormatException` → 415 `{"error":"unsupported_format", "message": <its message>}`.
- Test: `api/controller/DocumentControllerTests.java` (MockMvc slice with a stubbed `DocumentService`),
  `api/DocumentApiTests.java` (one `@SpringBootTest` happy path: upload a `.md`, list, get, original, delete).

**Interfaces:**
- Produces (shared DTOs):
  - `DocumentAddedResponse(String documentId, String status /* added|duplicate */, String fileName)`; POST endpoints return `List<DocumentAddedResponse>` (link/text: one element), status 202.
  - `DocumentResponse(String id, String source, String format, String formatName, String title, String fileName, String url, String trust, String status, String error, int partCount, int memoryCount, Long byteSize, String addedAt, String finishedAt, String taskId)`;
    `GET /documents?limit=50&offset=0` → `DocumentPageResponse(List<DocumentResponse> items, long total)`.
  - `DocumentDetailResponse(DocumentResponse document, List<Part> parts)`, `Part(int idx, Map<String,Object> locator, String label, String text)`.
  - `DocumentFormatResponse(String id, String displayName, List<String> extensions, boolean inlineViewable)`.
  - `DocumentLinkRequest(@NotBlank String url)`, `DocumentTextRequest(@NotBlank String text, String title, boolean own)`.
  - Multipart: parts `file` (repeated), `own` (default false), `lastModified` (repeated, parallel to `file`).
  - `GET /documents/{id}/original`: body bytes; `Content-Type` = stored media type;
    `X-Content-Type-Options: nosniff`; inline formats → `Content-Disposition: inline; filename*=…`;
    others → `attachment; filename="<ascii>"; filename*=UTF-8''<pct-encoded>` and
    `Content-Security-Policy: sandbox`. ASCII fallback: non-printable-ASCII, `"`, `\`, `;` → `_`.

- [ ] **Step 1: Write the failing tests:** routing and status codes for every row of spec §5.9;
  `uploadRejectsOver25MbWith413`; `unsupportedFileGives415WithTheReaderMessage`;
  `retryOfReadyDocumentGives409`; `originalHeadersForPdfAreInline`;
  `originalHeadersForHtmlAreAttachmentWithSandbox`; `hostileFileNameIsSanitized` (Review Focus 4:
  `Отчёт "Q3"\r\n.pdf` → no `"` inside the quoted value, no CR/LF, `filename*=UTF-8''%D0%9E…`);
  `formatsEndpointListsAllFourteen`.
- [ ] **Step 2: Run** → FAIL. **Step 3: Implement** thin controllers. **Step 4: Run** `./gradlew :daemon:test` → PASS.
- [ ] **Step 5: Commit** "Expose documents and accepted formats over REST".

---

## Phase C — the console

### Task 18: API client and citation chip

**Files:**
- Create: `console/src/api/documents.ts`, `console/src/api/documents.test.ts`,
  `console/src/features/documents/CitationChip.tsx`, `CitationChip.test.tsx`, `documents.module.css`
- Modify: `console/src/api/types.ts` (`Memory.citation?: Citation | null`), `console/src/api/now.ts`
  (`NowItem.citation?: Citation | null`), `console/src/api/queries.ts` (query keys
  `['documents', profile]`, `['document', profile, id]`, `['documentFormats']`),
  `features/memories/MemoryDetail.tsx`, `features/now/NowItemRow.tsx`, `features/recall/RecallPage.tsx`
  (render `<CitationChip>` where the source label / evidence item renders)

**Interfaces:**
- Produces (`documents.ts`): types `Citation`, `DocumentSummary`, `DocumentDetail`, `DocumentFormat`,
  `AddedDocument`; functions `listDocuments(profile, {limit, offset})`, `getDocument(profile, id)`,
  `documentFormats()`, `addFiles(profile, files: File[], own: boolean)` (FormData with `file` and
  `lastModified` per file, `own`), `addLink(profile, url)`, `addText(profile, text, title, own)`,
  `retryDocument(profile, id)`, `forgetDocument(profile, id)`, `originalUrl(profile, id)` (string
  for `<a href>`), `documentUrl(profile, id, part?)` → `/p/<profile>/documents/<id>?part=<n>`.
- `CitationChip({ citation, profile, formats })`: text `📄 <title> · <label>` (or `📄 <title>`);
  link to `documentUrl`; a secondary "open original" link when the format is inline-viewable and the
  locator has `page` (`originalUrl(...)#page=N`) or the citation has `url` (the live URL,
  `target="_blank" rel="noopener noreferrer"`); when the document no longer exists
  (`getDocument` 404) it renders `📄 <title> · document removed` without links.

- [ ] **Step 1: Write the failing tests** (vitest + `mockApi`, as `now.test.ts` / `NowPage.test.tsx`):
  `addFilesSendsMultipartWithLastModified`; `chipShowsTitleAndLabelAndLinksToThePart`;
  `chipOpensPdfAtPage`; `chipOpensLinkedDocumentAtItsUrl`; `chipShowsDocumentRemovedOn404`;
  `nowRowRendersTheChip`.
- [ ] **Step 2: Run** `cd console && npx vitest run src/api/documents.test.ts src/features/documents` → FAIL.
- [ ] **Step 3: Implement.** **Step 4: Run** `npm test && npm run typecheck` → PASS.
- [ ] **Step 5: Commit** "Show document citations on memories, Now items and recall evidence".

---

### Task 19: Add drawer from anywhere

**Files:**
- Create: `console/src/features/documents/AddDrawer.tsx`, `AddDrawer.test.tsx`
- Modify: `features/shell/Sidebar.tsx` (an **Add** button at the top), `features/shell/AppShell.tsx`
  (drawer state, `⌘/Ctrl+U`, window-level `dragover`/`drop` that opens the drawer with the dropped files)

**Interfaces:** `AddDrawer({ profile, initialFiles?: File[], onClose })`. Layout and copy per spec
§5.11 sketch. Accept list and the drop-zone format line from `documentFormats()`
(`.ext` list; names joined with ` · `). Rows per item: name + `reading…` / `queued` / `already added
on <d MMM> ↗` (link to the document view) / the server's error message. The "These are my own
notes" checkbox applies to files and text and is hidden next to the link field. Footer link "Add a
single memory instead →" opens `/p/:profile/memories/new`.

- [ ] **Step 1: Write the failing tests:** `dropOpensDrawerWithFiles`; `ctrlUOpensDrawer`;
  `duplicateShowsAlreadyAdded`; `unsupportedFileShowsServerMessage` (415 body message);
  `ownSwitchNotOfferedForLinks`; `acceptListComesFromFormats`.
- [ ] **Step 2: Run** → FAIL. **Step 3: Implement** with existing `ui/overlay` drawer and `ui/controls`.
  **Step 4: Run** `npm test && npm run typecheck` → PASS.
- [ ] **Step 5: Commit** "Add files, links and text from anywhere in the console".

---

### Task 20: Documents screen and document view

**Files:**
- Create: `features/documents/DocumentsPage.tsx`, `DocumentView.tsx`, tests for both
- Modify: `console/src/routes.tsx` (`documents` and `documents/:documentId`, lazy like `sources`),
  `features/shell/Sidebar.tsx` (Documents in the Knowledge group), `features/shell/CommandPalette.tsx`
  (a "Documents" entry if the palette lists screens)

**Interfaces:** Spec §5.11. List polls every 2 s while any row is `queued`/`reading`/`ingesting`
(TanStack `refetchInterval`), showing task progress from the existing tasks API when `taskId` is set.
Forget asks for confirmation: "Forget <title>? Its <n> memories go with it." View: parts headed by
label; `?part=n` scrolls into view and adds a highlight class; "Memories from this document" uses
the memory list with `session=doc:<id>`. Format icon from a small map keyed by format id, generic
document icon otherwise.

- [ ] **Step 1: Write the failing tests:** `listShowsStatusAndMemoryCount`; `failedRowOffersRetry`;
  `forgetConfirmsWithMemoryCount`; `unknownFormatGetsGenericIcon`; `viewHighlightsThePartFromQuery`;
  `viewListsMemoriesFromTheDocumentSession`.
- [ ] **Step 2: Run** → FAIL. **Step 3: Implement.** **Step 4: Run** `npm test && npm run typecheck` → PASS.
- [ ] **Step 5: Commit** "Add the Documents screen and the document view".

---

## Phase D — documentation and verification

### Task 21: Documentation and full verification

**Files:**
- Create: `docs/phases/phase-20-drop-in-documents.md` (what shipped, decisions 1–20 of the spec in
  short, the module, the endpoints, the limits, follow-ups)
- Modify: `AGENTS.md` — module list gains `document-readers`; a design-constraint bullet
  ("Documents are cited by Java": readers are one class per format in `document-readers`, citations
  stamped from `source_message_index` at store time and never written by the model, outside
  documents are their own `doc-` source); REST table rows for `/documents…` and `/v1/document-formats`.
- Modify: `README.md` (REST table, a short "Drop in documents" section with the format list),
  `docs/roadmap/m2-drop-in-ingestion.md` (open questions answered, link the spec and this plan).

- [ ] **Step 1: Write the docs.**
- [ ] **Step 2: Run** `./gradlew test` → BUILD SUCCESSFUL.
- [ ] **Step 3: Run** `cd console && npm test && npm run typecheck` → all pass.
- [ ] **Step 4: Run** `./gradlew :daemon:compileJava :harvesters:compileJava :cli:compileJava :gateway:compileJava` → BUILD SUCCESSFUL.
- [ ] **Step 5: Commit** "Document drop-in documents (phase 20)".
- [ ] **Step 6: Ask the owner** to run `./gradlew :daemon:nativeCompile` and `:harvesters:nativeCompile`,
  then the manual exit check: drop one file of each format, open a citation from each, drop each
  again and see "already added".
