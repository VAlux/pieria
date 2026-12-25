# Token-budgeted context and progressive disclosure

Design 01 of 9 · 2026-12-25 · [Series and shared rules](../../roadmap/context-and-knowledge-quality.md)

**Implemented** on 2026-12-25 in [Phase 23](../../phases/phase-23-budgeted-context.md).
References to later designs describe extension points for those phases.

Builds on [retrieval](../../phases/phase-3-full-retrieval-pipeline.md) and [reranking](../../phases/phase-9-retrieval-reranking-stage.md).

## User outcome

A coding agent with 1,500 tokens left needs the wiki curation rules and their reasons. A count of
ten memories gives no bound on the text it receives. The agent should get a usable answer, know
what was omitted and be able to open one detail. A person asking about a contract gets the same
guarantees, including document citations.

## Contract

Add `POST /context`, MCP `context` and `pieria context`. Leave `/recall`, its `limit` and existing
tool defaults alone. The first release uses the EVIDENCE pipeline, including best-effort query
embedding and deterministic rescoring. It makes no chat call. The request below is valid in v1.

```json
{
  "query": "Why does wiki curation stop early?",
  "tokenBudget": 1500,
  "excludeSources": ["demo-feed"]
}
```

Require a nonblank query and a positive integer budget up to 16,384, default 1,500. Accept recall's
`asOf`, `knownAsOf`, `includeSources` and `excludeSources` unchanged. Reject invalid input with 400.
[06](2026-12-25-06-trace-applicability-design.md) and [09](2026-12-25-09-file-context-design.md) later add structured hints and path-only requests.

Return `text`, `tokens`, `tokenBudget`, `tokenizer`, `temporal`, `pieces`, `omissions` and
`omissionsTruncated`. Pieces carry handle, owner, reason, citation and token count. Omission
records carry a handle, cost and reason such as `budget` or `duplicate`. Report only candidates
examined. Cap the structured omission list at 50. Never repeat full memory payloads in metadata.

MCP returns just the rendered text, including a short omission line and expansion handles.
The CLI prints that text by default and exposes the full envelope with `--json`. For example,
the agent might receive the following text. The last line lets it recover the omitted reason
without issuing a broader search.

```text
[own · cA7] A wake request stops curation before the next batch.
[own · dF2] Writing can proceed with the decisions already saved.
1 more · Why stop between batches? · memory_get("nX4")
```

Charge the complete rendered text, including whitespace, labels, notices and handles. Transport framing
and optional REST metadata are outside the budget. Bundle a pinned offline `o200k_base` tokenizer
and version its fixtures. The bound is exact for this encoding. Other models may tokenize differently.

## Selection and expansion

1. Reuse the ranked candidates before the final recall limit, with the existing channel caps and
   at most 100 ranked items. Preserve list order. Never sort by RRF score. Reuse existing cluster
   selection and temporal eligibility. Do not include raw messages or debug logs.
2. Keep short memories intact. Split long text at Markdown sections and paragraphs. Keep tables,
   fenced blocks and qualifying sentences with their claims. If a unit cannot be split safely,
   leave it available through expansion. Prefer query-matching units within a memory, then source
   order. Show a partial marker. Never cut off a negation, citation or condition to make text fit.
3. Deduplicate identical normalized text only when provenance, validity and qualifications agree.
   Preserve differing owners and contradictory versions. Treat each unit plus its source label,
   citation, [conflict notices](2026-12-25-02-unresolved-conflicts-design.md) and [freshness warnings](2026-12-25-04-knowledge-freshness-design.md) as indivisible.
4. Reserve required notices about snapshot limitations. In v1 no stored instructions are mandatory.
   If a later caller supplies user-approved required items, reserve them with their notices first.
   On overflow return 422 `budget_too_small` with the measured `minimumBudget` and no partial text.
5. Try each optional unit. Skip oversized units and continue. Include a compact count of omitted
   units and as many expansion handles as fit, best first. Reserve the shortest applicable footer
   before selection. Recount the final render as one string, since token counts do not add exactly.
   If necessary drop the lowest priority optional unit and recompute. A no-match response has
   empty text and zero tokens. If only the required footer cannot fit, use the same 422 error.

`POST /context/expand` and MCP `memory_get` take an opaque handle and an optional budget. A handle
identifies one unit, its selected revisions, original scope, filters and snapshot. Keep the lookup
in the daemon for 15 minutes with a bounded cache. Store references only. Reuse the original
snapshot and intersect with current access. Return 404 for hidden or unknown handles, 410 for
expired handles when known. Expansion bypasses [session suppression](2026-12-25-03-session-delivery-design.md), preserves all warnings
and returns the selected unit plus a continuation for adjacent units. An oversized indivisible
unit returns its minimum budget. Above the public cap, point to the authorized original instead.

## Web console follow-up · implemented

Offer **Context** alongside the three Recall modes, reachable from the command palette. Keep the
time controls and replace the top-memory limit with the token budget. Show the measured text,
usage, tokenizer, selected evidence, owners, citations and omissions. Opening a piece or moving
to an adjacent passage uses the original requesting profile and a separate preview.

## Acceptance

- Recount CLI and MCP text independently for English, Ukrainian, emoji, long URLs and Markdown.
  Test exact fit and one token below. Every successful response respects its declared budget.
- A late paragraph can beat a long introduction. An oversized first result leaves room for two
  shorter results. A required warning cannot be removed to fit its claim.
- Expand during a concurrent revision, profile move, source exclusion and forget. Never substitute
  a newer revision or leak a hidden source. Losing the embedding provider still permits lexical hits.
- **Copy context** copies the daemon's exact `text`. Expanding a piece or retrying at its minimum
  budget leaves the original preview, count and clipboard action intact.
- Compare against the same frozen ranking at 1,500 and 4,000 tokens in [05](2026-12-25-05-context-evaluation-design.md).
