# M2 — Drop-in ingestion and original documents

- **Status:** agreed with the owner; not yet designed
- **Depends on:** nothing
- **Unblocks:** [M5 Personal connectors](m5-personal-connectors.md), which reuses the document
  store and citations
- **Roadmap:** [README](README.md)

## Goal

The person throws something at Pieria from the console and it's ingested:

- a link;
- a PDF;
- a Word document;
- an Excel spreadsheet;
- pasted text.

The original stays available. Every memory taken from it points back to it, so the person can open
the source and check.

## Why

The owner's typical workflow includes "just throw in a link and get the page ingested, throw some
Word, PDF or Excel document and have it ingested". People think in documents, not in single facts.
A fact they can't trace back to its source is a fact they won't trust.

## What exists today

- **The building blocks are in onboarding, but only from the command line.**
  - Single web pages: [`WebOnboardingSource`](../../modules/daemon/src/main/java/dev/alvo/pieria/onboarding/WebOnboardingSource.java)
    and [`HttpWebFetcher`](../../modules/daemon/src/main/java/dev/alvo/pieria/onboarding/HttpWebFetcher.java).
  - PDFs: [`TikaPdfExtractor`](../../modules/daemon/src/main/java/dev/alvo/pieria/onboarding/TikaPdfExtractor.java).
  - Text and markdown files.
  - The entry points are `pieria onboard` and `POST /onboard/async`
    ([`OnboardController`](../../modules/daemon/src/main/java/dev/alvo/pieria/api/controller/OnboardController.java)).
    That endpoint takes paths on the daemon's machine, which a browser can't supply.
- **Word and Excel aren't supported.** Only Tika's PDF parser is bundled. The standard Tika package
  broke the native build once; the reason is noted in
  [`modules/daemon/build.gradle.kts`](../../modules/daemon/build.gradle.kts).
- **Originals aren't kept.** Extraction keeps only the text, as `messages` rows. There's nothing to
  open later.
- **Citations are still pending** ([POTENTIAL_FEATURES #11](../POTENTIAL_FEATURES.md)).
- **A better web-page converter already exists.** The HTML crawler harvester
  ([`modules/harvesters/manifests/html`](../../modules/harvesters/manifests/html)) keeps headings,
  which `HttpWebFetcher` doesn't.

## Scope

- **An "Add" drop zone in the console:** paste a URL, drop files, or paste text. It needs an
  upload endpoint on the daemon (multipart, loopback only, size-limited) that runs the existing
  onboarding pipeline as a daemon task.
- **Formats:**
  - **web page:** reuse the crawler's heading-preserving conversion for one page;
  - **PDF:** existing extractor;
  - **`.docx` and `.xlsx`:** read the zipped XML directly instead of pulling in the full Tika
    package, so the native build stays safe;
  - **plain text and markdown.**
- **Spreadsheets get their own treatment.** Each row becomes text alongside its column headers,
  large sheets get a summary, and the sheet and row are kept for citations. Turning a table into
  standalone facts loses its structure.
- **An original-document store,** per space, content-addressed: the file (or the fetched page) and
  its metadata. Dropping the same thing twice is a no-op.
- **Citations end to end.** Each memory records:
  - its document;
  - where in it the memory came from: page, section, or sheet and row.

  Shown on the memory, on Now items ([M1](m1-now.md)) and in recall responses.

## Out of scope

- OCR for scanned PDFs: images are turned off in the native build (see the `TikaPdfExtractor`
  notes).
- Legacy `.doc` and `.xls`, and presentations.
- Watching folders or sites for changes. That's a connector ([M5](m5-personal-connectors.md)) or
  the existing HTML crawler.

## Exit criteria

- Dropping each supported kind in the console produces memories whose citation opens the original.
- Dropping the same item again changes nothing.
- The native build still succeeds: the owner runs `nativeCompile`.
- `./gradlew test` passes.

## Builds on

- [`modules/daemon/src/main/java/dev/alvo/pieria/onboarding/`](../../modules/daemon/src/main/java/dev/alvo/pieria/onboarding/)
- [Phase 16](../phases/phase-16-knowledge-harvesters.md): origins and "data, not direction"
- [`console/src/features/add-memory/`](../../console/src/features/add-memory/)
- [POTENTIAL_FEATURES #11 (citations)](../POTENTIAL_FEATURES.md)

## Sub-plans

| Sub-plan | Status | Link |
|---|---|---|
| Drop-in ingestion, document store and citations (design) | not started | — |

## Open questions

- **Is a dropped document the person's own** (trusted, like their notes), **or outside content**
  (data, not direction, like a harvested page)? A web page is clearly outside content. A Word file
  could be either.
- **Keep the original bytes, or only the extracted text and metadata?** This trades disk use and
  privacy ([M4](m4-privacy-controls.md)) against being able to open the real file.
- **What size limit applies per file?**
