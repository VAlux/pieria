# Applicability of trace recipes

Design proposal 06 of 9 · 2026-12-25 · [Series and shared rules](../../roadmap/context-and-knowledge-quality.md)

Extends [execution traces](../../roadmap/shipped/developer-features.md), [01](2026-12-25-01-context-budget-design.md) and [04](2026-12-25-04-knowledge-freshness-design.md). Evaluated by [05](2026-12-25-05-context-evaluation-design.md).

> **Implemented** on 2026-12-30; [trace remedies](../../roadmap/shipped/trace-remedies.md) describes the result and where it differs.

## User outcome

A test failed in the daemon. A remedy for the same command and failure should appear before a
general build tip. A recipe learned from a different module or a dependency resolution failure
can be misleading. Show why the remedy applies and the redacted outcomes that support it.

## Scope and representation

Keep deterministic outcome events and existing `instruction` memories. Add an optional versioned
`applicability` object to the trace recipe's assertion payload. The following object illustrates
one verified match. IDs are illustrative.

```json
{
  "schema": 1,
  "commandSignature": "sig-42",
  "module": "modules/daemon",
  "stack": ["gradle", "java"],
  "failure": "test.failed",
  "role": "fix",
  "evidence": ["failed-event", "successful-event"]
}
```

Use the existing `CommandSignature` normalization. Module is a repository-relative identifier
verified against the index or a recognized build target. Stack is a sorted set of known tool or
language identifiers. Role is optional and comes only from explicit caller or user metadata.
A versioned Java classifier derives a small initial vocabulary from tool, status and redacted
diagnostics, including `test.failed`, `compile.failed` and `dependency.unresolved`. Unknown or
conflicting signals leave the field absent. Never store arbitrary error text as a match key.

## Learning and supersession

1. Keep redaction, relevance filtering, raw evidence persistence and deterministic outcomes in
   their current order. Preserve source speaking time and `trace:outcome:` keys. Call the small
   model once for recipe generation over the surviving ordered batch. Preserve existing verification.
2. Extend `TraceRecipeExtractor` to accept optional evidence positions. Java validates positions,
   command identity, chronology and module against the exact redacted batch. For a failure remedy
   require a matching failed observation followed by a successful retry. An unrelated later success
   proves nothing. Retain only verified associations. If the remedy is unsupported, omit it from
   contextual delivery. Ordinary verified recipes can retain their existing unscoped behavior.
3. Build `trace:recipe:<signature>:<scopeDigest>` for scoped recipes from canonical condition
   fields, excluding evidence IDs and prose. Two distinct failures may coexist. A corrected remedy
   with identical scope supersedes within that group, including on delayed spool replay. Keep the
   legacy command-only key for unscoped recipes. No bulk re-extraction or change to historical IDs.
4. Link verified supporting occurrences and optional build-file dependencies through [04](2026-12-25-04-knowledge-freshness-design.md).
   Never make a historical failure current to display provenance. A successful retry naturally
   replaces the current outcome. Keep that earlier failure as historical support subject to
   cutoffs and forgetting. Missing or forgotten required support disables automatic recommendation.

## Matching and presentation

Add optional `work` to `POST /context` with command signature, module, stack, role and failure.
The CLI derives only known values locally. A caller can supply narrower fields. Validate names,
lengths and relative paths. Never run a command to classify the request.

A stored condition must be satisfied by the request. Missing request fields fail constrained
matches. Every stored stack tag must be present. Require matching command and at least one
additional condition for a proactive remedy. Scope to the active developer profile. Prefer
more satisfied conditions, then the existing ranked order and stable ID. Select at most two
matching recipes, within the shared budget and after any required material. Never insert one
twice via lexical or graph hits. An incompatible scoped remedy cannot bypass filtering via
another channel. With no `work`, ordinary search and recall remain unchanged.

Render the matched conditions and evidence references with the advice. Disputed, stale or
insufficiently verified recipes remain inspectable through explicit lookup. They cannot trigger
automatic advice or command execution. No harvested record may become a trace recipe.

## Acceptance

- Same command with different failures, modules and roles yields only the matching remedy.
  A missing module cannot satisfy a module-specific rule. Verify canonical stack order and replay.
- Out-of-order, forged and redacted evidence references, model outage and malformed responses
  preserve all surviving outcomes. No new unredacted arguments enter payloads, logs or prompts.
- Test legacy keys, scoped correction, delayed batches, forgotten support and a changed build file.
  Add positive and near-miss pairs to [05](2026-12-25-05-context-evaluation-design.md). Any incompatible proactive remedy fails the suite.
