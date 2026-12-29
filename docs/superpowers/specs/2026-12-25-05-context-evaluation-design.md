# Context quality evaluation

Design proposal 05 of 9 · 2026-12-25 · [Series and shared rules](../../roadmap/context-and-knowledge-quality.md)

Measures [01](2026-12-25-01-context-budget-design.md), [02](2026-12-25-02-unresolved-conflicts-design.md), [03](2026-12-25-03-session-delivery-design.md) and [04](2026-12-25-04-knowledge-freshness-design.md) alongside the [existing evaluation harness](../../../modules/eval/README.md).

> **Implemented** on 2026-12-29; [context quality evaluation](../../roadmap/shipped/context-evaluation.md) describes the result.

## Decision this suite supports

Before changing retrieval or enabling automatic delivery, we need to know whether the same
budget buys more usable facts. A hit buried in omitted text is a miss. A correct date without
its required dispute warning is unsafe. A session that says nothing has perfect repeat cost
and may be useless. Report coverage and cost together.

## Corpus and baseline

Add a versioned synthetic corpus under `modules/eval/src/test/resources/context` with a reusable
reader for the benchmark task. Start with at least 40 scenarios across code decisions, documents,
personal schedules, competing sources and multi-turn sessions. Include long answers near the end
of sections, similar names across profiles, negative queries, future overrides, source filters,
forgetting, non-English text and a changed warning. Give every category a development and held-out
case. Keep related paraphrases, documents and sessions in the same partition.

A scenario contains seed operations, fixed instants and ordering, query sequence, expected owner
and revision aliases, required facts with acceptable verbatim spans, forbidden spans, required
notices and expected no-match or error outcomes. Resolve aliases to actual IDs after seeding.
For example, one step after seeding a contract and a conflicting email could contain

```json
{
  "query": "When does the contract expire?",
  "required": [{"revision": "signed-v1", "spans": ["expires April 30"]}],
  "notices": [{"kind": "conflict", "sides": ["signed-v1", "email-v1"]}],
  "forbidden": ["private-child-marker"]
}
```

Freeze the split, expected spans, tokenizer version, settings, candidate order and fixture digest
before tuning. Keep two comparisons.

1. **Packing alone.** Replay identical ranked evidence through a simple whole-memory prefix
   baseline and the proposed selector. Both pay for the same labels and required warnings.
   The baseline stops at the first overflow. Report the cost of today's unbounded response separately.
2. **End to end.** Boot the real daemon with an isolated database and fake deterministic providers.
   Drive public HTTP routes, including revisions and delivery acknowledgements. Exercise the actual
   MCP renderer in gateway contract tests. Keep provider-backed experiments optional and clearly
   labelled. Never upload a private profile or check personal examples into the corpus.

## Measurements

Run every eligible case at 1,500 and 4,000 tokens. Include boundary cases at the exact minimum.
Normalize line endings and whitespace only. Match the rendered content of the correct revision,
excluding headings, addresses, omitted text and debug fields. Count each fact once.

| Metric | Calculation |
|---|---|
| Fact recall at budget | Distinct required facts delivered divided by required facts |
| Qualified recall | Same numerator restricted to facts carrying all required qualifications |
| Conflict coverage | Delivered disputed claims with all visible notices divided by delivered disputed claims |
| Freshness coverage | Delivered affected claims with correct review state divided by delivered affected claims |
| Repeat cost | Tokens of unchanged, previously acknowledged optional units divided by rendered tokens in later turns |
| Session coverage | Distinct required facts received by their due turn over all facts due in a generation |
| Exposure errors | Count forbidden evidence anywhere in text, metadata, handles, diagnostics or expansion |
| Latency | p50 and p95 from request to rendered response, separated by cold and warm runs |

Report numerators and denominators. Empty denominators are `n/a`. Score no-match and expected error
cases separately. Record token totals, timeout rate and per-case losses. For [08](2026-12-25-08-memory-usage-design.md), reported
use is a separate observational measure. The synthetic score cannot establish real-world usefulness.

## Execution and acceptance

Propose `./gradlew :eval:contextEval --args="--split=dev --budgets=1500,4000"`. Emit versioned
JSON plus self-contained HTML with before/after fragments, lost facts and reason codes. Include
commit, fixture hash, configuration and timing environment. Keep existing LoCoMo jobs unchanged.

- CI runs the deterministic fixtures with no network. Fail on one overflow, forbidden exposure,
  missing required notice, wrong temporal revision or incorrect expected error. A blank response
  cannot pass a positive fixture. Test the scorer with deliberately broken output.
- For promotion, require no aggregate qualified recall loss at either budget against the frozen
  incumbent and inspect every per-case loss. Require an actual gain on the targeted difficult
  cases or a measured cost reduction with coverage preserved. Run the held-out partition after
  freezing parameters. Version and justify baseline changes in review.
- Run latency separately on a documented machine with at least 100 timed requests per condition.
  Record cold starts and omitted timeouts explicitly. Do not gate CI on workstation timings.
