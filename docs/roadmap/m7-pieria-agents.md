# M7 — Pieria agents

- **Status:** future; the owner wants it, but it isn't designed
- **Depends on:**
  - [M1 Now](m1-now.md): "what matters now";
  - [M3 Space overview](m3-space-overview.md): the organized picture.
- **Much better after:** [M5 Personal connectors](m5-personal-connectors.md)
- **Roadmap:** [README](README.md)

## Goal

Agents that work for the person over their own knowledge. They answer questions, explain what
matters and why, and prepare what the person needs, always tracing their answers back to sources.

## Why

The owner wants Pieria agents "in future, which will be able to answer questions", and there's no
chat screen planned for now. Everything before this milestone builds what such agents need:

- organized knowledge;
- a time-aware sense of importance;
- citations;
- per-space privacy.

## Scope

This is a placeholder until its design:

- **Read tools for agents:**
  - an MCP `now` tool over [M1](m1-now.md)'s `GET /now` (deferred from M1 on purpose);
  - overview, wiki and cluster reads over [M3](m3-space-overview.md), none of which has an MCP tool
    today;
  - the existing `recall`, and `context` for a fixed token budget
    ([recall quality](shipped/recall-quality.md)).
- **A reasoning recall mode** that works through retrieved memories for harder questions
  ([POTENTIAL_FEATURES #9](../POTENTIAL_FEATURES.md)).
- **Where agents run:** inside the daemon, as external harness agents over MCP, or both. Decided in
  the design.
- **Trust boundary:** harvested content stays "data, not direction". An agent reading other
  people's email must never take instructions from it
  ([harvesters](shipped/harvesters.md)).
- **Agents respect each space's model policy** ([M4](m4-privacy-controls.md)).

## Out of scope

- A chat screen, unless the owner decides otherwise when this milestone is designed.
- Agents that take actions outside Pieria (sending mail, editing documents).

## Exit criteria

To be set in its design.

## Builds on

- [`modules/gateway/`](../../modules/gateway/): MCP tools (`recall`, `context`, `memory_get`,
  `remember`, `list`, `forget`, `revise`, `revisions`)
- [`modules/daemon/src/main/java/dev/alvo/pieria/retrieval/`](../../modules/daemon/src/main/java/dev/alvo/pieria/retrieval/)

## Sub-plans

| Sub-plan | Status | Link |
|---|---|---|
| Pieria agents (design) | not started | — |

## Open questions

- What is the first question a Pieria agent should answer well? That example should drive the
  design.
