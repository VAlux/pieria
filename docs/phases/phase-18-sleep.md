# Phase 18 - Sleep

## Current status

Implemented on the `feature/sleep` branch: schema (`V10__sleep.sql`, `V11__drop_cluster_schedules.sql`),
the `sleep` daemon task, the automatic scheduler, REST, CLI and the per-profile `sleep.*` settings.
The console follows in the same branch.

## Context

`pieria reminisce` did one narrow job: it ran graph extraction over memories with no entity-graph
edges. The cluster schedule ran one clustering pass per profile at a fixed 02:00, which a closed
laptop misses. Sleep replaces both. The daemon periodically goes over everything that happened
since it last slept, does the consolidation that is too slow or too global to do while ingesting,
and marks every memory it looked at.

**Decisions** (the full reasoning, defaults and risks are in the spec):

- **A stamp, not a flag.** `memories.slept_at` (the run's start instant) and `sleep_run_id`. NULL
  means never slept. Only never-slept memories are selected.
- **Four stages per run:** graph links, contradictions re-checked without ingest's 3-second limit,
  a cluster run, then, when `wiki.enabled`, the wiki ([Phase 22](phase-22-wiki-v2.md)). The wiki
  stage runs only if the run did not wake early, stamps nothing, and never fails the sleep. Sleep
  never deletes or hides a memory.
- **Due and idle, not a clock time.** An automatic sleep starts for a profile that is at least 20
  hours past its last one and has at least 25 new memories, once the daemon has seen no ingest,
  recall or remember for 15 minutes. It takes the newest 500 and yields to activity at a chunk
  boundary. An on-demand run (`pieria sleep`) takes every never-slept memory and never yields.
- **Reminisce and the cluster schedule are removed**, with no alias. Graph adoption survives as
  `GraphAdoptionService`, used by sleep and by the onboarding and harvest graph passes.

## Design

The specification is [`../superpowers/specs/2026-11-30-sleep-design.md`](../superpowers/specs/2026-11-30-sleep-design.md)
and the implementation plan is [`../superpowers/plans/2026-11-30-sleep.md`](../superpowers/plans/2026-11-30-sleep.md).
User-facing behaviour is in the README's "Sleep" section, and the invariants are in `AGENTS.md`.

## Acceptance

See section 7 of the spec.
