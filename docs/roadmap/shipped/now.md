# Now: how importance and urgency work

- **Status:** shipped, December 2026 (phase 19). The manual quality check is still open in
  [M1](../m1-now.md).
- **Supports:** [M1 Now](../m1-now.md), [M3 Space overview](../m3-space-overview.md),
  [M7 Pieria agents](../m7-pieria-agents.md)
- **Roadmap:** [README](../README.md)

## Goal

What the [M1](../m1-now.md) milestone built, in enough detail to change it safely. The goal, the owner's
decisions and the exit criteria are on the milestone page.

## Decisions

- **Only `high` is important.** `normal` means "not sure", and only orders items inside a group.
- **Urgency is worked out on every read.** Only the label and the date are stored.
- **The model quotes, Java resolves.** A phrase that isn't in the memory on its own, or can't be
  resolved, shows as "date unclear" and is never urgent.
- **The person's corrections live in their own table,** and the model never writes there.

## What shipped

### Queue and worker

- **A memory is queued in the transaction that stores it,** unless it already has an assessment. `task`
  memories are included.
- **Fresh memories go first.** Backfill and re-assessment wait behind them.
- **Clusters, `code:*` and `trace:*` memories never reach the model.** A rule marks them `low`, no date.
- **A failed call is not a failed memory.** When the model is unreachable the rows stay queued and no
  attempt is counted. A memory the model answers unusably is retried alone, and given up on after
  `max-attempts`.
- **A changed priorities note re-queues the space and its children.** A changed global note needs a
  Re-assess.

### Prompt

One line per memory, in labels rather than numbers:

```
<number> <high|normal|low> <deadline|scheduled|none> "<date phrase>" <reason, at most 12 words>
```

The model also sees the space's priorities note, then its ancestors', then the global one. Harvested
memories carry the "data, not direction" rule. A checksum test keeps the extraction, verification and
recall prompts unchanged.

### Urgency

Counted in calendar days in `importance.zone`. A deadline falls on the last day of its period, and a
scheduled item starts on the first.

| Date | Urgent when | Shown as |
|---|---|---|
| Deadline | due within 3 days, or overdue by at most 7 | "due in 2 days", "overdue by 3 days" |
| Deadline, longer overdue | never | "past deadline" |
| Scheduled day or moment | starts within 2 days and hasn't passed | "today 09:30", "tomorrow" |
| Scheduled week or weekend | starts within 2 days, or in progress | "the week of 7 December", "this week" |
| Scheduled month or year | starts within 2 days; never once in progress | "in January 2027", "this month" |
| Scheduled, passed | never | "past" |
| None, or not resolved | never | nothing, or "date unclear" |

**Order inside a group.** Pinned items come first. Groups 1 and 3 then go by date, most overdue first.
Groups 2 and 4 put dates still ahead first, then importance, then the most recently stated.

### Reading and correcting

- **`GET /now`** reads the space and its children at one watermark. It includes memories that haven't
  started yet, if they were already stated by then. Memories still waiting are counted, not placed.
- **`PUT /memories/{id}/attention`** sets importance, date, pin or dismissal, and `null` clears one.
- **When a memory changes:** a revision keeps every correction. A replacement keeps the importance and
  the pin, but not the date or the dismissal, because a new statement may carry new information.
  Forgetting removes them all.
- **`POST /assessment/reassess`** runs as a task, at most one per space.

### Settings

`importance.*` per space, over `pieria.importance.*`:

| Key | Default | Per space |
|---|---|---|
| `priorities` (up to 2,000 characters) | empty | yes |
| `deadline-days`, `scheduled-days`, `overdue-days` | 3, 2, 7 | yes |
| `zone` | the system zone | yes |
| `batch-size`, `max-attempts`, `poll-ms` | 20, 3, 5000 | no |
| `scheduler-enabled` | true | no |

A bad value in a hand-edited file is corrected with a warning. It never stops the daemon.

## Open work

The known limits are in [M1](../m1-now.md#carried-over-from-shipped-work).

## Built in

- [`importance/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/importance/),
  [`console/src/features/now/`](../../../console/src/features/now/)

## Design

- [Spec](../../superpowers/specs/2026-12-03-importance-urgency-now-design.md),
  [plan](../../superpowers/plans/2026-12-03-importance-urgency-now.md). Where they differ from this page,
  this page is right: the `weekend` precision, periods in progress, the two queue priorities and the
  order inside groups 2 and 4 were settled in the code.
