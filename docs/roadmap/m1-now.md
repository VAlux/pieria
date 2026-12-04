# M1 — Now: importance and urgency

- **Status:** implemented on branch `m1-now`; awaiting the owner's deploy and manual quality check (spec §6). What shipped is in [phase 19](../phases/phase-19-now.md).
- **Depends on:** nothing
- **Unblocks:**
  - [M3 Space overview](m3-space-overview.md), which shows a Now summary;
  - [M7 Pieria agents](m7-pieria-agents.md), which ask "what matters now" through the same API.
- **Roadmap:** [README](README.md)

## Goal

Every memory is classified on the two axes of the Eisenhower matrix, importance and urgency. A
**Now** screen shows everything important at this moment, in the matrix's order:

1. important and urgent;
2. important, not urgent;
3. urgent, not important;
4. neither.

One API serves the screen today and Pieria agents later.

## Why

Pieria can store and organize knowledge, but it can't tell the person what matters right now. That
is what "focusing on the important parts" means to the owner. It is also the first screen a
non-developer should see.

## Owner decisions

- Classify on importance × urgency, with important and urgent first and neither last.
- Importance comes from the model's general sense of what matters to a person. The person's
  explicit corrections refine it, and an optional free-text priorities note per space adds to it.
- Classification runs on a separate background queue and worker, the way vectorization does. It
  doesn't run inside extraction (that would change the prompt every ingest and the LoCoMo benchmark
  depend on). It doesn't run as a sleep stage (too late for something due tomorrow).
- Jev (TypeSafe's hosted decision model) stays an option, opt-in per space.
- No chat screen.

## Scope

The full design is the sub-plan below. In short:

- **Classification:** importance (`high`, `normal`, `low`) and a time anchor (a deadline or
  something scheduled, quoted by the model and resolved to a date in Java) for every memory, within
  about a minute of it being stored, plus a backfill of existing memories.
- **Urgency and group:** computed when read, against now or any past date, by simple rules the
  person can tune per space. Never stored.
- **Corrections:** the person's corrections (importance, date, pin, dismiss) are stored separately
  and always win.
- **API:** `GET /v1/profiles/{name}/now`, the attention correction endpoint, and assessment status
  and re-assessment.
- **Screens and CLI:** the Now screen as the space's landing page; `pieria now` and
  `pieria assess`.

## Out of scope

These are listed in the design's §8:

- The Jev classifier: an M1 follow-up once its API is checked.
- An MCP `now` tool: [M7](m7-pieria-agents.md).
- Urgency from "someone is waiting for my reply": [M5](m5-personal-connectors.md), once connectors
  record thread state.
- Importance as a recall-ranking signal: later.
- Learning from implicit behaviour.

## Exit criteria

- The design's acceptance list (§6) passes, with fake models, in `./gradlew test`.
- The extraction, verification and recall prompts are unchanged.
- The manual check on the owner's own data:
  - classify the `pieria` space and one personal space;
  - hand-label 100 memories;
  - record agreement and group sizes;
  - tune the defaults from that.

## Builds on

- [`VectorizationWorker`](../../modules/daemon/src/main/java/dev/alvo/pieria/ingestion/VectorizationWorker.java)
  and `vectorization_outbox`: the queue-and-worker pattern.
- [`RelativeDates`](../../modules/shared/src/main/java/dev/alvo/pieria/tools/RelativeDates.java) and
  [`EffectiveDates`](../../modules/daemon/src/main/java/dev/alvo/pieria/ingestion/EffectiveDates.java):
  date phrase resolution, moved into a shared resolver.
- [`rerank-candidates.txt`](../../modules/daemon/src/main/resources/prompts/rerank-candidates.txt):
  the line-oriented coarse-label prompt style.
- [`EffectiveConfigResolver`](../../modules/daemon/src/main/java/dev/alvo/pieria/config/EffectiveConfigResolver.java):
  per-space settings.
- [Phase 10](../phases/phase-10-bi-temporal-fact-validity.md): bi-temporal visibility.
- [Phase 16](../phases/phase-16-knowledge-harvesters.md): "data, not direction".
- [Phase 17](../phases/phase-17-hierarchical-profiles.md): reading across the space tree.

## Sub-plans

| Sub-plan | Status | Link |
|---|---|---|
| Importance, urgency and the Now screen (design) | approved | [2026-12-03-importance-urgency-now-design.md](../superpowers/specs/2026-12-03-importance-urgency-now-design.md) |
| Implementation plan | implemented | [2026-12-03-importance-urgency-now.md](../superpowers/plans/2026-12-03-importance-urgency-now.md) |
| Jev classifier (follow-up) | not started | design §5.12 |

## Open questions

The design records nine decisions made without the owner, in its §1 "Calls made in this design".
The owner approved them with the design on 2026-12-03.
