# Reviewing changes from sources

Design proposal 07 of 9 · 2026-12-25 · [Series and shared rules](../../roadmap/context-and-knowledge-quality.md)

Builds on [02](2026-12-25-02-unresolved-conflicts-design.md) and [04](2026-12-25-04-knowledge-freshness-design.md). Supports the [space overview](../../roadmap/m3-space-overview.md) and [personal connectors](../../roadmap/m5-personal-connectors.md).

> **Implemented** on 2026-12-30; [source change review](../../roadmap/shipped/source-change-review.md) describes the result and where it differs.

## User outcome

A person corrected a renewal date to June 30. A later supplier update says July 31. Show the
source change beside the person's correction. They can keep the correction, revise it explicitly
or flag a disagreement. The connector continues syncing while the person decides.

## Boundaries and identity

Start with completed FULL harvest items and document retries or explicitly linked successors.
RAW sources have item-level change counts only. Existing extraction, trust, cursor, sweep and
forgetting policies remain authoritative. This is a review of committed evidence. A preview
of a human correction never changes the original document or the remote system.

Track each occurrence by owner, source, item lifetime and stable fragment locator. Use a turn ID,
reader part locator or validated record key when available. Fall back to an item-level difference
when alignment is ambiguous. Never treat the model's chunk index as a stable source identity.
A recreated item after a tombstone starts a new lifetime.

Keep a versioned baseline containing the accepted source fingerprint, the accepted assertion
revision and content fingerprint, and any explicit person-authored override reference. Use the
existing item fingerprint for change detection. Distinguish re-extraction with unchanged source
from an actual source edit. Persist identifiers, change reason, before/after digests, sequence
and status. Resolve display text through authorized revision history or original parts on demand.
Retain open comparisons until resolved or removed. Keep closed activity for 90 days and the
latest baseline for the lifetime of the occurrence. Expiry never removes a person's correction.

## Classifying a completed observation

| State | Condition | Default |
|---|---|---|
| `new` | First complete observation of a source occurrence | Establish baseline and include in activity |
| `unchanged` | Same source and accepted value | No entry |
| `changed` | Source changed and prior accepted value has no independent correction | Show the difference and advance baseline |
| `disputed` | Source changed against a person's correction, or matching is ambiguous | Preserve the correction and queue a decision |
| `gone` | Confirmed removal of a fragment or item | Apply existing removal policy and expose only permitted history |

An unchanged source with a personal edit keeps that edit. A new extraction of identical bytes can
be marked as reprocessing in activity, never as a supplier change. When the source now agrees
with the correction, record convergence without removing the correction. Collapse repeated pending
updates into one comparison against the last accepted baseline. Retain the intermediate event
sequence while authorized. A new update invalidates any outstanding review token.

## Commit and failure rules

Capture the prior revision references before reconciliation. Write an idempotent review event or
durable outbox entry together with the completed item version, before advancing its checkpoint.
Use a unique key including occurrence, previous and new versions and transition sequence so a later
A → B → A → B is still observable. A replay of the same completion produces no extra event.
A failed extraction or incomplete retry advances neither baseline nor review state. Preserve ordered
[harvester commits](../../HARVESTERS.md), including checkpoints before a later run failure.

Apply `gone` only after a confirmed tombstone, a permitted clean sweep or a fully successful
document reconciliation. Partial listings and guarded sweeps never count. A delete requiring
forgetting purges old source text, provenance that would identify it and pending comparisons.
Only aggregate deletion counts may survive. A person's independently retained correction can
show “source removed” under the existing [document rules](../../roadmap/shipped/drop-in-documents.md).
No review action restores forgotten evidence.

## UI and API

In Sources and the overview, show counts by source and period, with pending decisions first.
A comparison drawer shows the previous source, latest source and the person's current value,
each with its date, provenance and availability. Show “previous text unavailable” when necessary.

- `GET /source-changes` supports source, state, pending flag, time range and cursor pagination.
  `GET /source-changes/{id}` returns a comparison with an opaque version token.
- `POST /source-changes/{id}/preview` accepts `keep`, `revise` or `flag` and returns the proposed
  effects without writes. Keep acknowledges this source version while retaining the correction.
  Revise requires explicit replacement text and uses the existing assertion revision checks.
  Flag opens [a conflict](2026-12-25-02-unresolved-conflicts-design.md) only when both revisions are eligible. Otherwise require manual review.
- `POST /source-changes/{id}/apply` requires the preview token bound to the action, inputs,
  baseline, source version and expected revision. Validate again under the writer lock. Apply the
  decision and baseline atomically. Return the original result on an identical retry, 409 on
  stale inputs and 404 for inaccessible items. No bulk acceptance or model-written overrides.
  A private correction remains private. No outside item gains instruction privileges.

## Acceptance

Replay a harvested thread append, reordering, correction, changed fragment, ambiguous match,
repeated retry, guarded sweep and deletion followed by reappearance. Simulate a crash before
and after the checkpoint, a source update between preview and apply, and a forgotten document.
Verify one decision per pending comparison, no lost personal edits and no disclosure after removal.
