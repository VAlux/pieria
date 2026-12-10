# Drop-in documents, original store and citations — Design

- **Date:** 2026-12-04
- **Status:** draft for the owner's review; trust, large documents, modular readers and the format
  set decided with the owner
- **Part of:** milestone [M2 — Drop-in ingestion and original documents](../../roadmap/m2-drop-in-ingestion.md)
  of the [roadmap](../../roadmap/README.md)

---

## 1. Intent

The person throws something at Pieria from the console: a link, a PDF, a Word, Excel or PowerPoint
file, an OpenDocument file, a CSV, an e-book or pasted text. Pieria ingests it in the background,
**keeps the original**, and every memory taken from it carries a **citation**: the document and the
place in it (page, slide, section, chapter, or sheet and rows) the memory came from. The person can
open the source and check. People think in documents; a fact they can't trace back is a fact they
won't trust.

M5 (personal connectors) will reuse the document store, the readers and citations, so all three are
built as concepts of their own, not as a corner of onboarding or harvesting.

### Decisions already made with the owner

- **Trust.** A dropped document is *outside content* by default: it gets an origin and the
  "data, not direction" limits (only `fact`/`event`, keys namespaced to the document, kept out of
  clusters and the wiki). Files and pasted text have a **"These are my own notes"** switch that
  ingests them as the person's own words instead. A link is always outside content.
- **Large documents:** extract everything, with no budget (call 7 below records it).
- **Approach A** (§4): a small documents feature with its own table, file store and ingestor.
- **Readers are modular.** Each format is one reader behind one interface, in a module of its own,
  and adding a format later is one class plus one registry line (§5.3).
- **The most common formats now** (§5.4): PDF; Word, Excel and PowerPoint (`.docx`, `.xlsx`,
  `.pptx` and their macro-enabled twins); OpenDocument (`.odt`, `.ods`, `.odp`); CSV and TSV; plain
  text, Markdown and RTF; HTML files and links; EPUB.
- **The old binary Office formats (`.doc`, `.xls`, `.ppt`) are deferred.** They need Apache POI,
  the kind of dependency that broke the native build before; the reader interface lets them arrive
  later as one more reader in a change of their own.

### Calls made in this design (for the owner to check)

1. **The original bytes are kept**, on disk under the data root, one folder per space. Forgetting a
   document deletes them. (Open question on the milestone page; the exit criterion "citation opens
   the original" needs them.)
2. **Per-file limit: 25 MB**, configurable.
3. **Identity.** A file or pasted text is identified by its bytes; a link by its normalized URL.
   Dropping either again into the same space is a no-op that points at the existing document, even
   if the trust switch or file name differs. A changed web page is not re-fetched on a second drop;
   refreshing is a follow-up (§9). To change trust, forget the document and add it again.
4. **Citations are stamped by Java at store time** into the memory payload, from the memory's
   `source_message_index`. The model never writes a citation; any `citation` field in model output
   is dropped.
5. **When a document says "next Friday", it means relative to the document's date:** the date the
   reader finds inside the file (§5.4), else the file's last-modified time sent by the browser, else
   the drop time. A link uses its fetch time.
6. **Tables** (Excel, OpenDocument spreadsheets, CSV, TSV) are rendered by one shared table
   renderer: one Java-built overview per sheet (columns, row count, value ranges), then rows in
   groups, each row written with its column headers. Spreadsheet dates are converted to ISO dates
   in Java.
7. **No extraction budget (owner's decision).** Every part of every document goes through
   extraction; the 25 MB file limit is the only bound. A large document simply takes longer in the
   background, and the Documents screen shows its progress. The readers' safety limits (§5.3) guard
   against malicious files, not size.
8. **Link fetching** refuses loopback, link-local, unspecified, multicast and reserved addresses, so
   a link can't reach the daemon or cloud metadata services. Private LAN addresses are **allowed**,
   because intranet pages are a real use and only the person can submit a link. `AddressGuard` gains
   this as a third mode; its two existing modes stay as they are for the crawler.
9. **What "opens the original" means:**
   - PDF: opens in the browser at the cited page;
   - a document that came from a link: opens the live URL;
   - every other format: downloads the original, and the console's document view shows the cited
     part highlighted.
10. **Recall prompts don't change.** Citations appear in API responses and the console, not in the
    synthesis prompt. Untrusted documents use the existing origin label in prompts, as harvested
    items do.
11. **Each outside document is its own source** (`doc-<16 hex of the document id>`), so its keys
    are namespaced to that document and its conflicts are checked only within it. One outside
    document never supersedes another, and forgetting one never needs to restore anything. Harvest
    source ids starting with `doc-` are rejected.
12. **Documents are ingested one at a time** by a single document worker that drains `queued`
    rows, so dropping twenty files can't fill the model with parallel work. Each document still
    shows as a background task with progress.
13. **A retry or a restart starts the document clean**: it forgets the session's live memories
    (keeping the person's corrections) and messages, then ingests again, because memory ids hash
    the model's wording and a re-run would otherwise add near-duplicates.
14. **Document memories reach the importance assessment and Now**, as harvested items do, with
    their citation and, for outside documents, their source label.
15. **A correction kept after its document is forgotten** keeps its citation in the payload; the
    console shows the chip as "document removed" when the document no longer exists.
16. **A new "Documents" screen** in the console's Knowledge group, an **Add** button and drop target
    available on every screen, and a citation chip on memories, Now items and recall evidence.
17. **Each reader writes the place label for its own parts** ("page 3", "slide 5 — Roadmap",
    "sheet Q3, rows 14–63", "chapter 4 — The Harbour"). The label is stored with the part and
    copied into the citation, so the citation code, the API and the console never branch on format.
18. **The console asks the daemon which formats it accepts** (`GET /v1/document-formats`), so the
    file picker, the drop zone's wording and the 415 message follow the registry with no console
    change when a reader is added.
19. **A document's format and how it arrived are separate**: `format` is an open string naming the
    reader (`pdf`, `docx`, `epub`, …); `source` is `file`, `link` or `text`. A link to a PDF is a
    `pdf` document from a `link`.
20. **Pasted text is read as Markdown**, because pasted notes are often Markdown, and plain text
    reads the same through it.

## 2. Goals, non-goals, anti-goals

**Goals**

- Drop a link, any file in the §5.4 format set, or pasted text from the console; it is ingested as a
  background task.
- The original is kept per space and can be opened or downloaded from the console.
- Each memory from a document carries a citation with the document and the location in it.
- Citations show on memory detail, Now items and recall evidence, and link to the document.
- Dropping the same thing twice changes nothing.
- A document can be forgotten: its memories, raw messages and bytes go with it.
- A new format can be added later by writing one reader and registering it, with no change to the
  ingestor, the citations, the API or the console.
- The native build stays safe: no new parsing library. Every new format is read with the JDK
  (`java.util.zip`, StAX) and jsoup; PDF keeps the Tika parser already in the build.

**Non-goals**

- OCR, scanned PDFs, images.
- Legacy binary Office (`.doc`, `.xls`, `.ppt`) and password-protected Office files (deferred; both
  are the same OLE container and are recognized and refused with a clear message).
- Apple Pages, Numbers and Keynote; email files (`.eml`, `.msg`), which belong to M5.
- Watching folders or re-fetching changed pages (that's M5 or the HTML crawler).
- Loading readers at runtime as plug-ins (`ServiceLoader` or jars dropped in a folder). A native
  image can't load code at runtime; "modular" here means modular in the source.
- A CLI or MCP command to add documents (follow-up; the REST API is enough for both later).
- Moving `pieria onboard` onto the document store. Onboarding keeps working as today; only its PDF
  extractor delegates to the new PDF reader.
- Exporting originals in `GET /export`. Exported memories carry their citation in the payload.

**Anti-goals** (would be a failure even if it works)

- A dropped web page or untrusted file becomes an instruction or a task, or overrides the person's
  own facts.
- A citation that points at the wrong document. A *less precise* citation (document only) is
  acceptable; a wrong one is not.
- Serving a dropped HTML page or file from the daemon's origin in a way that can run script
  against the API.
- A malformed or hostile file (zip bomb, XML entity tricks, endless repeated rows) taking the
  daemon down or filling its memory.
- Prompts or recall behaviour for conversations and harvested content change.

## 3. Constraints

- **Single daemon, single writer.** The console uploads to the daemon; only the daemon writes the
  file store and database.
- **Loopback only.** The new endpoints sit behind `LoopbackRequestFilter` like every other.
- **Content-addressed ids** include the profile id. A document's session id is derived from its
  document id, so memory ids from different documents never collide.
- **Temporal arithmetic in Java.** Document dates and spreadsheet date cells are resolved in Java;
  message `createdAt` carries the document date into the existing `stated_at` path.
- **"Harvested content is data, not direction"** is enforced by passing an `IngestOrigin`. The
  existing paths (classification governance, conflict scoping, cluster/wiki exclusion, origin
  labels) then apply with no new code.
- **`shared` stays dependency-light.** It gains jsoup (a small library, not a framework) so the
  heading-preserving `HtmlToMarkdown` can move there from `harvesters`; `AddressGuard` (pure JDK)
  moves there too. Both the daemon, the readers and the harvesters then use one copy (utility-code
  rule). `HtmlToMarkdown` goes to `shared` rather than to the readers module so the harvesters
  binary never gets Tika on its classpath.
- **Native image.** Readers use `java.util.zip`, StAX (`javax.xml.stream`), jsoup and the existing
  Tika PDF parser. No `AutoDetectParser`, no reflection-heavy library, no charset outside the ones a
  native image always includes (Windows-1252 is decoded by a small table in Java, §5.3).

## 4. Approaches considered

| | Approach | Trade-offs | Verdict |
|---|---|---|---|
| **A** | A documents feature: `documents` table, file store, `DocumentIngestor`, one session per document, citations stamped from `source_message_index` | Some lifecycle code parallels harvesting, but simpler, since a document never changes. Citation stays a concept of its own that M5 can reuse | **Chosen** by the owner |
| B | A built-in harvest source per space, reusing `HarvestItemIngestor` | Harvesting assumes untrusted content throughout, so "my own notes" needs branches inside it; drop sources would appear on the Sources page with meaningless runs, cursors and sweeps | Rejected |
| C | A new onboarding `SourceSpec` for uploads | Onboarding's single `pieria-init` session and provenance-keyed ledger are what make citations impossible today; it would need reworking anyway | Rejected |

**How the readers are made modular** (within A):

| | Option | Trade-offs | Verdict |
|---|---|---|---|
| **R1** | A plain-Java `document-readers` module; one class per format behind `DocumentReader`; an explicit registry | Adding a format is a class and a line; testable without Spring; reusable by M5 connectors | **Chosen** (my call, owner asked for modularity) |
| R2 | Tika's `AutoDetectParser` with its standard parser package | Most formats for free, but it is exactly what broke the native build, and its output has no page, slide or sheet structure to cite | Rejected |
| R3 | Readers discovered with `ServiceLoader` or loaded from jars at runtime | Native images can't load code at runtime, so it buys nothing and adds metadata to maintain | Rejected |

## 5. Design

### 5.1 Concepts

- **Document**: one dropped item in one space. Immutable once read. Has a format (which reader read
  it), a source (`file`, `link`, `text`), a title, the original bytes, a trust (`own` or `outside`),
  a status and a list of parts.
- **Reader**: turns the bytes of one format into a title, a date and parts. Knows nothing about
  storage, models or memories.
- **Part**: one addressable piece of a document's text, in reading order, with
  - a **locator**: a small JSON object with well-known keys, each optional — `page`, `slide`,
    `sheet`, `firstRow`, `lastRow`, `overview`, `chapter`, `section`. Readers set the keys that fit
    their format;
  - a **label**: the place, written by the reader for people ("page 3", "slide 5 — Roadmap");
  - the **text**.

  A part longer than one message (over `ContentIngestor.MAX_MESSAGE_CHARS` with its provenance line)
  is split by the shared section splitter into several parts with the same locator and label.
- **Citation**: on a memory, the document and, when known, the part it came from.

### 5.2 Storage

**Migration `V13__documents.sql`:**

```sql
CREATE TABLE documents (
  id              TEXT PRIMARY KEY,      -- Hash.hash128(profileId, "doc", identity)
  profile_id      TEXT NOT NULL REFERENCES profiles (id),
  source          TEXT NOT NULL,         -- file | link | text
  format          TEXT,                  -- reader id (pdf, docx, …); null until a link is fetched
  title           TEXT NOT NULL,
  file_name       TEXT,                  -- as dropped; null for links and pasted text
  url             TEXT,                  -- links only
  media_type      TEXT,                  -- of the stored original
  byte_size       INTEGER,
  sha256          TEXT,                  -- of the stored original
  trust           TEXT NOT NULL,         -- own | outside
  session_id      TEXT NOT NULL,         -- "doc:" + id
  document_date   TEXT,                  -- ISO instant used as the messages' createdAt
  status          TEXT NOT NULL,         -- queued | reading | ingesting | ready | failed
  error           TEXT,                  -- short reason when failed
  part_count      INTEGER NOT NULL DEFAULT 0,
  memory_count    INTEGER NOT NULL DEFAULT 0,
  task_id         TEXT,
  added_at        TEXT NOT NULL,
  finished_at     TEXT
);
CREATE INDEX idx_documents_profile ON documents (profile_id, added_at);

CREATE TABLE document_parts (
  document_id TEXT NOT NULL REFERENCES documents (id),
  idx         INTEGER NOT NULL,           -- = message index within the document's session
  locator     TEXT NOT NULL,              -- JSON, §5.1
  label       TEXT NOT NULL,              -- the reader's place label
  text        TEXT NOT NULL,              -- the reader's text, before date normalization
  chars       INTEGER NOT NULL,
  PRIMARY KEY (document_id, idx)
);
```

`format` is a plain string, not an enum or a `CHECK`, so a new reader needs no migration.

**Identity** (`identity` in the id hash):

- file or pasted text: `"bytes:" + sha256(bytes)`; pasted text is stored as UTF-8 `text/markdown`;
- link: `"url:" + normalized URL` (scheme and host lower-cased, default port and fragment removed,
  everything else kept).

**Originals** are written to `<data root>/documents/<profileId>/<documentId>` (no extension, no
user-supplied name on disk), atomically (temp file and move). The path is resolved through
`AppDataPathResolver`. Files and pasted text are written in the request, before the task starts, so
a restart can resume; a link's bytes are written after the fetch.

A `DocumentStore` interface with a SQLite implementation holds the rows. It is separate from
`MemoryStore`, like `HarvestStore`.

### 5.3 The reader architecture

**Module.** A new Gradle module, `modules/document-readers` (package
`dev.alvo.pieria.documents.read`): a plain `java-library` that depends on `shared` (for jsoup and
`HtmlToMarkdown`) and on Tika's PDF module. The Tika dependency and its native-build exclusions
move there from the daemon's build file unchanged. The daemon depends on it; M5 connectors can too.
No Spring, no storage, no models, no network.

**The interface:**

```java
public interface DocumentReader {
  DocumentFormat format();
  boolean recognizes(Probe probe);                 // do the bytes look like this format?
  ReadDocument read(ReadInput input) throws UnreadableDocumentException;
}

record DocumentFormat(
    String id,                 // "docx" — stored in documents.format
    String displayName,        // "Word document" — used in the provenance line and the console
    List<String> extensions,   // ["docx", "docm"]
    List<String> mediaTypes,   // what a link's Content-Type may say
    String originalMediaType,  // served with the original
    boolean inlineViewable) {} // true only for PDF: the original opens in the browser

record ReadInput(byte[] bytes, String fileName, String url, ReadLimits limits) {}
record ReadDocument(String title, Instant date, List<ReadPart> parts) {}  // title, date may be null
record ReadPart(Map<String, Object> locator, String label, String text) {}
```

`UnreadableDocumentException` carries a short message for people ("the file could not be read",
"this EPUB is protected by DRM"). Any other exception from a reader is a bug; the ingestor still
catches it and fails the document with the generic message.

**The registry.** `DocumentReaders.standard()` returns the readers in an explicit list. Choosing a
reader:

1. A dropped file: the extension proposes a reader, and its `recognizes` must agree. A file with an
   unknown extension or none is offered to the readers that have a reliable signature (PDF, the
   zip-based formats, RTF), in list order.
2. A link: the response `Content-Type` proposes a reader by its media types, and `recognizes` must
   agree; `application/octet-stream` and a missing type fall back to the URL path's extension, then
   to signatures.
3. Pasted text: always the Markdown reader (call 20).

No match is a 415 for a drop and a failed document ("unsupported content type") for a link.

A `Probe` is built once per input: the first 8 KB, and for zips the entry names plus the small
entries readers check (`mimetype`, `[Content_Types].xml`, `META-INF/container.xml`), read through
the safe zip reader. Readers decide from it without reopening the bytes.

**Shared building blocks**, in the same module, so a reader is mostly format logic:

- **`SafeZip`**: opens a zip and enforces the limits below; entries are looked up by name.
- **`SafeXml`**: a StAX factory with DTDs, external entities and entity expansion off.
- **`TextDecoding`**: UTF-8 (BOM stripped), UTF-16 when it has a BOM, otherwise Windows-1252 decoded
  by a 32-entry table over ISO-8859-1, so the native image needs no extra charset. A NUL byte in the
  first 8 KB means the file is binary and is refused.
- **`SectionSplitter`**: splits Markdown by headings (the logic of
  `ContentIngestor.splitIntoSections`, moved here and used by both) and splits any over-long part
  at paragraph, then line, then hard boundaries.
- **`TableRenderer`**: given sheet name, header and rows, produces the overview part and the row
  groups (call 6). Used by every spreadsheet-like reader.
- **`OoxmlPackage`** and **`OdfPackage`**: shared by the three Office and the three OpenDocument
  readers respectively (relationships and content types; `mimetype`, `content.xml`, `meta.xml`).

**Limits** (`ReadLimits`, defaults below, a defence against hostile files and not a budget):

- at most 10,000 zip entries; each entry read at most 100 MB uncompressed and 200 MB in total;
- repeated cells in OpenDocument spreadsheets (`number-rows-repeated`, `number-columns-repeated`)
  expand only when they hold a value, and at most 1,000 times per run; empty runs are skipped;
- at most 2,000,000 non-empty cells per workbook.

Exceeding a limit is an `UnreadableDocumentException` ("the file is too large to read safely").

**Adding a format later** (written into the module's README):

1. Write a class implementing `DocumentReader`, using the building blocks.
2. Add one line to `DocumentReaders.standard()`.
3. Add a test that extends the reader contract tests (§6) with small fixtures.

Nothing else changes: the ingestor, the citations, the API and the console are format-agnostic, and
the console learns the new extensions from `GET /v1/document-formats`.

### 5.4 The readers

Every reader returns parts in reading order and drops blank ones. "Date" is the reader's document
date (call 5); "Title" falls back to the file name, then to the URL.

| Reader (`id`) | Extensions | Recognized by | Parts and labels | Title, date |
|---|---|---|---|---|
| `pdf` | `.pdf` | starts with `%PDF-` | one per page: "page 3" | metadata title; `dcterms:modified`, else `created` |
| `docx` | `.docx`, `.docm` | zip whose `[Content_Types].xml` names a WordprocessingML main part (plain or macro-enabled) | one per heading section: "section Pricing", "beginning" before the first heading | `docProps/core.xml` title; `dcterms:modified` |
| `xlsx` | `.xlsx`, `.xlsm` | zip with a SpreadsheetML main part | per sheet an overview, then row groups: "sheet Q3, overview", "sheet Q3, rows 14–63" | core title; `dcterms:modified` |
| `pptx` | `.pptx`, `.pptm` | zip with a PresentationML main part | one per slide, with its speaker notes: "slide 5 — Roadmap" | core title; `dcterms:modified` |
| `odt` | `.odt` | zip whose first entry `mimetype` is `application/vnd.oasis.opendocument.text` | as `docx` | `meta.xml` `dc:title`; `dc:date` |
| `ods` | `.ods` | `mimetype` …`.spreadsheet` | as `xlsx` | as `odt` |
| `odp` | `.odp` | `mimetype` …`.presentation` | as `pptx` | as `odt` |
| `csv`, `tsv` | `.csv`, `.tsv` | extension, plus decodable text | an overview, then row groups: "overview", "rows 14–63" | file name; none |
| `txt` | `.txt` | extension, plus decodable text | paragraphs packed to the message size: "part 2" | file name; none |
| `md` | `.md`, `.markdown`; pasted text | extension, plus decodable text | one per heading section: "section Setup" | first `#` heading; none |
| `rtf` | `.rtf` | starts with `{\rtf` | one per outline-level heading section, else packed paragraphs | `\info` `\title`; `\revtim`, else `\creatim` |
| `html` | `.html`, `.htm`; links | `<!doctype html`, `<html` or `<head` near the start | one per heading section | `<title>`; none for files, fetch time for links |
| `epub` | `.epub` | zip whose first entry `mimetype` is `application/epub+zip` | one per heading section of each chapter: "chapter 4 — The Harbour · section Arrival" | OPF `dc:title`; `dcterms:modified` meta, else `dc:date` |

Format notes for the builder:

- **PDF:** the existing Tika `PDFParser` with the same text-only configuration (no OCR, no images),
  through a SAX handler that starts a new part at each `<div class="page">`. Onboarding's
  `TikaPdfExtractor` delegates to this reader and joins the pages, so there is one PDF code path.
- **Word (`docx`):** `word/document.xml` with StAX. Paragraph text from `w:t` runs (`w:tab` becomes a
  space, `w:br` a newline). A paragraph whose style is a heading (`Heading1`–`Heading6` or `Title`,
  resolved through the style names in `word/styles.xml` when the style id is localized) starts a new
  section and is written as a Markdown heading. Tables are written row by row as
  `cell | cell | cell`. Macros are never run or read; the macro-enabled twins differ only in their
  content type.
- **Excel (`xlsx`):**
  - `xl/workbook.xml` (sheet names, order, hidden state, 1904 date system),
    `xl/_rels/workbook.xml.rels` (sheet paths), `xl/sharedStrings.xml`, `xl/styles.xml` (number
    formats) and each sheet, all with StAX.
  - Cell types: shared string, inline string, number, boolean, formula (its cached value).
  - A number whose format is a date format (built-in ids 14–22 and 45–47, or a custom format with
    date letters outside quotes) becomes an ISO date or date-time.
  - Hidden sheets are skipped. The header is the first non-empty row.
- **PowerPoint (`pptx`):** slide order from `p:sldIdLst` in `ppt/presentation.xml` through its
  relationships; text from the `a:p`/`a:t` paragraphs of each slide's shapes, tables through the
  table renderer's row format; the slide's title is the text of its `title` or `ctrTitle`
  placeholder; speaker notes come from the slide's `notesSlide` relationship and are appended under
  "Notes:". Hidden slides (`show="0"`) are skipped.
- **OpenDocument:** `content.xml` and `meta.xml` with StAX.
  - Text: `text:h` (with `text:outline-level`) starts a section; `text:p`, `text:span`, `text:s`
    (spaces), `text:tab` and `text:line-break` are honoured; tables as in Word.
  - Spreadsheets: each `table:table` is a sheet; cells take `office:date-value` (already ISO) for
    dates and `office:value` for numbers, else their text; the repeat limits of §5.3 apply. Sheets
    whose table style has `table:display="false"` are skipped.
  - Presentations: each `draw:page` is a slide, named by `draw:name` or its title frame; notes from
    `presentation:notes`.
- **CSV and TSV:** an RFC 4180 parser written in Java (quoted fields, doubled quotes, line breaks
  inside quotes). TSV splits on tabs. For CSV the delimiter is whichever of `,` and `;` splits the
  first record into more fields, since spreadsheet exports in many locales use `;`. The first record
  is the header; row numbers count the header as row 1, matching what a spreadsheet shows.
- **Plain text and Markdown:** decoded by `TextDecoding`; split by `SectionSplitter`.
- **RTF:** a small tokenizer written in Java: groups, control words and symbols; `\par` and `\line`
  as line breaks, `\tab` as a space; `\'hh` decoded as Windows-1252 and `\uN` as Unicode (skipping
  the `\ucN` fallback characters); destinations that aren't body text are skipped (`\*` groups,
  `fonttbl`, `colortbl`, `stylesheet`, `pict`, `object`, headers and footers), except `\info`, which
  gives title and dates. Paragraphs with `\outlinelevelN` start sections.
- **HTML (files and links):** jsoup parses with charset detection, then `HtmlToMarkdown` (moved to
  `shared`) produces Markdown with headings, which `SectionSplitter` divides.
- **EPUB:** `META-INF/container.xml` gives the OPF package; its spine gives the chapter order and
  its manifest the files. Each spine XHTML goes through the HTML path. A chapter's name comes from
  the table of contents (EPUB 3 `nav` or EPUB 2 `toc.ncx`), else its first heading, else
  "chapter N". A book whose `META-INF/encryption.xml` lists anything other than fonts is refused as
  "protected by DRM".
- **The OLE container** (bytes `D0 CF 11 E0`) is recognized by the registry and refused with
  "old Office files (.doc, .xls, .ppt) and password-protected Office files aren't supported yet;
  save it as .docx, .xlsx or .pptx", so the person knows what to do.

### 5.5 Link fetching

- `java.net.http`, 10 s connect and 30 s total timeouts (`fetch-timeout`);
- redirects followed by hand (at most 5), so each hop's host is checked by `AddressGuard` in the
  local-network mode of call 8;
- the body is capped at the per-file limit;
- `User-Agent: Pieria/1.0`;
- the fetched bytes become the original; the reader is chosen as in §5.3, step 2.

Fetching lives in the daemon, not in the readers module, which never touches the network.

### 5.6 From parts to messages

`DocumentIngestor` turns parts into messages for the document's session `doc:<id>`:

- **one message per part**, in order, role `document`, `createdAt` = the document date;
- **content** = a provenance line built from the format's display name, the title and the part's
  label, then the text, for example `PDF document — Q3 report.pdf, page 3:\n\n<text>` or
  `Spreadsheet — budget.xlsx, sheet Q3, rows 14–63:\n\n<text>`;
- **blank parts never reach this point** (readers drop them), so message index `i` is exactly
  `document_parts.idx`. The normalizer drops only blank messages and keeps order. The ingestor
  asserts that the normalized count equals the part count.

All messages go through `IngestionService.ingestDetailed` in one call (call 7).

### 5.7 Ingestion flow

```
console ──POST──▶ DocumentController ──▶ DocumentService.add(...)
                                         │ pick reader (files: sniff now, 415 on no match)
                                         │ dedupe by id ─▶ existing? return {duplicate}
                                         │ write original, insert row (queued)
                                         └ wake DocumentWorker
DocumentWorker (one virtual thread) ──▶ TaskRegistry.submit("document", …) ─▶ DocumentIngestor.run(id)
                                               reading:   (link: fetch) → reader → parts → document_parts
                                               ingesting: messages → ingestDetailed(origin?, citations)
                                               ready:     memory_count, finished_at
```

- **Trust.**
  - `outside`: pass
    `IngestOrigin(sourceId = "doc-<16 hex>", harvester = "document", externalId = title, url = url)`.
    The existing governance then applies: only facts and events, keys namespaced
    `source:doc-…:<key>`, conflicts scoped to that one document, kept out of clusters and the wiki,
    and the `[untrusted · document · <title> · <url>]` label in prompts.
  - `own`: no origin. The memories are the person's own, all four types allowed, keys not
    namespaced, so a keyed fact in their notes may supersede an older one of theirs.

  The `doc-` prefix is **reserved**: creating a harvest source whose id starts with it is rejected.
- **Graph:** `GraphMode.DEFERRED`, as onboarding and harvest use, so sleep picks it up.
- **Chunk ledger:** `DISABLED`, as harvested documents use. A retry starts clean (call 13).
- **Concurrency:** one document at a time (call 12), and within it the harvest
  extraction-concurrency override, so a large drop can't starve interactive recall. The worker is a
  single virtual thread woken when a document is queued, like the other background workers; it runs
  each document as a `TaskRegistry` task and waits for it before taking the next.
- **Clean start:** before reading, forget the session's live memories except the person's
  corrections, and delete its messages and parts (call 13). On a first run there is nothing to
  remove.
- **Result:** `memory_count` is the number of memories live in the session afterwards
  (`activeMemoryIdsInSession`), not the batch's return count, so a retry reports the true total.
- **Failure:** any exception marks the document `failed` with a short `error` (the reader's message
  when it gave one). Bytes are kept for retry.

### 5.8 Citations

**Stamping.** `ingestDetailed` gains an optional `IngestCitations` argument (null for every
existing caller): the document id, format, title, url and, for each message index, the part's
locator and label. In `storeMemory`:

- right after the origin is stamped, `MemoryCitations.withCitation(payload, citations)` reads
  `source_message_index`;
- if it names a message in range, the part's citation is written; otherwise a document-level
  citation (no part) is written, which is less precise but never wrong;
- a `citation` key in the model's payload is **always** removed first, for every ingest, so model
  output can't claim provenance. With no document, nothing else changes.

**Payload shape** (`payload.citation`):

```json
{"document_id": "…", "format": "pdf", "title": "Q3 report.pdf", "part": 7,
 "label": "page 3", "locator": {"page": 3}, "url": null}
```

Documents never change and their memories go when the document is forgotten, so storing title,
format and label in the payload can't go stale, and reading a citation needs no lookup.

**Reading.**

- `MemoryCitations.parse(payload)` returns a shared DTO
  `Citation(documentId, format, title, part, label, locator, url)`, where `locator` is the open map
  of §5.1. The chip text is `title · label` (or just `title` for a document-level citation).
- It is added as a `@JsonInclude(NON_NULL)` field to:
  - `MemoryResponse`, set in `MemoryResponseConverter` next to `origin`. That covers memory lists,
    memory detail, search and recall evidence. Export carries the citation only inside the raw
    payload, which is enough.
  - `NowResponse.Item`.
- The gateway passes the JSON through. MCP recall output gains the field with no change to its
  prompts.

### 5.9 REST API

Under `/v1/profiles/{name}`:

| Method | Path | Purpose |
|---|---|---|
| POST | `/documents` | Multipart: one or more `file` parts, `own` (bool, default false), `lastModified` (epoch ms per file, optional). 202 with one entry per file: `{documentId, status: added\|duplicate, taskId?}`. 413 over the limit, 415 unsupported (message names the accepted formats) |
| POST | `/documents/link` | `{url}`. Same response. 400 for a non-http(s) URL or a refused address |
| POST | `/documents/text` | `{text, title?, own}`. Same response |
| GET | `/documents` | Page of documents, newest first: id, source, format, formatName, title, fileName, url, trust, status, error, partCount, memoryCount, addedAt, finishedAt, byteSize |
| GET | `/documents/{id}` | The document plus its parts: `idx`, locator, label, and text (the reader's text from `document_parts`, so it matches the original) |
| GET | `/documents/{id}/original` | The original bytes. See §5.12 for headers |
| POST | `/documents/{id}/retry` | Re-run a `failed` document. 409 otherwise |
| DELETE | `/documents/{id}` | Forget the document. 204 |

Daemon-wide:

| Method | Path | Purpose |
|---|---|---|
| GET | `/v1/document-formats` | The registry: per format its id, display name, extensions, and whether the original opens inline |

- Controllers stay thin: parse the request, make one `DocumentService` call, map to the response.
- DTOs live in `shared` (`api/request`, `api/response`).
- Multipart limits are set from the configured per-file limit:
  - `spring.servlet.multipart.max-file-size` is the limit;
  - `max-request-size` is 4 times the limit;
  - `MaxUploadSizeExceededException` maps to 413.
- A document belongs to exactly one space. A recall over a parent space returns citations of child
  documents; the memory's `profile` field (already set in multi-space recalls) tells the console
  which space's document URL to use.

### 5.10 Forgetting, profile deletion, restart

- **Forget** (`DELETE`):
  - forget every active memory in the session (`forgetMemory`), except memories that exist only as
    the person's corrections. Same rule as `HarvestItemIngestor.delete`; the helper that decides it
    is extracted rather than copied;
  - delete the session's messages and chunk ledger, the parts and the row, then the file;
  - a running ingest for the document is cancelled first, through the task registry.
- **Profile deletion:** the profile's documents, parts and files are deleted with it. Hook it into
  the same path that deletes the profile's other stores, so no file is left orphaned.
- **Restart:** tasks are in memory. On startup, documents in `reading` or `ingesting` go back to
  `queued`, and the worker takes them in order with a clean start (call 13). Bytes on disk make this
  possible. A link with no bytes yet is fetched again.

### 5.11 Console

**Add, from anywhere.** An **Add** button at the top of the sidebar (and `⌘/Ctrl+U`) opens an
*Add* drawer. Dropping files anywhere on the window opens it with the files in place. The picker's
`accept` list and the drop zone's wording come from `GET /v1/document-formats`.

```
┌ Add to "work" ─────────────────────────────── ✕ ┐
│ ┌───────────────────────────────────────────┐ │
│ │  Drop documents, spreadsheets, slides,    │ │
│ │  e-books or text files                    │ │
│ │          or  [Choose files]               │ │
│ │  PDF · Word · Excel · PowerPoint ·        │ │
│ │  OpenDocument · CSV · RTF · HTML · EPUB … │ │
│ └───────────────────────────────────────────┘ │
│  Link   [ https://…                    ] [Add] │
│  Text   [ paste here…                        ] │
│         [ title (optional) ]            [Add] │
│                                               │
│  [ ] These are my own notes                   │
│      Off: treated as outside content —        │
│      facts and events only, never tasks or    │
│      instructions. (Not available for links.) │
│                                               │
│  Q3 report.pdf      reading…                  │
│  budget.xlsx        already added on 2 Dec ↗  │
│  old-plan.doc       old Office files aren't   │
│                     supported yet — save as   │
│                     .docx                     │
│                                               │
│  Add a single memory instead →                │
└───────────────────────────────────────────────┘
```

The existing *Add memory* drawer stays, reachable from the drawer and from Memories.

**Documents screen** (Knowledge group, `/p/:profile/documents`): a list with format icon, title,
own/outside badge, added date, status (queued, reading, ingesting with task progress, ready with
the memory count, failed with the reason and **Retry**), and actions **Open original** and
**Forget** (with confirmation saying how many memories go with it). The format icon comes from a
small map keyed by format id with a generic document icon as the fallback, so an unknown new format
still shows.

**Document view** (`/p/:profile/documents/:id?part=n`):

- metadata, **Open original** and **Download**;
- the parts in order, each headed by its label;
- with `?part=n`, the part is scrolled into view and highlighted;
- below, "Memories from this document" (the memory list filtered by the document's session).

**Citation chip:** `📄 Q3 report.pdf · page 3`, shown on memory detail, Now items and recall
evidence. Clicking it opens the document view at the part. A secondary icon opens the original
directly: an inline-viewable original at `#page=N` when the locator has a page, a linked document at
its URL.

New code follows the existing console structure (`features/documents/`, `api/documents.ts`,
TanStack Query keys, the existing `ui/` controls) and the current design styles.

### 5.12 Security

- **Serving originals:**
  - always with `X-Content-Type-Options: nosniff` and the format's media type;
  - inline only when the format is `inlineViewable` (PDF), so the browser's viewer opens it at a
    page;
  - everything else, including stored HTML, as `Content-Disposition: attachment` with
    `Content-Security-Policy: sandbox`, so nothing dropped can run script in the daemon's origin;
  - the file name in `Content-Disposition` is sanitized (RFC 6266 `filename*`).
- **Untrusted text** reaches prompts only through the existing origin label path.
  `MemoryOrigin.oneLine` already cleans the title used as `externalId`.
- **Uploads:** size-limited; the format is sniffed, not trusted from the extension; nothing is
  written under a user-supplied name.
- **Readers:** `SafeZip`, `SafeXml` and the limits of §5.3; macros, scripts and embedded objects
  are never run or read; EPUB and HTML go through jsoup to Markdown, so no markup survives.
- **Fetching:** the address guard (call 8), a redirect cap and a body cap.
- **Kept corrections:** a correction that outlives its forgotten document shows its chip as
  "document removed" (call 15).

### 5.13 Configuration

`pieria.documents.*` (global, with the usual config-file mapping):

| Property | Default |
|---|---|
| `max-file-bytes` | 26214400 (25 MB) |
| `spreadsheet-rows-per-part` | 50 |
| `fetch-timeout` | 30s |

The reader safety limits are constants in `ReadLimits`, not configuration.

### 5.14 Documentation

- A phase record `docs/phases/phase-20-drop-in-documents.md` when it lands.
- A design-constraint bullet in `AGENTS.md`: documents and citations, citations stamped by Java,
  readers as one class per format, and the `doc-` source-id prefix reserved.
- `AGENTS.md`'s module list gains `document-readers`; the REST table in `AGENTS.md` and `README.md`
  gains the endpoints.
- `modules/document-readers/README.md`: the interface, the building blocks and "adding a format".
- The M2 roadmap page updated: open questions answered, sub-plan linked.

## 6. Testing

- **Reader contract tests:** an abstract `DocumentReaderContractTests` that every reader's test
  extends with its fixtures. It checks that the reader recognizes its own fixtures and not the
  others'; that parts are non-blank, in order, each with a label; that reading is deterministic;
  and that truncated, malformed and limit-breaking input gives `UnreadableDocumentException` and
  nothing else. A registry test checks that every registered reader has a contract test and that no
  two readers claim the same extension.
- **Per reader**, with tiny fixtures built in the test (zips written with `java.util.zip`, RTF and
  CSV as strings), plus a small checked-in PDF if none exists yet:
  - Word and OpenDocument text: headings (including a localized style id), tables, line breaks;
  - Excel and OpenDocument spreadsheets: shared and inline strings, formulas, date cells (both Excel
    date systems), hidden sheets, repeated rows and columns, the repeat limit;
  - PowerPoint and OpenDocument presentations: slide order differing from file order, titles,
    notes, hidden slides;
  - CSV/TSV: quoting, line breaks in quotes, `;` delimiter, header row numbering;
  - text: BOM, UTF-16, Windows-1252 fallback, NUL refusal;
  - RTF: `\'hh`, `\uN` with `\ucN`, skipped destinations, `\info` title and date;
  - EPUB: spine order, TOC names, DRM refusal;
  - the OLE container's message; a zip bomb; a DTD; an extension that doesn't match the bytes.
- **`DocumentIngestor`** with the fake `ModelGateway`:
  - the citation is stamped from `source_message_index`, with the reader's label;
  - a missing or out-of-range index gives a document-level citation;
  - a model-supplied `citation` is removed;
  - outside documents get an origin and only facts and events;
  - own documents get no origin;
  - the document date reaches `stated_at`.
- **`DocumentService`:**
  - dedupe for files, text and URLs;
  - forget removes memories, messages and the file, and keeps the person's corrections;
  - profile deletion removes files;
  - restart resubmission;
  - retry only from `failed`;
  - the reserved source id is enforced.
- **Link fetch** against a localhost stub, including a PDF link and an `octet-stream` response. The
  stub needs a test-only allowance for loopback, passed through configuration, not a production
  seam.
- **Onboarding:** existing PDF onboarding tests pass through the delegating extractor.
- **Controllers:** multipart parsing, 202/413/415/409, original-download headers, the formats
  endpoint.
- **Regression:** existing ingestion, origin and harvester tests pass unchanged, proving prompts are
  byte-identical, payloads are unchanged with no document, and `HtmlToMarkdown` behaves the same
  after its move.
- **Console:** component tests for the drawer (drop, duplicate state, an unsupported file's
  message, the switch hidden for links), the citation chip, and the document view's part highlight.
- **Manual (exit criteria):** drop one file of each format in the console; open a citation from
  each; drop each again and see "already added"; the owner runs `nativeCompile`.

## 7. Left to the builder

- Class names beyond the ones above, and the daemon package (suggested:
  `dev.alvo.pieria.documents`).
- Exact SAX/StAX handling details and fixture contents.
- Paging shape of `GET /documents` (follow the memory list's conventions).
- How the console polls status (task polling or refetching the list).
- Icon choices and exact copy, within the existing design styles.
- The order of work, as long as the readers module and its contract tests come first.

## 8. Risks

- **The model's `source_message_index` can be wrong.** A wrong-but-in-range index gives a
  plausible but wrong part, which is the one anti-goal not fully closed. Mitigation: each message
  starts with its own label in the provenance line, so a mismatch is visible in the document view.
  Measure it during the manual check; if it's common, a follow-up can ground the citation by
  checking that the memory's key words appear in the cited part and fall back to document level
  otherwise.
- **Large documents** cost many model calls and can take a long time on a local model. They run
  one at a time in the background with progress shown; the file limit is the only bound.
- **Format coverage of hand-written readers.** Office and OpenDocument files vary (text boxes,
  footnotes, comments, grouped shapes). The readers aim for the body text, tables and notes; what
  they miss is missing from memories but never wrong. Footnotes, comments and text boxes are a
  follow-up if the manual run shows they matter.
- **Moving the Tika dependency** to a new module could change the native build's classpath. The
  exclusions move with it unchanged; the owner's `nativeCompile` run is the check.
- **PDF inline in some browsers.** If a browser refuses inline PDF from the console's origin, fall
  back to download. Checked during the manual run.

## 9. Follow-ups

- Legacy Office (`.doc`, `.xls`, `.ppt`) as one more reader, in its own change with a native-build
  check.
- Footnotes, comments and text boxes in Office and OpenDocument readers, if needed.
- Refreshing a link (re-fetch, retire what the new version no longer says, as harvesting does).
- `pieria add` in the CLI and an MCP tool.
- Grounded citations (risk above).
- Exporting originals.
- M5 connectors reading attachments with the same readers and citing their items through the same
  store.
