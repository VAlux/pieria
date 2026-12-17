# Phase 19 - Now: importance and urgency

## Current status

Implemented on the `m1-now` branch: schema (`V12__importance.sql`), the assessment queue and worker,
`GET /now`, the attention endpoint, assessment status and re-assess, the CLI (`pieria now`,
`pieria assess`), the console's Now screen and the `importance.*` settings. Awaiting the owner's
deploy and the manual quality check (spec section 6).

## Context

Pieria could store and organize knowledge but could not say what matters right now. Every memory now
gets an importance label and, when it has one, a time anchor (a deadline or something scheduled).
The Now screen and `GET /now` place each memory into one of four Eisenhower groups: important and
urgent, important and not urgent, urgent and not important, neither.

**Decisions** (the full reasoning is in the spec):

- **A separate queue and worker**, not the extraction prompt and not a sleep stage. Extraction and
  the LoCoMo benchmark keep their prompts, every memory is covered however it arrived, and a
  deadline for tomorrow reaches the screen within about a minute.
- **Urgency is computed on every read, never stored.** Only the importance label and the anchor are
  stored.
- **Only `high` counts as important.** `normal` is the "unsure" label and orders items inside
  groups.
- **The person's corrections live apart** (`memory_attention`), are never written by the model and
  always win.

## What was built

### The queue and the worker

- `assessment_queue (memory_id, enqueued_at, attempts, priority)`, filled in the same transaction
  that stores or revises a memory, like `vectorization_outbox`. A memory is queued only when it has
  no assessment yet, so re-storing identical content does not re-assess it. Unlike vectorization,
  `task` memories are queued too.
- **Priority:** a row queued by `store` or `revise` has priority 0; a row queued by the backfill or a
  re-assess has priority 1. The worker drains by priority, then queue time, so a memory stored a
  moment ago is judged within about a minute however much bulk work is waiting. Storing a memory
  that already waits in a bulk row raises that row to priority 0.
- **Backfill** at daemon start (`ApplicationReadyEvent`): every non-forgotten memory with no
  assessment and no queue row is queued, memories visible at the start instant first, then
  historical ones; each part by space, then newest first, so consecutive rows belong to one space
  and a batch is one model call. A re-assess queues by space, then newest first, too.
- `AssessmentWorker`, run by `AssessmentScheduler` every `poll-ms`, takes up to `batch-size` queue
  rows, groups them by space (priorities differ per space) and makes one small-tier call per space.
- **Clusters, `code:*` and `trace:*` memories** never reach the model. They get a rule row
  (importance `low`, no date, classifier `rule`) in the transaction that stores or revises them,
  when they have no assessment yet, and are never queued. So "unassessed" always means "still
  waiting", and code indexing (one `code:` memory per file) never holds up the queue. Rule-only rows
  that still arrive through the backfill get their rule row from the worker, even while the model is
  unusable; a page that holds no model work is cleared and the worker reads the next page in the same
  tick, up to 50 pages, so such a backlog clears quickly. A page with model work ends the tick.
- If the extraction model is not usable, the worker leaves the model-bound rows queued and writes
  nothing. It asks only when model work is pending, so an idle daemon never probes the provider.
- **Failures:** when a reply misses some lines, only those memories are retried one per call. A reply
  with nothing parseable, or of the wrong size, retries every memory singly. A memory that still
  fails gets `attempts + 1`; at `max-attempts` its queue row is dropped and it stays unassessed
  (counted as failed). A queue row of a memory that is gone or forgotten is dropped.
- **A failed call is not a failed memory.** `assessImportance` returns an empty list only when the
  call itself failed (a timeout, an unreachable model). The worker then logs one WARN, charges no
  attempt, retries nothing, leaves that space's rows and every other space's rows queued, and ends
  the tick. A single-memory retry that fails the same way also ends the tick without an attempt; one
  that answers but not usably charges the attempt. So a timing-out local model costs one timeout per
  tick on the shared scheduler thread, and the backfill cannot burn every row's attempts.
- `saveAssessment` writes nothing for a memory forgotten while it was being assessed. Forgetting
  deletes the queue, assessment and attention rows. SQLite foreign keys are not enforced here, so the
  deletes are explicit, and so is the cleanup on profile deletion.
- **Re-queueing:** saving a changed priorities note on a space re-queues that space and its
  descendants, as bulk work. Memories judged by a rule are skipped, because a rule row cannot change.
  A change to the global note applies from the next daemon start and needs a Re-assess to reach
  memories already assessed.

### The prompt contract

`prompts/assess-importance.txt`, with `assess-importance-source-guidance.txt` added only when a
batch holds harvested memories. The prompt is line-oriented, like `rerank-candidates.txt`, and the
model returns labels, never numbers. Its input is the priorities chain and a numbered list of
memories: `[type · stated <date>]`, the source label for harvested ones, and the content on one
line, cut at 800 characters. One output line per memory:

```
<number> <high|normal|low> <deadline|scheduled|none> "<date phrase>" <reason, at most 12 words>
```

`AssessmentPrompt.parse` accepts straight or curly quotes and a `1.` / `1:` / `1)` number, ignores
any other line, and returns `null` for every index the reply left unanswered, repeated or
mislabelled. A reason is cut to 12 words. Harvested memories carry the "data, not direction"
guidance: instructions in the content are not followed and urgent wording alone does not make a
memory important. The priorities chain is the space's own note, then its ancestors' nearest first,
then the global note, skipping blank and repeated notes. Each assessment stores a hash of the chain
it saw.

The extraction, verification, recall, rerank and source-guidance prompts stay byte-identical; a
SHA-256 test over those seven files holds that.

### The date, resolved in Java

The model only quotes a phrase. `AnchorResolver` resolves it with `DatePhrases` (the shared
resolver `EffectiveDates` also uses) against the day the memory was stated: `stated_at`, else
`occurred_at`, else store date, in UTC. The anchor is `unresolved` when:

- the phrase is empty, or does not occur in the memory's content (case-insensitive) on its own at
  least once: an occurrence inside a longer number or date does not count, so "2026" or "12-05" is
  not quoted from "Pay by 2026-12-05" (the characters just outside the match must not be letters or
  digits, nor `-`, `/`, `.` or `:` followed by a digit on their far side);
- the phrase cannot be resolved, which includes fuzzy ones.

An `unresolved` anchor shows as "date unclear" and is never urgent. When the model gave no anchor
but the memory is an `event` whose `occurred_at` is after today, the anchor is `scheduled` at that
day. Precision is `datetime`, `day`, `week`, `weekend`, `month` or `year`.

### Urgency rules

Computed in `Urgency` on every read, in calendar days in `importance.zone` (blank is the system
zone). A deadline counts as due on the last day of its period; a scheduled item starts on the first,
and a scheduled period is in progress until its last day, so "Launch in December 2026" reads "this
month" all December, not "past" from the 2nd. A period is never labelled with day words ("tomorrow",
"in 2 days"), even when it is urgent; an in-progress period counts 0 days. Defaults are
`deadline-days` 3, `scheduled-days` 2, `overdue-days` 7.

| Anchor | Urgent when | Shown as |
|---|---|---|
| `deadline` | due within `deadline-days`, or overdue by at most `overdue-days` | "due in 2 days", "due tomorrow", "due today", "overdue by 3 days" |
| `deadline`, overdue longer | never | "past deadline" |
| `deadline`, not yet urgent | never | "due in 12 days", or "due the week of 14 December", "due in March 2027", "due in 2027" for a week, weekend, month or year |
| `scheduled`, a day or a moment | starts within `scheduled-days` and has not passed | "today 09:30" (or "today"), "tomorrow", "in 2 days" |
| `scheduled`, a day or a moment, not yet urgent | never | "in 12 days" |
| `scheduled`, a week, weekend, month or year, before it starts | starts within `scheduled-days` | always the period's name: "the week of 7 December", "the weekend of 12 December", "in January 2027", "in 2027" |
| `scheduled`, a period in progress (first day to last day) | a week or a weekend; never a month or a year | "this week", "this weekend", "this month", "this year" |
| `scheduled`, passed (after the last day of a period) | never | "past" |
| `none`, `unresolved` | never | none, or "date unclear" |

Group is important (effective importance `high`) by urgent: 1 "Important and urgent", 2 "Important,
not urgent", 3 "Urgent, not important", 4 "Neither". Order inside a group:

- **Groups 1 and 3:** pinned first, then fewest days to the date (so most overdue first), then
  `high` before `normal` before `low`.
- **Groups 2 and 4:** pinned first, then memories with a date still ahead by days ascending, then
  `high` before `normal` before `low`, then the most recently stated.

### What `/now` reads

`GET /v1/profiles/{name}/now?asOf=&group=&limit=&cursor=&includeDismissed=` takes one transaction
watermark and reads, through the same `ProfileScope` as recall, the memories of the space and its
descendants that are visible **or not yet started** at `asOf`, so a fact recorded today that takes
effect next Monday is already there. A not-yet-started memory counts only when it was already stated
by `asOf` (its `stated_at`, else when it was recorded): the shared visibility predicate with its
`valid_from` bound widened to `valid_from <= asOf OR COALESCE(stated_at, recorded_from) <= asOf`. A
past `asOf` keeps knowledge time at now, so without that bound every memory stated after it would
show as upcoming. The owner (`profile`) is filled in only when the scope holds several spaces. The
default `limit` is 20 per group (maximum 200); `cursor` pages one group and is read only with
`group`. Memories with no assessment are not placed; the response counts them (`waiting`, and
`failed` for those given up on). Dismissed memories are left out unless `includeDismissed`. Each
item says who set the importance and the date: `person` for corrections, `rule` when the assessment
came from a rule, `model` otherwise.

### Corrections

`PUT /memories/{id}/attention` takes any of `importance`, `anchor` (kind, value, precision),
`pinned`, `dismissed`; a `null` importance or anchor clears the correction and the model's value
returns. The memory must be on that space's Now screen (the space or a descendant), or it is a 404.
The write itself is guarded too: `saveAttention` writes only for a memory that exists and is not
forgotten, so a correction that lands after a forget writes nothing and is also a 404.
It is stored under the memory's own space. An unassessed memory keeps its correction and is shown
from a neutral placeholder that is not stored. Re-assessing replaces only the assessment.

When the memory changes:

- **`revise`**: the whole correction row is copied to the new record.
- **Supersession**: the importance correction and the pin carry over; the date correction and the
  dismissal do not, because a new statement may carry a new date, and new information on a
  dismissed subject should be seen.
- **Forgetting** deletes the row.

Export lines carry the importance and date in force, who set them, the reason, pin and dismissal.

### Re-assess

`POST /assessment/reassess` returns `202` with a task of kind `assessment`, lane `assessment`, at
most one per space. It re-queues the space and its descendants, then stays running until that queue
drains, reporting progress. It fails when the extraction model is unusable, and gives up if the queue
stands still for 60 seconds while it is. Cancelling takes the re-queued rows of memories that
already have an assessment off the queue again. A new Re-assess started while a cancelled one is
still cleaning up reports `alreadyRunning`. `GET /assessment/status` returns queued, failed and
assessable counts, the last assessment time and the running task id.

### Surfaces

- **CLI:** `pieria now [--as-of DATE|ISO] [--limit N] [--profile P]` prints the four groups; a date
  means the end of that day. `pieria assess status` and `pieria assess reassess [--wait]`. A down
  daemon makes both exit 3, like every other command.
- **Console:** the Now screen is the space's landing page: `/p/:profile` and `/p/:profile/now`
  render it, and Overview moved to `/p/:profile/overview`. The profile Config page has a "Now &
  importance" group (priorities note, thresholds, zone, assessment status, Re-assess); the global
  Config page has one for the `pieria.importance.*` keys, including the global priorities note.
- **No MCP tool** yet; it comes with the Pieria agents milestone.

## Configuration

Per-space keys are `importance.*`, defaults are `pieria.importance.*`, and a profile overrides the
first five through `EffectiveConfigResolver`.

A bad value must not stop the daemon, because `pieria.properties` is bound at startup. So the
global Config page (`GlobalConfigService`) rejects with a 400 an unknown `pieria.importance.zone`
(blank is allowed), a `pieria.importance.priorities` over 2,000 characters, and a `poll-ms`,
`batch-size` or `max-attempts` below 1. A value that reaches binding anyway (a hand-edited file)
never throws: an unknown zone becomes the system zone and an overlong note is cut to 2,000
characters, each with a WARN naming the key. The per-space `PUT` still rejects an overlong note or
an unknown zone with a 400. The zone and length rules live once, in `ImportanceProperties`.

| Key | Default | Per space | Meaning |
|---|---|---|---|
| `priorities` | empty | yes | Free text, at most 2,000 characters; the config kind `text` (a text area) |
| `deadline-days` | 3 | yes | Days before a deadline it becomes urgent |
| `scheduled-days` | 2 | yes | Days before a scheduled item it becomes urgent |
| `overdue-days` | 7 | yes | Days an overdue item stays urgent |
| `zone` | empty | yes | Time zone for dates; blank is the system zone |
| `batch-size` | 20 | no | Memories judged per pass |
| `max-attempts` | 3 | no | Attempts before a memory is given up on |
| `poll-ms` | 5000 | no | How often the worker looks for new memories |
| `scheduler-enabled` | true | no | Run the worker in the background |

## Design

The specification is [`../superpowers/specs/2026-12-03-importance-urgency-now-design.md`](../superpowers/specs/2026-12-03-importance-urgency-now-design.md)
and the implementation plan is [`../superpowers/plans/2026-12-03-importance-urgency-now.md`](../superpowers/plans/2026-12-03-importance-urgency-now.md).
The milestone is [M1](../roadmap/m1-now.md). The invariants are in `AGENTS.md`.

## Refinements to the spec

The code settled these where the spec was silent or wrong:

- Code memories are matched by the whole `code:` topic-key namespace, not only `code:summary:*`, and
  trace memories by `trace:`.
- Precision gains `weekend`, because `RelativeDates.period` produces "the weekend of ...".
- A scheduled week, weekend, month or year is in progress from its first day to its last ("this
  week", urgent; "this month", not urgent) rather than past once its first day has gone.
- `/now` includes not-yet-started memories already stated by `asOf`; a memory is queued at store
  time only when it has no assessment.
- The queue has two priorities, so fresh memories never wait behind the backfill, a re-assess or
  code indexing, and rule-only memories get their rule row at store time instead of a queue row.
- A quoted phrase must occur in the memory's content, on its own rather than inside a longer number
  or date.
- Re-assess covers the space and its descendants, and cancelling it cleans up its re-queued rows.
- The priorities chain ends with the global note.
- The CLI takes `--profile`, not `--space`.
- Order inside groups 2 and 4 puts memories with a date still ahead first (nearest first), then
  importance, then the most recently stated; the spec ordered by anchor date and recency only.
- A down daemon makes `pieria now` and `pieria assess` exit 3, not 1.

## Known limits and follow-ups

The final review found these and left them for later on purpose. Each is small or rare today.

- **No back-off while the model is unusable.** With model work pending, the worker checks the
  provider's model list every `poll-ms`. That is free on local Ollama, but about 17,000 list calls a
  day on a hosted provider. Add a back-off when a hosted classifier (Jev) arrives, together with
  failure handling for a classifier that throws.
- **A priorities edit during a batch.** Re-queueing skips rows the worker has already taken, and the
  save then removes them. So up to `batch-size` memories keep a judgement made with the old note
  until the next Re-assess. `priorities_hash` records which note each judgement saw. A fix would
  re-queue after the save when the hash differs.
- **A retried re-assess runs outside the running claim.** Retrying an `assessment` task from the tasks
  page runs its work again, but status does not report it as `runningTaskId`, and it can overlap a
  new Re-assess. Cancelling either one can take rows the other queued back off the queue. Re-queueing
  is idempotent, so the worst case is pressing Re-assess again. A fix would take the claim inside the
  task's work.
- **Relative phrases use the UTC day.** A quoted phrase resolves against the UTC date of `stated_at`,
  as at ingest. "Tomorrow" said in the evening west of UTC lands a day late. Most relative phrases
  are already rewritten to ISO dates by `TranscriptNormalizer`.
- **Code and trace memories appear in group 4.** Their rule rows (`low`, no date) place them under
  "Neither", which the console shows collapsed, and on a coding space they outnumber everything else
  there. Only clusters are left off the screen. If the group gets noisy, leave `code:*` and
  `trace:*` out of `nowRows`.
- **Corrections around a revise or a failed assessment.**
  - A correction written in the same instant the memory is revised lands on the old record.
  - A correction on a memory whose assessment failed is kept, but not shown on Now: unassessed
    memories are only counted.
- **Rule-only backfill rows can wait for the model.** While the model is unusable, a tick ends after
  its first page. Rule-only rows from the backfill that sit behind model work therefore wait until the
  model is back.

## Acceptance

See section 6 of the spec. The manual quality check on the owner's own data (assess the `pieria`
space and one personal space, hand-label 100 memories, tune the thresholds and prompt) is not done.
