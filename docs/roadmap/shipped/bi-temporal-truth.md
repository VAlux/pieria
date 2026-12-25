# Bi-temporal truth

- **Status:** shipped, September 2026 (phase 10)
- **Supports:** [M1 Now](../m1-now.md), [M3 Space overview](../m3-space-overview.md), and everything that
  reads memories
- **Roadmap:** [README](../README.md)

## Goal

Answer two different questions about any fact: *what was true at a given time*, and *what did Pieria
believe at a given time*.

## Why

Facts change, and people learn about changes late. A single "superseded" flag can't say that Alice
owned a service until March, that Bob covered one month, or that Pieria only heard about it in May.

## Decisions

- **Three layers.** A content-addressed memory, the assertions that state it (one per source
  occurrence), and the validity segments worked out from them. Assertion revisions never change.
- **Two time axes,** world time and recorded time, both start-inclusive and end-exclusive.
- **The latest effective start wins** an overlap, then speaking time, then stable source order. Where
  speaking times are missing, transaction order decides.
- **A temporary change gives way again.** Alice from January, plus Bob for March only, resolves to
  Alice, Bob, then Alice.
- **`superseded` and `supersedes` are history, not visibility.** Every channel and graph hop uses the
  shared temporal predicate.
- **Forgetting is separate.** It hides content at every cutoff and never brings a competing fact back.
- **Uncertain conflicts keep both sides.** An automatic change needs one clear target, the same
  subject and property, and grounded quotes from both.
- **Ordinary events and tasks only accumulate.** Facts, instructions and trace outcomes resolve in
  groups.

## What shipped

- **Recall** takes `asOf` and `knownAsOf`, each defaulting to now. Future world time is allowed; a
  future knowledge cutoff is refused. Dates in the question itself never pick a snapshot.
- **One watermark per recall,** taken before the channels run, so they all see the same store.
- **Remember** takes `validFrom`, `validTo` and `checkConflicts`.
- **Revisions.** `POST /memories/{id}/revisions` corrects or ends an assertion and needs the current
  revision id. A stale one gets a 409, so of two concurrent corrections one wins. `GET` on the same
  path returns the history.
- **Late information fills its own period,** and a future change leaves today's fact visible until it
  starts.
- **Effective dates** come from a phrase the model quotes and Java verifies and resolves. "Sometime in
  May" never becomes 1 May.
- **Conflict checks** run by default when a conversation is ingested, within three seconds. Direct
  `remember` opts in. Memories from code stay out.
- **Historical and scheduled memories keep their embeddings.** Vector search filters what is eligible
  before it ranks.
- **Historical recalls skip the symbol and code-graph channels,** which have no history, and say so.
- **Surfaces:** MCP `revise` and `revisions`; CLI `--as-of`, `--known-as-of`, `--valid-from`,
  `--valid-to`, `profile revise` and `profile revisions`; revision history in exports.

In a scalar-vector fixture on 12 September 2026 (four dimensions, model time excluded), a historical
query over 50,000 memories took 71 ms against 64 ms for a current one. That shows how the filter
scales; it isn't an end-to-end benchmark.

## Out of scope

- Databases from before this model. They must be recreated, because their history can't be inferred.

## Open work

- [Unresolved contradictions](../../superpowers/specs/2026-12-25-02-unresolved-conflicts-design.md) and
  [freshness](../../superpowers/specs/2026-12-25-04-knowledge-freshness-design.md), in the
  [context series](../context-and-knowledge-quality.md).

## Built in

- [`domain/temporal/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/domain/temporal/),
  [`storage/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/storage/)
