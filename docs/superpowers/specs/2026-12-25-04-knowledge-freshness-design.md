# Knowledge freshness and dependencies

Design proposal 04 of 9 · 2026-12-25 · [Series and shared rules](../../roadmap/context-and-knowledge-quality.md)

Builds on [code indexing](../../roadmap/shipped/developer-features.md), [documents](../../roadmap/shipped/drop-in-documents.md) and [wiki signatures](../../roadmap/shipped/wiki.md).

> **Implemented** on 2026-12-28; [knowledge freshness](../../roadmap/shipped/knowledge-freshness.md) describes the result.
> It differs from this design in three ways. State is computed on each read from recorded observations, so there is
> no worker. Verified provenance is offered as a suggestion, and only a person makes a link. A path has a
> repository identity derived from its scan folder.

## User outcome

A decision cites a method that moved. A summary relies on a document that changed. A person
can see which dependency changed, when it was last checked and whether the claim needs review.
The claim can still be true. No change here may revise, forget or supersede it automatically.

## What is tracked

Add a profile-local dependency edge from a specific assertion revision to an observable target.
Use explicit links and Java-verified provenance. A string that happens to resemble a path in model
output is only a suggestion. Only direct edges are in scope. Keep cluster and wiki invalidation
under their existing owners. Do not create another graph traversal or a filesystem watcher.

| Target | Stable locator within the profile | Compared observation |
|---|---|---|
| Code file | Repository identity and relative path | Indexed content hash |
| Code symbol | Repository, path, language, qualified name and overload identity | Signature and body fingerprints when available |
| Harvest item | Source ID and external item ID | Accepted item fingerprint and linked revision |
| Document part | Document ID and reader's part locator | Content fingerprint of the cited part |
| Supporting assertion | Assertion ID | Current selected revision ID and effective bounds |

Use symbol and file IDs as lookup accelerators only. Reindexing can change those IDs. If body
fingerprints are unavailable, conservatively compare the enclosing file and report that granularity.
A newly dropped file with different bytes is a different document until the person explicitly
associates a successor. Do not pair documents by title.

## Data and state

Persist edges with kind, locator, owner, origin of the link, accepted fingerprint, last checked
time and version. Maintain an indexed reverse lookup by target. Append observation and acceptance
changes at the recorded watermark so an earlier knowledge cutoff cannot see later drift.
Store hashes and identifiers, never a second copy of source prose.

| State | Evidence required | User action |
|---|---|---|
| `current` | Latest complete observation matches the accepted fingerprint | None |
| `needs_review` | Target changed, moved or became ambiguous | Inspect difference, confirm or relink |
| `source_missing` | An authoritative completed scan confirmed absence | Find replacement or detach |
| `unknown` | No baseline, partial scan, inaccessible source or unsupported historical view | Retry or inspect coverage |

No edges means no badge. Show individual states. For a summary prefer missing, changed, unknown,
then current. State reflects the last confirmed observation. Always display its date. An outage,
skipped file, truncated scan or unapproved sweep cannot establish absence. A confirmed unchanged
observation can restore `current`. A committed unambiguous rename may suggest the new path.
Copies, reused names and uncertain matches need explicit confirmation.

## Updates, reads and review

- Write a target change and a durable coalesced work item in the same transaction as a successful
  index, source or document update. Use stable target and version for idempotence. A bounded daemon
  worker recomputes affected edges in batches, with compare-and-set against observed versions.
  While work is pending, reads compare versions and report `unknown` instead of a stale green badge.
  Retry independently of [Sleep](../../roadmap/shipped/sleep.md). Never reset `slept_at`.
- `GET /freshness?state=needs_review` lists affected revisions with reason and observation time.
  `GET /memories/{id}/dependencies` lists authorized edges. `POST /memories/{id}/dependencies`
  attaches a verified target to an expected revision. `POST /dependencies/{id}/review` accepts
  `confirm`, `relink` or `detach` with expected edge and observed target versions. Concurrent changes
  return 409. Confirming accepts the displayed fingerprint without altering the assertion.
- Show warnings beside affected evidence in [context](2026-12-25-01-context-budget-design.md), memory details and the overview.
  A [session](2026-12-25-03-session-delivery-design.md) must see a changed warning once. Rank remains stable. When explicitly querying
  history, omit unversioned code observations and report limited coverage. Apply both endpoints'
  source and temporal restrictions before projecting an edge.
- Removing access hides an edge. Forgetting purges its locator and attached observations, even
  from past views. A source deletion that triggers forgetting takes precedence over missing badges.
  [07](2026-12-25-07-source-change-review-design.md) handles reviewing a person's surviving independent correction.

## Acceptance

Reindex identical content twice, then change one method in an overloaded class. Verify unrelated
decisions remain current at the supported granularity. Test rename with edits, copy, path reuse,
failed and partial scans, unchanged retried documents and a changed harvest item. Race confirmation
against another update, restart mid-batch and check both cutoffs. No test may change memory validity,
reactivate forgotten content, stamp Sleep or bypass existing wiki suppression.
