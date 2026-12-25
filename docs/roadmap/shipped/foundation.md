# Foundation: daemon, pipelines, agents and packaging

- **Status:** shipped, May 2026 (phases 1–5)
- **Supports:** everything else
- **Roadmap:** [README](../README.md)

## Goal

One local daemon that turns conversations into memories, answers questions from them, and serves
every coding agent on the machine from the same store.

## Why

Agents forget everything between sessions, and each tool forgets separately. A single store behind
one REST API fixes both, and it leaves one place to improve extraction, ranking and answers.

## Decisions

- **One daemon, one writer.** Only the daemon opens the SQLite store. Agents connect through a thin
  MCP gateway that holds no business logic, so every agent behaves the same.
- **One storage interface.** Ingestion and retrieval are written against `MemoryStore`, so another
  backend can replace SQLite without changing them.
- **Content-addressed ids.** Ingesting the same transcript twice changes nothing.
- **Unsupported memories are dropped, not guessed at.** Extraction is checked against the source.
- **Dates are worked out in Java.** The model never does date arithmetic.
- **`ingest` is not a model-facing tool.** Lifecycle hooks send transcripts; the model gets recall
  and explicit memory operations.
- **Nothing leaves the machine by default,** including telemetry.

## What shipped

- **Ingestion:** transcript normalization, overlapping chunks, parallel extraction, verification,
  classification, topic keys, supersession, and a transactional outbox that embeds in the background.
  `task` memories are not embedded.
- **Retrieval:** query analysis, then five parallel channels fused by weighted Reciprocal Rank Fusion:
  memory full text, exact topic key, raw messages, direct vector and HyDE vector. Synthesis receives
  dates already computed. A failed optional channel never fails a recall. Later work added
  [graph](graph-and-clusters.md) and [code](developer-features.md) channels.
- **Agents:** MCP tools, session hooks for Claude Code, Codex and OpenCode, and a profile name
  derived the same way everywhere: explicit setting, then git remote, then directory name.
- **Operations:** health and status, local latency and token logs, native builds, first-run setup and
  background services. `pieria setup` now runs the daemon in a Docker stack that the CLI manages
  ([design](../../superpowers/specs/2026-12-16-cli-managed-docker-design.md)).
- **Evaluation:** the [LoCoMo harness](../../../modules/eval/README.md) and its
  [baseline protocol](../../eval/BASELINE.md).

## What changed since

- The first model settings were replaced by [model slots](models.md).
- `superseded` flags no longer decide what is visible. [Bi-temporal truth](bi-temporal-truth.md) does.

## Open work

Ranking weights and a second benchmark are in the roadmap's
[quality section](../README.md#cross-cutting-quality-and-evaluation).

## Built in

- [`ingestion/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/ingestion/),
  [`retrieval/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/retrieval/),
  [`storage/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/storage/)
- [`modules/gateway/`](../../../modules/gateway/), [`modules/cli/`](../../../modules/cli/),
  [`modules/eval/`](../../../modules/eval/)
