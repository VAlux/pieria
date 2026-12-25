# Sleep: organizing in the background

- **Status:** shipped, December 2026 (phase 18)
- **Supports:** [M3 Space overview](../m3-space-overview.md)
- **Roadmap:** [README](../README.md)

## Goal

Pieria goes over everything it learned since it last slept, and does the organizing that is too slow or
too broad to do while a conversation is being stored.

## Why

`pieria reminisce` only filled gaps in the graph, and clustering ran at a fixed 02:00, which a closed
laptop misses. Sleep replaces both.

## Decisions

- **A stamp, not a flag.** Each memory records when it was slept on and in which run. Only memories that
  never slept are picked.
- **Due and idle, not a clock time.** An automatic sleep needs 20 hours since the last one, 25 new
  memories, and 15 minutes with no activity.
- **Automatic runs yield, requested runs don't.** An automatic one takes the newest 500 and stops at a
  chunk boundary when the person comes back. `pieria sleep` takes everything.
- **It never deletes or hides a memory.**
- **Nothing is stamped when the model is lost,** so the next run picks up exactly where this one
  stopped.
- **Old commands are gone,** with no alias.

## What shipped

Four stages:

1. **Graph:** missing links.
2. **Contradictions:** checked again without ingestion's three-second limit, only against older
   memories.
3. **Clusters.**
4. **Wiki,** when it's on and the run wasn't cut short. It stamps nothing and never fails the sleep.

It runs as a daemon task, with `/sleep` endpoints, run history, `pieria sleep`, "Sleep now" in the
console and per-space `sleep.*` settings.

## Open work

None of its own.

## Built in

- [`sleep/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/sleep/)

## Design

- [Spec](../../superpowers/specs/2026-11-30-sleep-design.md) (reasoning, defaults, risks and
  acceptance), [plan](../../superpowers/plans/2026-11-30-sleep.md)
