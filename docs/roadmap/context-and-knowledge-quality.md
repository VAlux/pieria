# Context and knowledge quality

The priority order was agreed on 2026-12-25. All nine designs have shipped, in
[recall quality](shipped/recall-quality.md), [unresolved conflicts](shipped/unresolved-conflicts.md),
[session delivery](shipped/session-delivery.md), [knowledge freshness](shipped/knowledge-freshness.md),
[context quality evaluation](shipped/context-evaluation.md), [trace remedies](shipped/trace-remedies.md),
[source change review](shipped/source-change-review.md), [memory usage](shipped/memory-usage.md) and
[file context](shipped/file-context.md).
Follow-up 03a is on hold, because a first measurement didn't show a clear saving
and real usage hasn't been measured yet.

The first three designs address a single question. When an agent has little space left, can it
get the evidence it needs, see the qualifications that matter and avoid reading the same text twice?
The remaining designs cover change over time, measurement and project workflows. They support
[M3](m3-space-overview.md), [M5](m5-personal-connectors.md) and [M7](m7-pieria-agents.md).
The [developer pack](m0-direction-and-groundwork.md) owns the trace and file integrations.

## Reading and implementation order

| Priority | Design | What changes for the user | Builds on in this series |
|---|---|---|---|
| 1 | [Token-budgeted context and progressive disclosure](../superpowers/specs/2026-12-25-01-context-budget-design.md) · **Implemented** | A caller can ask for the facts that fit and open the rest on demand. | Existing recall |
| 2 | [Unresolved contradictions](../superpowers/specs/2026-12-25-02-unresolved-conflicts-design.md) · **Implemented** | People can see and explain a disagreement without changing either claim. | 1 for rendering |
| 3 | [Incremental context delivery](../superpowers/specs/2026-12-25-03-session-delivery-design.md) · **Implemented** | A session receives changed evidence without paying for repeated text. | 1, 2 |
| 3a | [Session delivery for MCP agents](../superpowers/specs/2026-12-26-03a-mcp-session-delivery-design.md) · On hold | An agent that calls the MCP tool gets the same benefit, starting with Claude Code. | 1, 3 |
| 4 | [Knowledge freshness and dependencies](../superpowers/specs/2026-12-25-04-knowledge-freshness-design.md) · **Implemented** | People can identify decisions whose supporting material changed. | 1, 2 for rendering |
| 5 | [Context quality evaluation](../superpowers/specs/2026-12-25-05-context-evaluation-design.md) · **Implemented** | We can compare what an agent actually received at equal cost. | 1–4 |
| 6 | [Applicability of trace recipes](../superpowers/specs/2026-12-25-06-trace-applicability-design.md) · **Implemented** | A known failure brings up the remedy that fits the current work. | 1, 4, 5 |
| 7 | [Reviewing changes from sources](../superpowers/specs/2026-12-25-07-source-change-review-design.md) · **Implemented** | A person can reconcile changed evidence with their own corrections. | 2, 4 |
| 8 | [Memory usage and effectiveness](../superpowers/specs/2026-12-25-08-memory-usage-design.md) · **Implemented** | We can distinguish delivery, inspection, citation and reported use. | 1, 3, 5 |
| 9 | [File-aware context for coding agents](../superpowers/specs/2026-12-25-09-file-context-design.md) · **Implemented** | Agents can receive relevant decisions as the files in scope become known. | 1, 3–6, 8 for measurement |

Priority is the review order. It does not require enabling every integration. For example, a
document-only installation can use change review with traces and hooks disabled. Each design
defines its first release. The next step after design approval is a plan in
[`docs/superpowers/plans`](../superpowers/plans/) and a page in [`shipped/`](shipped/) when the work lands.

## Rules shared by all nine designs

- New routes in these designs are relative to `/v1/profiles/{name}` unless specified otherwise. Use shared DTOs,
  the daemon HTTP boundary and the existing error envelope. SQLite writes and migrations belong to
  the daemon. Allocate migration numbers when implementing. CLI, gateway and hooks never open its DB.
- Use one [temporal snapshot](shipped/bi-temporal-truth.md) per read. Context
  follows recall's [profile scope](shipped/space-tree.md). Resolve the subtree
  once, label owners and use the requesting profile's settings. Every write and management list is
  local to its named profile. An aggregate view links to the owning profile for actions.
- Apply visibility before selection, counts, notices, expansion and diagnostics. Respect source
  filters, every contributor to derived content, synthesis switches where applicable and forgetting
  at every cutoff. Never reveal a filtered counterpart through a title, count, reason or handle.
  Forgetting cannot make an older competing fact current. Recheck visibility before returning cached data.
- Only a person's explicit action can mark a rule mandatory for delivery. Outside content
  remains labelled evidence. It cannot become a directive through summarization,
  a conflict explanation or a tool call embedded in text. Preserve the existing local-first model policy.
- Additive features start disabled or require an explicit request. Keep existing prompts and ranking
  byte-for-byte stable on unaffected paths. New persistent state belongs to the owning profile,
  cascades on profile deletion and has an explicit retention policy. Keep transient delivery state
  and usage telemetry out of evidence, embeddings, model prompts and exports.
- For each implementation, add focused `*Tests` with fake model providers, deterministic fixtures
  and real storage where transactions matter. Run `./gradlew test` and relevant console tests.
  Freeze examples as each feature lands. [05](../superpowers/specs/2026-12-25-05-context-evaluation-design.md) collects them into one comparable suite;
  a change to budgeted context adds its cases there and is measured against the frozen result.
