# document-readers

Turns the bytes of one document into a title, a date and citable parts. A plain `java-library`
(package `dev.alvo.pieria.documents.read`) that depends on `shared` (jsoup, `HtmlToMarkdown`) and on
Tika's PDF module. No Spring, storage, models or network. The daemon uses it; connectors can too.

## The interface

```java
public interface DocumentReader {
  DocumentFormat format();
  boolean recognizes(Probe probe);                  // do the bytes look like this format? never throws
  ReadDocument read(ReadInput input) throws UnreadableDocumentException;
  default boolean signatureOnly() { return false; } // reliable signature: may be found without an extension
}
```

- `ReadInput(bytes, fileName, url, limits)` in; `ReadDocument(title, date, parts)` out (title and
  date may be null). `ReadPart(locator, label, text)`: the locator is an ordered map (`page`, `slide`,
  `sheet`, `chapter`, `section`, ...); labels and string locator values are capped at 200 characters.
- Readers return parts in reading order, drop blank ones and never truncate: a long part is split
  into consecutive parts with the same locator and label.
- `UnreadableDocumentException` carries a short message for people ("the file is too large to read
  safely"). Anything else a reader throws is a bug.
- `DocumentReaders.standard()` is the registry: an explicit list (no ServiceLoader). A dropped file is
  matched by extension, and the bytes must agree; an unknown extension falls back to the
  `signatureOnly()` readers in list order. A link is matched by media type, then URL extension, then
  signature. Pasted text is always Markdown. PDF is listed first.

## Building blocks (`support`)

| Class | Use |
|---|---|
| `SafeZip` | opens a zip, enforces the limits, refuses duplicate entry names |
| `SafeXml` | StAX factories with DTDs, external entities and entity expansion off |
| `TextDecoding` | UTF-8 (BOM stripped), UTF-16 with BOM, else Windows-1252 by a 32-entry table; binary input refused |
| `SectionSplitter`, `SectionParts` | split Markdown by heading levels 1-6; split over-long parts by paragraph, line, then a hard cut |
| `SlideParts` | slide parts with notes and titles |
| `TableRenderer`, `CellNumbers` | sheet overview and row groups with column headers; number and date cell formatting |
| `CellBudget` | counts non-empty cells, row slots and characters against the limits |
| `OoxmlPackage`, `OdfPackage`, `OdfBlocks`, `OdfText` | shared by the Office and OpenDocument readers |
| `DocumentDates` | ISO metadata dates |

## Limits and hostile input

`ReadLimits.standard()`: 10,000 zip entries; 100 MB per entry and 200 MB in total uncompressed;
OpenDocument repeat runs expand at most 1,000 times and only when they hold a value; 2,000,000
non-empty cells per workbook; part text at most 7,000 characters. `maxTotalBytes` is also the budget
for characters (a PDF's extracted text, a workbook's rendered text). Exceeding a limit is an
`UnreadableDocumentException` ("the file is too large to read safely").

Rules for every reader:

- All XML goes through `SafeXml`; any DOCTYPE is refused, with no network or file access. EPUB
  NCX/nav are parsed with jsoup.
- All zips go through `SafeZip`. Macros, scripts and embedded objects are never read.
- Never build `BigDecimal`/`BigInteger` from untrusted text in a hot path; use `double`, and print
  non-finite values as the raw text.
- Count characters as well as cells. Repeated or sparse structures are bounded per sheet. Any text a
  reader repeats per part or row must be budgeted or capped.
- Text-based readers (txt, md, csv, tsv, html) refuse bytes with a binary signature
  (`Probe.hasBinarySignature()`).
- Body lines that look like Markdown headings are backslash-escaped, so they cannot start sections.
- PDF: `PDFParser` is used directly with OCR and image extraction off. PDFs that need a user password are refused
  ("password-protected PDFs aren't supported yet"; owner-password-only ones read); the decryption
  provider is deliberately not shipped. Text outside the pages (bookmarks, form values) becomes one
  extra part, `bookmarks and form fields`, rather than being attributed to the last page.

## Adding a format

1. Write a class in `formats/` implementing `DocumentReader`, using the building blocks above.
2. Add one line to `DocumentReaders.standard()`.
3. Add `<Reader>Tests` extending `DocumentReaderContractTests` with small fixtures (built in code,
   see `Fixtures`) and a few malformed inputs. `DocumentReadersTests` fails if a registered reader has
   no contract test or two readers claim the same extension.

Nothing else changes: the ingestor, citations, API and console are format-agnostic, and the console
learns the new extensions from `GET /v1/document-formats`.
