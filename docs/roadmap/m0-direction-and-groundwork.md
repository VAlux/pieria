# M0 — Direction and groundwork

- **Status:** proposed; not yet confirmed by the owner
- **Depends on:** nothing
- **Unblocks:** [M6 Install for everyone](m6-install-for-everyone.md). The console navigation it
  sets up gives [M1](m1-now.md) and [M3](m3-space-overview.md) their places.
- **Roadmap:** [README](README.md)

## Goal

The repository, its docs and the console all say what Pieria now is. Developer-only features stop
getting in a non-developer's way. Nothing is removed.

## Why

Today every entry point speaks to developers:

- The README opens with "a local-first, persistent memory layer for AI agents".
- `AGENTS.md` describes a store for coding tools. It also points to `docs/SPEC.md` and
  `docs/PLAN.md`, which no longer exist.
- The console is an operator panel: memory mix, activity, tasks, inference tiers and ranking
  weights.

A non-developer would leave before reaching the parts that would help them.

## Scope

- **Positioning.** Rewrite the opening of [`README.md`](../../README.md) ("Why Pieria",
  "Features") and "What this project is" in [`AGENTS.md`](../../AGENTS.md) for the new purpose.
  Replace `AGENTS.md`'s references to the missing `docs/SPEC.md` and `docs/PLAN.md` with this
  roadmap.
- **Plain language in the console, display only.** Profile → *space*; `instruction` → *preference*.
  API paths, DTO fields and CLI flags keep their names, so no client breaks.
- **Console navigation.** Group the sidebar
  ([`Sidebar.tsx`](../../console/src/features/shell/Sidebar.tsx),
  [`routes.tsx`](../../console/src/routes.tsx)):
  - **Now** ([M1](m1-now.md));
  - **Library**: wiki and space overview ([M3](m3-space-overview.md));
  - **Search**: today's Recall page, which is search, not chat;
  - **Sources** and **Add** ([M2](m2-drop-in-ingestion.md));
  - **Advanced**: Memories, Activity, Tasks, Graph, Config.
- **A developer pack switch.** One setting turns developer surfaces on or off:
  - **What it covers:**
    - code intelligence and execution traces
      ([developer features](shipped/developer-features.md));
    - `pieria harness install`;
    - code evidence in recall.
  - **When it's off:** the console hides them, and onboarding no longer offers `--source-code`. The
    daemon keeps the code and the data.
  - **Default:** on for existing installs, and off in the installer for everyone
    ([M6](m6-install-for-everyone.md)).
- **Advanced settings.** Inference tiers, fusion weights and rerank knobs
  ([`GlobalConfigPage.tsx`](../../console/src/features/config/GlobalConfigPage.tsx),
  [`ProfileConfigPage.tsx`](../../console/src/features/config/ProfileConfigPage.tsx)) move behind
  an "Advanced" section.

## Out of scope

- Removing code, renaming API paths, or changing any prompt.
- New screens. Now and the overview belong to M1 and M3; M0 only makes room for them in the
  navigation.

## Exit criteria

- Someone who doesn't know what MCP is can read the README's first screen and say what Pieria
  does for them.
- The console navigation matches the grouping above. Every existing screen is still reachable.
- With the developer pack off:
  - no code or trace surfaces appear in the console or onboarding;
  - recall prompts are byte-identical to today's for spaces without code data.
- `./gradlew test` and the console tests pass.

## Builds on

- [`README.md`](../../README.md), [`AGENTS.md`](../../AGENTS.md)
- [`console/src/features/shell/`](../../console/src/features/shell/),
  [`console/src/routes.tsx`](../../console/src/routes.tsx)
- [Web console rebuild](../WEB_CONSOLE_REBUILD.md)

## Sub-plans

| Sub-plan | Status | Link |
|---|---|---|
| Positioning and console navigation | not started | — |
| Developer pack switch | not started | — |

## Carried over from shipped work

Not needed for this milestone's exit. The developer pack is where this work belongs:

- **Code index freshness:** a `pieria code status` command, a stale-index warning based on the
  repository's tree hash (the daemon receives it today but doesn't compare it), and an optional file
  watcher.
- **Precise code edges.** Calls between files are matched by name and marked `heuristic`. A
  resolution pass could promote them to `resolved`.
- **Faster file summaries.** Per-file summaries call the model one at a time.
- **Traces from OpenCode,** once its per-tool event is verified. Codex shell commands stay `unknown`
  until it reports exit codes.
- **Profile name checks in the daemon.** Only the clients check names today.
- **[File context](shipped/file-context.md) measurements:** how long the hook takes with the native CLI, how often it is
  late, and whether agents do better with it. Codex and OpenCode adapters wait for proof of when their hooks' text arrives.

## Open questions

- Is "space" the right word for a profile? Alternatives: area, collection, vault.
- Should the developer pack default to off for existing installs too?
