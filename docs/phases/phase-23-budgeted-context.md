# Phase 23 — Token-budgeted context

This implements [design 01](../superpowers/specs/2026-12-25-01-context-budget-design.md).
The existing recall endpoint, MCP defaults and session pointer retain their behavior.

## Web console

Choose **Recall → Context** or **Build agent context** in the command palette. The token budget
replaces the top-memory limit. The question, time controls and recent questions work as in Recall.
The preview shows the daemon's token count and tokenizer. **Copy context** preserves the exact text,
including warnings, source labels and handles.

The evidence panel lists owners, retrieval reasons, citations, piece costs and omissions.
**Open** shows a separate passage with its own count and copy action. **Previous** and **Next**
follow source order. When a passage needs more tokens, the console offers the required budget for
that expansion alone or links to the original memory above the cap. Ask again to refresh expired handles.

## Using the API

Send a JSON request to `POST /v1/profiles/{name}/context`.

```json
{
  "query": "Why does curation stop early?",
  "tokenBudget": 800,
  "excludeSources": ["demo-feed"]
}
```

The query must contain text. Optional `asOf`, `knownAsOf`, `includeSources` and `excludeSources`
follow recall. The CLI equivalents are `--as-of`, `--known-as-of`, `--source` and `--exclude-source`.
Invalid timestamps, source IDs or budgets return 400. Both routes default to 1,500 tokens and
accept integers from 1 through 16,384.

The response has `text`, `tokens`, `tokenizer`, `tokenBudget`, `temporal`, `pieces`, `omissions` and
`omissionsTruncated`. The budget covers the rendered text, including handles, citations,
headings and notices. The JSON envelope is extra. Piece costs are measured separately and
may not sum to the final count. Empty results have empty text and zero tokens.

Send a piece or omission handle from that response to
`POST /v1/profiles/{name}/context/expand` with the original requesting profile.

```json
{"handle": "123456789012345678901234567890", "tokenBudget": 3000}
```

Treat the handle as an opaque string. The example is illustrative. An expansion opens one
whole piece. Its previous and next handles follow source order and appear in the text and
omission metadata. Expansion inherits the original filters and temporal snapshot.

| HTTP status | Meaning |
|---|---|
| 404 | Unknown handle, wrong profile, inaccessible owner or withdrawn evidence |
| 410 | Known expired handle |
| 422 | Required text cannot fit. Retry with `minimumBudget`. Above the cap, `original` points to the memory detail route. |

## Retrieval and storage

- Use EVIDENCE ranking, channel caps and cluster coverage with at most 100 ranked candidates.
  Query embedding is best effort. There is no chat call. Exclude raw harvested messages before
  fusion. Replace similarity collapse on this path with exact normalized comparison of pieces
  sharing owner, revision set, source and citation. The ordinary recall pipeline is unchanged.
- Keep memories up to 160 tokens intact. For longer Markdown, prefer relevant paragraphs within
  each ranked memory. Preserve headings, fences, tables and recognized qualifications. Footnote
  references keep the whole memory together. This is a heuristic, so open adjacent pieces for
  context when a qualification spans paragraphs.
- JTokkit 1.1.0 provides the offline `o200k_base` vocabulary. Count ordinary text, including
  strings resembling special tokens. Skip an oversized unit, try later ones and account for
  the omission footer. Metadata lists at most 50 omissions. The text lists handles as space allows.
- The daemon keeps up to 8,192 handle references for 15 minutes. The cache holds identifiers,
  constraints and snapshot information. Expansion verifies the original owner still belongs
  to the subtree, checks selected revisions and source eligibility, and respects forgetting.
  An ordinary correction leaves the historical snapshot available. A deleted memory disappears
  at every cutoff. Audit records exchange metadata only. Both calls count as activity for Sleep.

## Verification

`ContextRendererTests` covers fixed reference counts, packing and Markdown boundaries.
`ContextApiTests` exercises SQLite, time, scope and source constraints with unavailable embeddings.
`GatewayDaemonSmokeTests`, `MemoryToolsTests` and `ContextCommandTests` cover the transport surfaces.
`ContextResult.test.tsx` covers the console controls, clipboard, evidence and expansion flow.
The wider comparative benchmark belongs to design 05.
