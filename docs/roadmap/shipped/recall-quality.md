# Recall quality: reranking and token-budgeted context

- **Status:** shipped, September 2026 (phase 9) and December 2026 (phase 23)
- **Supports:** [M7 Pieria agents](../m7-pieria-agents.md),
  [context and knowledge quality](../context-and-knowledge-quality.md)
- **Roadmap:** [README](../README.md)

## Goal

Put the most useful evidence first, and let a caller with little room ask for only what fits.

## Why

Fusion finds the right memories but doesn't always put them on top. And an agent near the end of its
context window needs evidence measured in tokens, not in a number of memories.

## Decisions

**Reranking**

- **Labels, not scores.** The small model answers `essential`, `related` or `irrelevant`. A local
  4–8B model clusters numeric scores too tightly to order anything. Inside a label, the incoming order
  is kept.
- **It can't fail a recall.** A model failure, a timeout, misaligned labels, or everything labelled
  irrelevant all return the incoming order.
- **The `EVIDENCE` tier never calls the chat model.** It gets only the deterministic cosine re-score.

**Budgeted context**

- **A separate call.** Recall, the MCP defaults and the session pointer behave as before.
- **No chat model.** Ranking is `EVIDENCE` ranking over at most 100 candidates.
- **The budget covers the whole rendered text:** handles, citations, headings and notices. The JSON
  around it is extra, and piece costs may not add up to the total.
- **An omission is stated, not hidden.** What didn't fit is counted and can be opened by handle.
- **A disputed claim carries its [conflict notice](unresolved-conflicts.md),** or it is left out. The same goes
  for a claim whose [support changed](knowledge-freshness.md).
- **A change is measured first,** with the [context suite](context-evaluation.md).
- **Each call stands alone** unless the caller asks for [only unseen evidence](session-delivery.md).

## What shipped

- **Rerank stage** between near-duplicate collapse and the recall limit, with six `rerank*` settings.
- **`POST /context`** takes a query, a `tokenBudget` (default 1,500; 1 to 16,384) and recall's time and
  source filters. It returns the text, its token count and tokenizer, pieces and omissions.
- **`POST /context/expand`** opens one whole piece by handle, with the original filters and time
  snapshot. Previous and next handles follow source order.

  | Status | Meaning |
  |---|---|
  | 400 | Invalid timestamp, source id or budget |
  | 404 | Unknown handle, wrong profile, inaccessible owner or withdrawn evidence |
  | 410 | Known expired handle |
  | 422 | Required text can't fit: retry with `minimumBudget`. Above the cap, `original` points to the memory |

- **Selection.** Memories up to 160 tokens stay whole. Longer Markdown gives its most relevant
  paragraphs, keeping headings, code fences, tables and recognized qualifications. This is a
  heuristic: open the neighbouring pieces when a qualification spans paragraphs.
- **Deduplication** on this path compares normalized text exactly, for pieces that share owner,
  revisions, source and citation. Raw harvested messages are left out before fusion.
- **Counting** uses JTokkit's offline `o200k_base` vocabulary. Metadata lists at most 50 omissions.
- **Handles** last 15 minutes, up to 8,192 of them, and hold identifiers rather than text. Opening one
  rechecks ownership, source switches and forgetting. A correction leaves the snapshot readable; a
  forgotten memory is gone at every cutoff.
- **Surfaces:** MCP `context` and `memory_get`, `pieria context`, and **Recall → Context** in the
  console with a preview, exact copy and per-piece costs.

Both calls count as activity, so [sleep](sleep.md) waits for them.

## Open work

- Designs 07–09 of the [context series](../context-and-knowledge-quality.md).
- Measuring the reranker, in the roadmap's
  [quality section](../README.md#cross-cutting-quality-and-evaluation).

## Built in

- [`retrieval/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/retrieval/)

## Design

- Reranking: [spec](../../superpowers/specs/2026-09-02-retrieval-reranking-design.md),
  [plan](../../superpowers/plans/2026-09-02-retrieval-reranking-stage.md)
- Context: [design 01](../../superpowers/specs/2026-12-25-01-context-budget-design.md)
