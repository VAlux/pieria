# Drop-in documents: how files are read and cited

- **Status:** shipped, December 2026 (phase 20). The native build and manual check are still open in
  [M2](../m2-drop-in-ingestion.md).
- **Supports:** [M2 Drop-in ingestion](../m2-drop-in-ingestion.md),
  [M5 Personal connectors](../m5-personal-connectors.md)
- **Roadmap:** [README](../README.md)

## Goal

What the [M2](../m2-drop-in-ingestion.md) milestone built, in enough detail to change it safely.

## Decisions

- **The original is kept,** on disk under the data root, one folder per space. Forgetting deletes it.
- **The same thing twice is a no-op.** A file or text is known by its bytes, a link by its normalized
  URL. A link isn't fetched again.
- **Java writes the citation,** from the message the memory came from. One supplied by the model is
  always removed.
- **Each reader names its own places** (page, section, sheet and row), so nothing later depends on the
  format.
- **Every part is extracted, or the file is refused.** Nothing is cut short silently.
- **Relative dates** resolve against the document's date, then the file's modified time, then the drop
  time. A link uses its fetch time.
- **Outside content by default.** Each outside document is its own source (`doc-…`), gives only facts
  and events, and keeps its keys to itself. Files and pasted text can be marked "These are my own
  notes"; a link never can.
- **Outside documents feed clusters and the wiki** unless their `synthesis` switch is off
  ([design](../../superpowers/specs/2026-12-18-outside-content-in-clusters-and-wiki-design.md)).
- **A correction outlives its document,** and its citation then reads "document removed".

## What shipped

- **Formats:** PDF; Word, Excel and PowerPoint (`.docx`, `.xlsx`, `.pptx` and their macro twins);
  OpenDocument; CSV and TSV; plain text, Markdown and RTF; HTML; EPUB. The console asks the daemon for
  the list. Pasted text is read as Markdown.
- **Spreadsheets** get an overview per sheet, then groups of rows, each row with its column headers.
- **One worker,** one document at a time, in session `doc:<id>`.
- **Retry compares, it doesn't start over.** Matching memories keep their ids and corrections, and old
  ones go only after a clean run. A failed or cancelled document says why and can be retried.
- **Opening the original:** a PDF opens at the cited page, a link opens the live page, and other formats
  download while the console highlights the part.
- **Safe links.** Loopback, link-local and reserved addresses are refused, and so are links with a user
  name or password. Private network addresses are allowed.
- **Console:** a Documents screen, an Add button and drop target everywhere, and citations on memories,
  Now items and recall evidence.

### Limits

| What | Limit |
|---|---|
| One file | 25 MB (`pieria.documents.max-file-bytes`) |
| One request | 100 MB and 100 files; the console splits a bigger drop |
| Spreadsheet rows per part | 50 |
| Link fetch | 30 s, 5 redirects |
| Zip-based files | 10,000 entries, 100 MB per entry, 200 MB in all |
| Spreadsheet | 2,000,000 non-empty cells |
| Text from one file | 50 characters per byte, at least 32 million, at most 200 MB |
| One web page or chapter | 25 MB, 500,000 markup starts |
| One PDF stream | 32 MB decoded, 8 MB for an object stream, 200 MB per file |
| One PDF page | 32 MB of content, 500,000 glyphs, 100,000 form draws |

Raising the file limit means raising the request limit with it.

### Hostile files

- **Streams are measured before PDFBox reads them,** because a few kilobytes can decode to gigabytes. A
  second check after loading covers fonts, character maps and metadata. A stream that can't be measured
  is refused.
- **Pages are counted before their text is kept.** PDFBox parses a form again every time it is drawn,
  and forms that draw each other can reach a million draws in 2 KB.
- **No attachments and no automatic parser.** `PdfReader` names an extractor that declines every
  embedded file, because Tika otherwise builds its automatic parser for them.
- **The limits bound time, but not to seconds.** The slowest known file took about 35 seconds. Cancelling
  stops a read within milliseconds.
- **The last line of defence.** A read that still runs out of memory fails that document only. It is a
  backstop, not a guarantee.
- **Two known gaps** are listed in [M2](../m2-drop-in-ingestion.md#carried-over-from-shipped-work).

## Open work

The PDF gaps, more formats, and adding documents from the CLI are in
[M2](../m2-drop-in-ingestion.md#carried-over-from-shipped-work). Refreshing pages and watching folders are
in [M5](../m5-personal-connectors.md).

## Built in

- [`modules/document-readers/`](../../../modules/document-readers/): one class per format, listed in
  `DocumentReaders.standard()`, with no Spring, storage or model code
- [`documents/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/documents/),
  [`console/src/features/documents/`](../../../console/src/features/documents/)

## Design

- [Spec](../../superpowers/specs/2026-12-04-drop-in-documents-design.md),
  [plan](../../superpowers/plans/2026-12-04-drop-in-documents.md)
