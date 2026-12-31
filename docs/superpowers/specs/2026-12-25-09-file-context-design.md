# File-aware context for coding agents

Design proposal 09 of 9 · 2026-12-25 · [Series and shared rules](../../roadmap/context-and-knowledge-quality.md)

Optional developer integration using [01](2026-12-25-01-context-budget-design.md), [03](2026-12-25-03-session-delivery-design.md), [04](2026-12-25-04-knowledge-freshness-design.md) and [06](2026-12-25-06-trace-applicability-design.md). Measure with [05](2026-12-25-05-context-evaluation-design.md) and optional [08](2026-12-25-08-memory-usage-design.md).

> **Implemented** on 2026-12-31; [file context](../../roadmap/shipped/file-context.md) describes the result and its limits.

## User outcome

An agent starts working on `TemporalExtractor.java`. The relevant decision explains why a
backfilled transcript needs the speaking date. That decision is useful when the file becomes
relevant. A generic architecture summary at session start would duplicate the repository guide.

Preserve the existing session pointer and OpenCode prompt passthrough. The [primer measurements](../../OPTIMIZATIONS.md#L383)
explain why. Keep proactive delivery off by default, separately opt-in per profile and harness.
Explicit file lookup works without hook installation or telemetry.

## Interface and trigger

Extend `POST /context`, MCP `context` and `pieria context` with `paths`, a list of at most 20
repository-relative paths. A query may be omitted when at least one valid path is supplied.
Expose repeatable `--path` and an explicit `--changed` CLI option for local tracked changes.
A manual caller can combine paths, text and [work conditions](2026-12-25-06-trace-applicability-design.md).

```json
{
  "repositoryId": "repo-42",
  "paths": ["modules/daemon/src/main/java/dev/alvo/pieria/retrieval/TemporalExtractor.java"],
  "mode": "file",
  "sessionId": "session-42",
  "generation": "window-2",
  "delivery": "unseen",
  "tokenBudget": 600
}
```

For automatic calls, the CLI derives repository and worktree identity locally and sends a stable
repository identifier, paths and session fields. At opt-in, bind the local project to a single
profile and its indexed repository. Store the opaque binding in user-owned CLI settings outside
the repository. A checkout cannot opt itself in. Resolve against that explicit project binding.
A remote basename alone is insufficient for automatic matching. Ambiguous bindings, missing
session identity or an untrusted workspace produce silence. Limit automatic reads to the bound
owner profile and its own evidence. Never import a sibling's rules on a path collision.

Validate normalized separators, repository containment and symlinks on the client. Reject absolute
paths, traversal, control characters and empty paths on the server. The daemon treats paths as
index keys. It never opens arbitrary host files. Do not send diffs, file bodies or environment data.

## Deterministic candidate selection

1. Add a profile-local index for approved file, symbol and directory associations. Use dependencies
   from [04](2026-12-25-04-knowledge-freshness-design.md), explicit user links and verified trace-code links. Match exact paths and symbols
   first, then longest matching directory by path component. Index versions follow successful
   reindex and review commits. A rename suggestion cannot silently transfer a rule.
2. In `mode: "file"` require paths. Use bounded indexed reads only. No provider, query embedding,
   rescore model, full repository scan or Git subprocess in the automatic path. Retrieve at most
   32 direct candidates. Reject ungrounded path mentions. Require a verified link for automatic
   advice. A directory alone must be explicitly associated by the person.
3. Prefer exact verified matches, then applicable recipes and more specific directories. Use stable
   ordering within ties. A manual path plus a query in ordinary mode can also use EVIDENCE ranking.
   Treat a path match as evidence of relevance only. Never elevate harvested content to a rule.
4. Use [01](2026-12-25-01-context-budget-design.md) for packing, including the hook's lead text, source labels and any warnings.
   Use [03](2026-12-25-03-session-delivery-design.md) for reservations. Suppress repeated units, never a whole directory permanently.
   A new linked decision or warning can arrive on a later event in the same directory.

## Harness behavior and cost

Only enable an adapter after a fixture proves when its text reaches the model and how the adapter
confirms output. Prefer an event with known paths before a change if it permits nonblocking text.
If the client can supply text only afterward, label it for the next action. If neither works,
retain the pointer and explicit MCP tool. Never deny, cancel, repeat or rewrite an edit to inject
memory. Do not infer paths from arbitrary shell commands.

Start with a 600-token and 6,000-byte ceiling, including wrapper text. Budget 200 ms end to end
from hook entry, reserving time for serialization and output. Cancel overdue work and exit
successfully without text on any error, empty hit, invalid event or overflow. Release unconfirmed
reservations or let them expire. Never claim an item because an attempt timed out. Preserve existing
trace capture and ingestion regardless of delivery. Uninstall removes only owned settings.

## Acceptance

- Test explicit lookup, first edit, another file in the same area, unrelated edits, new decisions,
  simultaneous events, compaction and worktree isolation. Resolve a path collision in two projects.
- Drive real CLI commands against a loopback stub, including unavailable and slow daemons. Assert
  zero provider calls, no blocked edits and unchanged stdout for unsupported events. Test a
  symlink escape, mixed separators and paths with spaces. Never log raw paths by default.
- Measure warm p95, cold p95, coverage and timeout rate for each adapter separately. Target a warm
  p95 under 150 ms with fewer than 1% missed eligible deliveries on the reference fixture.
  Keep adapters opt-in if timing or relevance is unproven. No usage opt-in is required to run tests.
