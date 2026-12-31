# Developer features: code index, summaries and execution traces

- **Status:** shipped, June–August 2026 (phases 12, 13 and 14)
- **Supports:** the developer pack in [M0](../m0-direction-and-groundwork.md)
- **Roadmap:** [README](../README.md)

## Goal

A coding agent can ask what the code contains, what it is for, and which commands worked last time.

## Why

Conversations rarely describe the code itself, and they lose the most useful part of a session: which
command failed, why, and what fixed it.

## Decisions

**Code index**

- **Structure is stored apart from memories.** Files, symbols and edges have their own tables. Full
  source is never stored as a memory, and symbols are never embedded.
- **No model reads the code.** Tree-sitter parses it. Adding a language is adding a grammar and its
  queries.
- **Every edge says how sure it is:** `resolved` or `heuristic`. Resolved ones rank first.
- **Unchanged files cost nothing.** They are skipped by content hash, and a changed file is replaced in
  one transaction.

**Summaries**

- **Off by default,** because they put the big model in the indexing path.
- **Ordinary keyed facts,** so a changed file replaces its own summary. A hash of the code decides
  whether to write again.

**Traces**

- **Java writes the outcomes.** A trace already states the command, the exit code and the error, so an
  outcome is an `event` that needs no verification. The newest outcome of a command wins.
- **The model runs once per batch,** in order, only to turn a failure and its fix into a reusable
  `instruction`.
- **Secrets are removed first,** before storage, prompts and embeddings.
- **No new memory type and no model-facing tool.** Hooks send traces.

## What shipped

- **`pieria onboard --source-code`** and `POST /code`, for Java, Kotlin, Scala, JavaScript, TypeScript,
  SCSS, Python, Go, Rust, Ruby, PHP, C#, C, C++ and Swift. An unknown extension still gives file and
  module facts. `--reindex` rebuilds after the bundled grammars change.
- **Two recall channels,** symbol search and the code graph. Relations such as "A calls B" reach the
  answer as evidence of their own (`codeEvidence`).
- **Links to the knowledge graph** for modules, files, classes, endpoints, tests and commands, so code
  and conversations are found together.
- **Summaries** per module and for the whole repository, or per file too, with `--summarize`. A failed
  summary never affects indexing.
- **Trace capture** for Claude Code and Codex, through a local file that the turn-end hooks send on.
  Codex doesn't report the exit code of a shell command, so those outcomes stay `unknown`.
- **`GET /code/status`** with file, symbol and edge counts.

## Out of scope

- Plain CSS and indented Sass.
- Live editor navigation and refactoring recipes (roadmap
  [Parked and dropped](../README.md#parked-and-dropped)).

## Open work

Index freshness, precise edges, parallel summaries and OpenCode traces are in
[M0](../m0-direction-and-groundwork.md#carried-over-from-shipped-work). Designs
[06](../../superpowers/specs/2026-12-25-06-trace-applicability-design.md), shipped as
[trace remedies](trace-remedies.md), and
[09](../../superpowers/specs/2026-12-25-09-file-context-design.md), shipped as
[file context](file-context.md), build on this page.

## Built in

- [`code/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/code/),
  [`ingestion/trace/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/ingestion/trace/)
- [Embedded Tree-sitter libraries](../../../packaging/native/README.md)

## Design

- Traces: [spec](../../superpowers/specs/2026-08-26-execution-trace-memory-design.md),
  [plan](../../superpowers/plans/2026-08-29-execution-trace-memory.md)
