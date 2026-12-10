# Phase 20 - Drop-in documents, original store and citations

## Current status

Implemented on the `feature/m2-drop-in-documents` branch: schema (`V13__documents.sql`), the
`document-readers` module, the document store and worker, the REST endpoints, citations on memories,
Now items and recall evidence, and the console's Documents screen, Add drawer and citation chips.
Awaiting the owner's `nativeCompile` of the daemon and harvesters and the manual exit check below.

## Context

Onboarding could read a PDF or a page from the command line but kept only text, so a memory could not
point back at its source. The person can now drop a link, a file or pasted text into the console.
Pieria keeps the original, ingests it in the background, and stamps every memory with a citation
(the document and the place in it) that opens the source.

**Decisions** (the full reasoning is in the spec):

1. The original bytes are kept under the data root, one folder per space; forgetting deletes them.
2. Per-file limit 25 MB, configurable.
3. A file or text is identified by its bytes, a link by its normalized URL. Dropping it again is a
   no-op pointing at the existing document ("already added"). A link is not re-fetched.
4. Citations are stamped by Java at store time from `source_message_index`. The model never writes
   one, and a model-supplied `citation` payload key is always removed.
5. Relative dates resolve against the document's own date, else the file's last-modified time, else
   the drop time (a link uses its fetch time).
6. Tables share one renderer: a Java-built overview per sheet, then rows in groups, each row written
   with its column headers; spreadsheet dates become ISO dates.
7. No extraction budget: every part of every document is extracted. The file limit and the reader
   safety limits below are the only bounds; a file over one is refused, never cut short.
8. Link fetching refuses loopback, link-local, unspecified, multicast and reserved addresses; private
   LAN addresses are allowed.
9. "Open the original": PDF opens in the browser at the cited page, a link opens the live URL, every
   other format downloads and the document view highlights the cited part.
10. Recall prompts do not change; citations appear in responses and the console.
11. Each outside document is its own source (`doc-` plus 16 hex of its id); harvest source ids
    starting with `doc-` are rejected.
12. One document worker drains `queued` rows one at a time.
13. A retry or restart reconciles (see below), it does not forget first.
14. Document memories reach the importance assessment and Now.
15. A correction kept after its document is forgotten keeps its citation; the chip reads
    "document removed".
16. A Documents screen, an Add button and drop target on every screen, citation chips on memories,
    Now items and recall evidence.
17. Each reader writes the place label for its own parts, so nothing downstream branches on format.
18. The console asks the daemon which formats it accepts.
19. `format` (the reader) and `source` (`file`, `link`, `text`) are separate.
20. Pasted text is read as Markdown.

**Trust.** A dropped document is outside content by default: an origin, only `fact` and `event`,
keys namespaced to the document, kept out of clusters and the wiki. Files and pasted text have a
"These are my own notes" switch; a link is always outside content.

**What shipped beyond or differently from the spec:**

- **Retry and restart reconcile.** The new run's memories that match keep their ids, the person's
  corrections stay current, and old memories are forgotten only after the run finished with no
  unparseable chunk. A failed run forgets nothing.
- **Failures are retryable and say why.** A model outage ends the document `failed` with "the model
  wasn't available — retry once it's running"; a cancel ends it `failed` with "cancelled — retry to
  read it again". A document with no extractable text fails with the OCR message, not `ready`. A run
  that ends with anything else escaping, even an `Error` such as running out of memory, ends the
  document `failed` with "the file could not be read", so it can be retried and is not re-read at
  every start.
- **Links with a user name or password are refused.** The post-redirect URL is used for reading and
  detection but not stored; identity stays the URL that was dropped.
- **Upload limits.** 25 MB per file (`413 too_large`, naming the file), 100 MB and up to 100 files
  per request (`413 too_large` "… in total — add fewer files at a time", `413 too_many_files`),
  `415 unsupported_format`. The console sends a bigger drop in batches of at most 100 files and
  100 MB, and a file over 25 MB alone, so one refusal fails only its own batch.
- `GET .../documents/{id}?parts=false` returns the document without part text (citation chips use
  it); `DocumentAddedResponse` carries `addedAt`.
- The Add drawer stages files until "Add N files", so "These are my own notes" applies to them; a
  typed title for pasted text is kept.

## Module

`modules/document-readers` is plain Java: no Spring, storage, model or network code. It depends on
`shared`, Tika's PDF module (moved from `daemon`, exclusions unchanged) and tika-core. One class per
format behind `DocumentReader`, listed explicitly in `DocumentReaders.standard()`; no
`AutoDetectParser`, no `ServiceLoader`. Tika builds an `AutoDetectParser` (through `TikaConfig` and
`ServiceLoader`) for a PDF's attachments whenever the parse context names no parser, so `PdfReader`
names an extractor that declines every embedded document and `EmptyParser`: attachments are not
read. `shared` gained jsoup, `HtmlToMarkdown` and `AddressGuard`
(moved from `harvesters`) so there is one copy.

Formats: PDF; Word, Excel and PowerPoint (`.docx`, `.xlsx`, `.pptx` and macro-enabled twins);
OpenDocument (`.odt`, `.ods`, `.odp`); CSV and TSV; plain text, Markdown and RTF; HTML; EPUB. The
list is served by `GET /v1/document-formats`.

Reader safety limits live in `ReadLimits.standard()`: 10,000 zip entries; 100 MB per entry and 200 MB
total uncompressed; OpenDocument repeat runs expand at most 1,000 times and only when they hold a
value; 2,000,000 non-empty cells per workbook; part text at most 7,000 characters. XML goes through
`SafeXml` (any DOCTYPE is refused), zips through `SafeZip`.

The limits below bound what a small hostile file can make a reader build, with two known gaps:
an encrypted PDF's object streams, and a Type 3 font's glyph procedures marked as images (see PDF
streams). They were measured against the hostile files
we know of. At the standard limits, the worst case each allows was read or refused within a
256 MB heap. They bound time as well as memory, but not to seconds (see PDF pages). They are not a
proof that no file can exceed them, so a backstop sits behind them (below).

- **Expansion guard.** A document may produce at most 50 characters per byte of the file, never
  less than 32,000,000 and never more than the 200 MB total; past it the file is refused with "this
  file expands to far more text than its size — refusing to read it safely". Every reader charges
  its text to one `CellBudget` built from the input, so the guard cannot be skipped.
- **Web pages and e-book chapters.** jsoup builds the whole tree, a few hundred bytes per node,
  so one page, chapter, nav document or NCX over 25 MB, or with more than 500,000 markup starts, is
  refused before it is parsed. A markup start is `<` followed by a letter, `!`, `?` or `/`, so
  comments, bogus comments and end tags count as well as elements, and the text nodes between them
  are bounded by the same count. One tag with millions of attributes still costs about 350–400 MB
  within the 25 MB limit.
- **PDF streams.** PDFBox decodes a stream whole wherever it reads one, and a few kilobytes of
  compressed data can decode to gigabytes. So before PDFBox sees the file, a scan of its bytes finds
  every stream, runs its filters into a counter that keeps nothing, and refuses one over 32 MB
  decoded, an object stream over 8 MB, or a file over the 200 MB total.
  - The scan covers object streams decoded while the file loads, and ToUnicode CMaps, embedded
    fonts and XMP metadata decoded during extraction. It finds a `stream` keyword after `>>` and
    any whitespace or comments, as PDFBox does.
  - It skips streams marked `/Subtype /Image`, unless they have `/N` and `/First`: PDFBox reads an
    object stream whatever its subtype. A CMap or font program that claims to be an image is
    caught by the check after loading (below).
  - In a filter chain it runs the filters before the first image codec, because they run in full
    whatever follows, and measures their output. An image codec first leaves nothing to measure.
  - These are refused as unreadable, because what PDFBox would decode can't be known:
    - a `stream` keyword whose dictionary can't be found;
    - an indirect `/Filter` that can't be resolved from the bytes, for example one stored in an
      object stream;
    - an indirect `/Filter` or `/DecodeParms` defined more than once.
  - Sizes: 32 MB holds the largest embedded fonts in common use. A PDF embedding the whole 23 MB
    Arial Unicode font reads in under a second in a 256 MB heap. Of the denser things PDFBox builds
    from a stream, a 32 MB 4-byte CMap fits in 256 MB. An object stream costs
    15–25 bytes of heap per byte, so 4 MB fits in 128 MB and 8.7 MB needs more.
  - XMP metadata over 1 MB is left out of the read, because Tika's time to parse it grows faster
    than its size: 1 MB took about 4 seconds. Title and dates come from the document information
    dictionary as well.
  - After loading, a second layer measures every font the pages and their forms use, once per
    document, whatever `/Subtype` its streams claim. It covers the ToUnicode map, an embedded
    encoding CMap, a CID font's CIDToGIDMap and `/FontFile`, `/FontFile2` and `/FontFile3`, with the
    same limits. It also measures the catalog's `/Metadata` the same way.
  - An encrypted file's streams are measured once PDFBox has decrypted them.
  - **Known gap:** an encrypted file's object streams. PDFBox decrypts and decodes them while it
    loads the file, before any check can run, so a small encrypted file can still make PDFBox decode
    one whole. Only the backstop below stands behind that.
  - **Known gap:** a Type 3 font with no `/Widths`. PDFBox parses each glyph procedure in
    `/CharProcs` to find its width. A glyph procedure marked `/Subtype /Image` is skipped by the raw
    scan, and the second layer does not look at `/CharProcs`, so PDFBox decodes it whole. Only the
    backstop below stands behind that. The follow-up is to measure `/CharProcs` in the second layer.
- **PDF pages.** PDFBox parses a page's content into tokens before it draws anything, so one huge
  string or operand list fills memory. Each page's content, with every Form XObject it reaches at any
  depth, is refused past 32 MB decoded. Parsing 32 MB of one operand list fits in a 192 MB heap;
  64 MB needed 256–512 MB. A content stream compressed with an image filter is refused, because
  decoding it would run an image codec. A counting pass then parses the pages without keeping their
  glyphs. PDFBox keeps every glyph of a page until the page ends, so this pass refuses:
  - a page that draws more than 500,000 glyphs (a dense printed page draws a few thousand), and a
    document whose glyphs pass the expansion guard;
  - a page that draws forms more than 100,000 times;
  - a document whose form draws, each charged the form's decoded size and at least 64 bytes, pass
    200 MB.

  PDFBox parses a form again every time it draws one, and forms drawing each other ten times over
  reach a million draws in 2 KB. An empty draw costs about 3 µs, so 100,000 of them take about a
  third of a second.

  These limits bound time but don't make it short. The slowest file we know of stays inside every
  limit: one page drawing a 2 KB form 99,999 times, for about 200 MB of parsing. It took about
  35 seconds here and about 50 seconds in review. Every pass stops within milliseconds once the
  read's thread is interrupted, so cancelling a document stops its read: about 5 ms after the
  interrupt, in that file.

**Backstop.** Every read goes through `DocumentReaders.read`. If a read runs out of memory anyway,
the error is caught there and the document fails as "the file could not be read". By then the read
has unwound and what it built is unreachable, so the heap recovers. This is a backstop, not a
guarantee: another thread allocating at the same moment can be the one that runs out.

## Endpoints

All under `/v1/profiles/{name}`, except the formats list.

| Method | Path | Purpose |
|--------|------|---------|
| POST | `/documents` | Multipart `file` parts (and `own`, `lastModified`); `202` with one `added`/`duplicate` entry per file |
| POST | `/documents/link`, `/documents/text` | Add a link or pasted text |
| GET | `/documents`, `/documents/{id}` | List (`limit`, `offset`); one document with its parts (`parts=false` omits them) |
| GET | `/documents/{id}/original` | The original bytes: inline where safe, otherwise a sandboxed download |
| POST | `/documents/{id}/retry` | Read it again |
| DELETE | `/documents/{id}` | Forget the document, its memories, messages and bytes |
| GET | `/v1/document-formats` | Accepted formats |

## Limits and settings

| Setting | Default |
|---------|---------|
| `pieria.documents.max-file-bytes` | `26214400` (25 MB) |
| `pieria.documents.spreadsheet-rows-per-part` | `50` |
| `pieria.documents.fetch-timeout` | `PT30S` |
| `pieria.documents.poll-ms` | `2000` |
| `pieria.documents.scheduler-enabled` | `true` |
| `spring.servlet.multipart.max-request-size` | `104857600B` (100 MB) |
| `server.tomcat.max-part-count` | `201` (100 files at two parts each, plus one) |

Raising `max-file-bytes` means raising the request size with it. Link fetches connect within 10 s and
follow at most 5 redirects.

## Follow-ups

- Legacy `.doc`, `.xls`, `.ppt` (needs Apache POI, which broke the native build before; one more
  reader).
- OCR for scanned PDFs and images.
- Refreshing a changed web page; watching folders and sites (M5 connectors).
- A CLI or MCP command to add documents.
- Exporting originals with `GET /export`.

## Design

The specification is [`../superpowers/specs/2026-12-04-drop-in-documents-design.md`](../superpowers/specs/2026-12-04-drop-in-documents-design.md)
and the implementation plan is [`../superpowers/plans/2026-12-04-drop-in-documents.md`](../superpowers/plans/2026-12-04-drop-in-documents.md).
Milestone: [M2](../roadmap/m2-drop-in-ingestion.md).

## Acceptance

Drop one file of each format, open a citation from each, then drop each again and see "already
added". `./gradlew test` and the console tests pass, and the owner's `nativeCompile` succeeds.
