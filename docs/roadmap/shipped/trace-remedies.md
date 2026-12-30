# Trace remedies

- **Status:** shipped, December 2026
- **Supports:** the developer pack in [M0](../m0-direction-and-groundwork.md) and [context and knowledge quality](../context-and-knowledge-quality.md)
- **Roadmap:** [README](../README.md)

## Goal

When a known failure happens again, the fix that worked for that failure comes first, with the reason it applies.

## Why

The same command fails for different reasons. Advice learned from another module, or from a download that failed,
misleads someone whose test failed.

## Decisions

- **The model points, Java proves.** A recipe may cite two calls of the batch it was read from. It is a remedy only when
  the first failed, the second is a later success, and both are the recipe's own command with the same module and tools.
- **An unproven remedy is kept but never recommended.** Search and recall still find it.
- **Conditions come from a fixed vocabulary:** command signature, module, build tools, failure class and a role the caller
  declared. Error text is never a key. A failure that fits no class, or two, has none.
- **Only a known failure earns automatic advice,** because a remedy answers a failure.
- **Every stored condition must be met.** A field missing from the request counts as a miss.
- **Conditions are part of the key and the id.** Remedies for two failures coexist, even with the same words, and a
  correction replaces only its own. Near-duplicate replacement and conflict detection leave remedies alone.
- **Support is checked on each read.** Both outcomes must exist, be uncorrected and be known at the snapshot. A failure
  that a later success replaced still counts, as history.
- **A disputed remedy, or one whose dependency changed, waits for a person.**
- **Nothing links itself.** Design 06 asked for automatic freshness links, but only a person makes
  [those](knowledge-freshness.md). A person can link a remedy to a build file.

## What shipped

- **`work` on `POST /context`:** `commandSignature`, `module`, `stack`, `failure` and `role`. At most two remedies lead the
  answer, within the budget, each with a line that names the matched conditions and the two outcomes. Any other remedy is
  left out, whichever channel found it. Without `work` nothing changes.
- **`pieria context --command "./gradlew :daemon:test" --failure test.failed`:** reads the signature, the module and the
  tools from the command, which it never runs. `--module`, `--stack` and `--role` add to that.
- **MCP `context`** takes the same as `command`, `failure`, `module`, `stack` and `role`. The command stays in the gateway,
  which sends only its signature.
- **Failure classes:** `test.failed`, `compile.failed` and `dependency.unresolved`.
- **`role` on a trace,** for callers that declare one.
- **The recipe model call.** Until now no provider implemented it, so no recipe was ever learned outside tests.
- **Shell commands from hooks are unwrapped.** Hooks send the tool input as JSON, which gave each run of a command
  its own signature.
- **Eight scenarios in the [context suite](context-evaluation.md),** with near misses. An incompatible remedy fails the run.

## Open work

- No hook asks for a remedy by itself. The agent has to call `context`.
- A failure and its fix must arrive in one batch. A fix in a later batch teaches nothing.
- A batch without a failure rarely reaches the model: its commands are recorded before the check for new ones.
- Gradle task paths and Maven's `-pl` are the only module names read from a command.

## Built in

- [`ingestion/trace/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/ingestion/trace/) (`TraceRemedies`, `FailureClassifier`),
  [`TraceApplicability`](../../../modules/daemon/src/main/java/dev/alvo/pieria/domain/trace/TraceApplicability.java),
  [`ContextService`](../../../modules/daemon/src/main/java/dev/alvo/pieria/retrieval/ContextService.java)

## Design

- [Design 06](../../superpowers/specs/2026-12-25-06-trace-applicability-design.md)
