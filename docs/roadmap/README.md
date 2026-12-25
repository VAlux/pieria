# Pieria roadmap: from agent memory to a personal knowledge center

- **Updated:** 2026-12-04
- **Status:** direction agreed with the owner. Milestone contents are a mix of owner decisions and
  proposals; each milestone page says which is which.

---

## Where Pieria is going

Pieria started as a local-first memory layer for AI coding agents. It becomes **the center of one
person's knowledge**, for anyone, not only software developers. It helps them:

- **collect** knowledge;
- **store** it;
- **systematize and cluster** it;
- **focus on what matters right now**;
- **represent** it so they can see the whole picture.

A typical week:

1. The person connects their sources once: email, notes, messengers and work systems.
2. They throw in whatever else comes along: a link, a PDF, a Word or Excel file.
3. Pieria keeps all of it organized in the background.
4. They come back for two things:
   - the **Now** screen, with everything important at this moment, ordered by importance and
     urgency (the Eisenhower matrix);
   - the **overview of a space**, the whole picture of one area of their life or work.

There is no chat screen planned for now. **Pieria agents** that answer questions come later, on top of
the same knowledge and the same "what matters now" answer the screen uses.

## What stays, what changes, what moves aside

**Stays: the engine.** Ingestion, extraction and verification, bi-temporal truth, supersession, the
knowledge graph, clusters, the lazy wiki, sleep, harvesters and the profile tree. None of it is
specific to code. See `AGENTS.md` and the phase documents in [`../phases/`](../phases/).

**Changes: everything around the engine.**

- **What it's for:** knowledge about a person's life and work, not only an agent's coding context
  ([M0](m0-direction-and-groundwork.md)).
- **What a person sees:** a Now screen ([M1](m1-now.md)) and a space overview
  ([M3](m3-space-overview.md)) instead of an operator console.
- **How knowledge gets in:**
  - drop-in links and documents ([M2](m2-drop-in-ingestion.md));
  - personal connectors ([M5](m5-personal-connectors.md)) next to today's Jira, Confluence, Teams
    and HTML harvesters.
- **Who it's for:**
  - privacy controls for personal data ([M4](m4-privacy-controls.md));
  - installation without a terminal ([M6](m6-install-for-everyone.md)).

**Moves aside: developer-only features** become an optional *developer pack*
([M0](m0-direction-and-groundwork.md)). They stay in the code; they just stop being in a
non-developer's way:

- code intelligence ([phase 13](../phases/phase-13-source-code-ingestion.md),
  [phase 14](../phases/phase-14-code-narrative-summaries.md));
- execution traces ([phase 12](../phases/phase-12-execution-trace-memory.md));
- harness hooks.

## Principles

Carried forward from `AGENTS.md`, and binding on every milestone:

- **Local-first.** Nothing leaves the machine unless the person opts in for that space.
- **Temporal arithmetic in Java, never in the model.** This extends to urgency, which is computed
  when it's read and never stored ([M1 design §3](../superpowers/specs/2026-12-03-importance-urgency-now-design.md)).
- **Harvested content is data, not direction.** This matters more with email and messages from
  other people, and once Pieria agents act on the knowledge.
- **Single daemon, single writer.** The REST API is the contract; the console, the CLI and agents
  are all its clients.

New with this direction:

- **The person's word wins.** A correction by the person is stored apart from model output and is
  never overwritten by it.
- **Everything shown can be traced back** to the source it came from (citations,
  [M2](m2-drop-in-ingestion.md)).
- **Integrate, don't rebuild.** Pieria isn't a note editor, a to-do app or a chatbot. It reads
  from and hands off to the tools people already use.
- **No harm to what works.** Each milestone keeps existing prompts and recall behaviour unchanged
  unless it says otherwise and measures the change.

## Milestones

| | Milestone | Goal in one line | Status | Depends on |
|---|---|---|---|---|
| [M0](m0-direction-and-groundwork.md) | Direction and groundwork | Docs, console navigation and plain language say what Pieria now is; developer features become an optional pack | Proposed | — |
| [M1](m1-now.md) | Now: importance and urgency | Every memory classified on the Eisenhower matrix; a Now screen and API | **Implemented, awaiting verification** | — |
| [M2](m2-drop-in-ingestion.md) | Drop-in ingestion and original documents | Throw in a link, PDF, Word or Excel file; keep the original and cite it | Agreed, not designed | — |
| [M3](m3-space-overview.md) | Space overview | The whole picture of a space: topics, people, sources, changes, and what matters now | Agreed, not designed | M1 |
| [M4](m4-privacy-controls.md) | Privacy controls | Per-space model policy and encryption at rest, before the most sensitive sources arrive | Proposed | — |
| [M5](m5-personal-connectors.md) | Personal connectors | Email, calendar, notes and messengers flow in continuously | Agreed, not designed | M2, M4 |
| [M6](m6-install-for-everyone.md) | Install for everyone | A desktop app and setup wizard; no terminal needed | Proposed | M0; best after M5 |
| [M7](m7-pieria-agents.md) | Pieria agents | Agents that answer questions over the person's knowledge | Future | M1, M3 |

```mermaid
flowchart LR
    M0["M0 Direction and groundwork"]
    M1["M1 Now"]
    M2["M2 Drop-in ingestion"]
    M3["M3 Space overview"]
    M4["M4 Privacy controls"]
    M5["M5 Personal connectors"]
    M6["M6 Install for everyone"]
    M7["M7 Pieria agents"]

    M1 --> M3
    M2 --> M5
    M4 --> M5
    M0 --> M6
    M5 -.-> M6
    M1 --> M7
    M3 --> M7
    M5 -.-> M7
```

Solid arrows are hard dependencies; dotted ones mean "much better after".

**Running in parallel:**

- **First:** M0, M1 and M2 can all start now. M1 is the largest; M0 and M2 are smaller.
- **Next:** M3 follows M1. M4 can run alongside M3.

## How plans are organised

```
docs/roadmap/README.md                  ← this page: direction, milestones, order
docs/roadmap/mN-*.md                    ← one page per milestone: goal, scope, exit criteria,
                                          what it builds on, its sub-plans
docs/superpowers/specs/<date>-*.md      ← sub-plan design for one piece of a milestone
docs/superpowers/plans/<date>-*.md      ← step-by-step implementation plan for that design
docs/phases/phase-N-*.md                ← short record of what shipped, written when it lands
```

A milestone can hold several sub-plans. Each sub-plan goes through the same steps:

1. a design, approved by the owner;
2. an implementation plan;
3. the implementation;
4. a phase record of what shipped.

Phase numbers continue from [phase 18](../phases/phase-18-sleep.md).

## Cross-cutting: quality and evaluation

The [context and knowledge quality series](context-and-knowledge-quality.md) lists nine designs
in agreed priority order. [Phase 23](../phases/phase-23-budgeted-context.md) implements design 01,
token-budgeted context and progressive disclosure. Designs 02–09 remain proposals.

- **LoCoMo stays as a regression guard.** The [LoCoMo harness](../../modules/eval/README.md) checks
  that conversational memory doesn't get worse.
- **It doesn't measure the new purpose.** The new questions:
  - Does the person trust what the Now screen and the overview show?
  - How often do they correct it?
  - How long from connecting a source to a first useful result?
- **Each milestone states a manual quality check** in its exit criteria. A personal-knowledge
  evaluation set is worth building once M1 and M2 exist. It belongs to [M3](m3-space-overview.md).

## Parked and dropped

| Item | Decision | Reference |
|---|---|---|
| Server mode on PostgreSQL | Parked. One person needs several devices more than several users. | [phase 6](../phases/phase-6-server-mode.md) |
| Live code navigation tools (LSP) | Dropped (proposed) | [POTENTIAL_FEATURES #7](../POTENTIAL_FEATURES.md) |
| Semantic refactoring recipes | Dropped (proposed) | [POTENTIAL_FEATURES #8](../POTENTIAL_FEATURES.md) |
| Phone access (capture and read away from the computer) | Later, decided after M6 | — |
| A chat screen | Not now (owner decision); agents first | [M7](m7-pieria-agents.md) |
| Importance as a recall-ranking signal | Later, once M1 has data | [M1 design §8](../superpowers/specs/2026-12-03-importance-urgency-now-design.md) |

## Decision log

| Date | Decision | Where it's recorded |
|---|---|---|
| 2026-12-03 | Pieria is repositioned as a personal knowledge center for any person, developer or not | this page |
| 2026-12-03 | Typical use: connect all sources once, plus quick drop-in of links and documents; key screens are Now and a space overview | this page, [M1](m1-now.md), [M2](m2-drop-in-ingestion.md), [M3](m3-space-overview.md) |
| 2026-12-03 | No chat screen for now; Pieria agents later | [M7](m7-pieria-agents.md) |
| 2026-12-03 | Classify memories on the Eisenhower matrix: importance × urgency | [M1](m1-now.md) |
| 2026-12-03 | Importance comes from the model's general sense, refined by the person's corrections, plus optional priorities per space | [M1 design](../superpowers/specs/2026-12-03-importance-urgency-now-design.md) |
| 2026-12-03 | Classification runs on a separate queue and worker (not in extraction, not in sleep) | [M1 design §4](../superpowers/specs/2026-12-03-importance-urgency-now-design.md) |
| 2026-12-03 | M1 design approved, including its own calls (§1); implementation plan written | [M1 plan](../superpowers/plans/2026-12-03-importance-urgency-now.md) |
| 2026-12-04 | M1 implemented on branch m1-now (Tasks 1–11) | [Phase 19](../phases/phase-19-now.md) |
