# Source change review

- **Status:** shipped, December 2026
- **Supports:** the [space overview](../m3-space-overview.md), [personal connectors](../m5-personal-connectors.md) and [context and knowledge quality](../context-and-knowledge-quality.md)
- **Roadmap:** [README](../README.md)

## Goal

When a source changes something a person corrected, show both and let the person decide.

## Why

A person corrected a renewal date to June 30, and a later supplier update says July 31. The newer statement used to
replace the correction without a word. Either of them can be right, and only the person knows.

## Decisions

- **A source never replaces a correction.** A new statement about the same subject is moved beside it, and both hold
  until the person decides. This also covers a statement from another turn or another item.
- **A change is recorded with the version it belongs to,** in one transaction, before the cursor is saved. Reading the
  same version again adds nothing, and an incomplete extraction records nothing.
- **Reading again is not a change.** Changes come from digests of the source's text, never from what the model extracted.
- **A part is compared only under a name of its own:** a turn's id or a document part's label. Without one, or with a
  name used twice, the whole item is compared.
- **One decision for each correction.** Later updates join the open comparison, which keeps every step and still
  compares with the last version the person accepted.
- **A decision holds until the source says something else.** An edit elsewhere on the page doesn't ask again.
- **Nothing is written without a preview.** The preview's token covers the action, its text, the source version and the
  correction. If any of them changes, applying is refused. Repeating an applied request returns the first result.
- **Only ids and digests are stored.** Text is read from the revision history when somebody looks, so forgotten text is
  gone here too.

## What shipped

- **Three decisions:** keep the correction, revise it, or report a [conflict](unresolved-conflicts.md). Keeping and
  revising end what the source says under the same key, which stays in history. Statements without a key stay as evidence.
- **States:** `new`, `changed`, `reprocessed`, `converged` (the source now agrees), `disputed` (waits for the person) and
  `gone`. If the source goes back to the accepted text, the comparison closes by itself.
- **`GET /source-changes`** with source, state, pending and time filters, `/source-changes/counts`, `/source-changes/{id}`
  and its `/preview` and `/apply`.
- **Console:** counts by source on the Sources page, waiting decisions in the overview, and a drawer with the source
  before, the source now and the person's value.
- **RAW sources** count changed items only, because nothing is extracted from them.
- **Deletion** removes the item's changes and comparisons and leaves only a number per source and day. The person's
  correction stays. An item that comes back starts anew.
- **Closed entries are kept for 90 days,** waiting ones until they are decided.

## Limits

- The comparison shows the statements read from the source, not its raw text, which isn't kept between versions.
- A harvested page has no named parts. The first edit of a page after a correction asks about it whenever the corrected
  statement was not read again, even if the edit was elsewhere.
- A person who only ended a memory left no value to compare, so that raises no question.
- Sleep asks nothing: when it finds a source statement at odds with a correction, both stay and nobody is asked.
- Versions read before this feature count as `new` the next time the item changes.

## Open work

- Successors of a dropped document. A document's id comes from its bytes, so a new version is a new document, and
  nothing links the two yet.

## Built in

- [`SqliteSourceChangeStore`](../../../modules/daemon/src/main/java/dev/alvo/pieria/storage/SqliteSourceChangeStore.java),
  [`source/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/source/),
  [`domain/source/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/domain/source/),
  [`SourceChangeController`](../../../modules/daemon/src/main/java/dev/alvo/pieria/api/controller/SourceChangeController.java)
- Migration `V27__source_changes.sql`
- [`SourceChanges.tsx`](../../../console/src/features/sources/SourceChanges.tsx)

## Sources

- [Design 07](../../superpowers/specs/2026-12-25-07-source-change-review-design.md)
