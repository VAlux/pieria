# Sleep — Design

- **Date:** 2026-11-30
- **Status:** design under review, implementation plan pending
- **Replaces:** the `reminisce` operation (`ReminiscenceController`, `pieria reminisce`,
  `/reminisce/*`) and the per-profile 02:00 clustering schedule (`/clustering/schedule`,
  `pieria cluster schedule|set-schedule`).

---

## 1. Intent

Today `reminisce` does one narrow thing: it finds memories with no entity-graph edges and runs graph
extraction over them. The owner wants an analogue of sleep instead. The daemon periodically goes
over everything that happened since it last slept, and does the consolidation work that is too
slow or too global to do while ingesting. Every memory a sleep looks at is marked with when that
sleep happened, so it's visible which memories have been consolidated and which haven't.

Sleep must:

- run automatically, and on demand over every memory that has never slept;
- pick up only memories that have never slept;
- be bounded by a configurable budget counted in memories;
- run as a regular background task, visible, cancellable and retryable on the Tasks page like
  ingest and onboard;
- show its mark in the web console as a small icon whose tooltip gives the sleep date.

### Prior art that shaped this

- **Claude Code auto-dream** (per third-party analysis of its source) runs once two gates pass: at
  least 24 hours since the last run, and at least 5 sessions since then. A lock prevents concurrent
  runs, and a failed run rolls the "last run" mark back so the next session retries. Its phases
  are orient, gather, consolidate (merge, fix stale facts, absolutise dates) and prune. → the
  *due* gate (time **and** volume), single-run lock, and resume-by-mark.
- **Letta sleep-time agents** run every N agent steps (default 5). Letta warns that running too
  often costs tokens with diminishing returns. → a minimum interval plus a minimum number of new
  memories, not a fixed short cadence.
- **Hindsight's reflect** consolidates facts into observations and re-verifies stale observations
  against recent facts. **Generative Agents** reflect once enough new experience accumulates.
  → the cluster stage. Pieria's clusters already are the observation layer.
- **Anthropic, "components of agent memory"** treats dreaming as checking notes against sources,
  merging duplicates and pruning, and warns that a wrong note is carried into every session. → the
  contradiction stage, and the conservative rule that sleep never deletes anything.

## 2. Goals, non-goals, anti-goals

**Goals**

1. One `sleep` background task per profile. It runs three stages over the memories that have never
   slept: **graph**, **contradictions**, **clusters**. It stamps each one with the sleep time.
2. An automatic trigger that fires when a profile is *due* and the daemon is *idle*.
3. On-demand runs from the CLI, REST and console, covering every never-slept memory.
4. A configurable budget for automatic runs. The default is 500 memories.
5. A durable sleep-run history.
6. A moon icon with a tooltip on every slept memory in the console.
7. `reminisce` removed entirely, and the cluster schedule folded into sleep.

**Non-goals (this round)**

- Archiving or hiding "non-relevant" memories. This was discussed and deferred. Sleep never
  removes, hides or forgets anything.
- Filtering noise at ingest, such as read-only `Bash` traces and progress-chatter events. This is
  a separate topic.
- Re-sleeping memories that already slept, for example after new stages are added. Run history
  records which stages ran, so a later re-sleep can be targeted, but nothing selects slept
  memories again.
- Near-duplicate merging, per-memory access statistics or decay, wiki generation (the wiki worker
  is unchanged), MCP tools for sleep, and the Postgres backend.

**Anti-goals (a failure even if it "works")**

- Sleep stamps memories whose work silently did nothing because the model provider was down. Each
  stamp must mean the stages actually ran.
- Sleep competes with the user's live recall and ingest for the model and makes them slow.
- Sleep breaks a bi-temporal invariant: it restores a forgotten or competing fact, loses revision
  history, or lets an older statement override a newer one.
- A profile without children, or a harvest-free profile, behaves differently on recall because of
  sleep.

## 3. Approaches considered

| | Approach | Trade-off | Verdict |
|---|---|---|---|
| **A** | **One `TaskRegistry` task** (like ingest/onboard) running the stages in order, with a lane per stage. Resumability comes from the per-memory stamp. A small `sleep_runs` history table and a scheduler that checks "due and idle". Clustering stays in `ClusterWorker`; sleep starts a cluster run and follows it as a lane. | Live progress is lost on daemon restart, as for every task today. Stamps and run history survive. | **Chosen** by the owner |
| B | A durable run state machine like `cluster_runs`: queued/running/paused states, leases, checkpoints and work rows. | About 3–4× the code for mid-stage resume that the stamps already give. Not shown on the Tasks page without a bridge. | Rejected |
| C | Grow `ClusterWorker` into the sleep worker, putting graph and contradiction stages in front of clustering. | Tangles two subsystems. `ClusterWorker` is one global lane with 30-minute slices, so one profile's long sleep blocks clustering for every other profile. Not a "regular background task". | Rejected |

## 4. Decisions

### D1 — The stamp: `slept_at` + `sleep_run_id` on `memories`

Migration `V10__sleep.sql` adds `memories.slept_at TEXT` (ISO-8601, NULL = never slept) and
`memories.sleep_run_id TEXT`. It also adds a partial index
`(profile_id, created_at) WHERE slept_at IS NULL` for selection.

- Every memory in a run gets the **same** timestamp: the run's start instant. One sleep is one
  "night", and the tooltip reads as such.
- Selected memories are processed in **chunks** of `graph-batch-size × parallelism` memories
  (64 with defaults), which exactly fills the graph stage's concurrency. Each chunk goes through
  graph, then contradictions, then is stamped. The stamp is written in the same store write as
  that chunk's last stage. A cancelled or failed run therefore leaves completed chunks stamped and
  the rest unstamped, and the next run resumes there. The chunk boundary is also the
  cancellation and wake-early checkpoint (D6). Clusters run once, after the last chunk.
- A memory is stamped even when no stage had anything to do with it, for example a `task`, a
  code-derived memory, or a fact with no contradiction candidates. "Slept" means "a sleep looked
  at it", not "a sleep changed it".
- A memory created while a run is in progress is not part of that run. Selection is fixed at run
  start.
- Forgotten memories are never selected and never stamped.
- `graph_adopted_at` stays. It remains the graph stage's own idempotence mark, and onboarding and
  harvest still set it through their immediate graph passes (D9).

### D2 — Selection and budget

- **Automatic run:** the newest never-slept memories, by `created_at` descending, up to the
  profile's **budget (default 500)**. Newest first because an automatic sleep is about "today".
  An older backlog is drained by on-demand runs, or gradually by later automatic runs.
- **On-demand run:** every never-slept memory, with an optional `limit` to cap it. It is processed
  in pages of `scan-page-size` inside the one task, and all of it gets the one run timestamp.
- Why 500: the `pieria` profile (5,949 memories) gained 20–150 memories on a typical active day
  and 270–650 on heavy days such as onboarding or long agent sessions. 500 covers all but the
  heaviest day in one run. At today's batching (graph extraction 8 memories per call, about one
  small-model contradiction call per checked fact), it stays at a few hundred small-model calls.
- The budget counts memories selected and stamped, whatever the stages did with them.

### D3 — Stage 1: graph (today's reminisce work)

For selected memories that meet today's orphan criteria (active, not `task`, not code-derived, no
edges, `graph_adopted_at IS NULL`), run the existing batched, concurrent `extractGraphAll` and
`attachGraph` path. That code moves out of `ReminiscenceService` into a `GraphAdoptionService` that
takes an explicit list of memories (D9). Batching, char budget and parallelism stay as they are and
are renamed under `pieria.sleep.*` (D8).

**Fail-closed on a model outage.** `extractGraphAll` degrades silently to empty fragments. Today's
reminisce only pre-flights `isModelProviderReachable()`. Sleep pre-flights too, and also re-checks
reachability after each chunk **before** stamping it. If the provider went away mid-chunk, the chunk
is neither stamped `slept_at` nor `graph_adopted_at`, and the run ends `model-unavailable`. (The
exact detection is the builder's call. The requirement is that a degraded chunk must not be
stamped.)

### D4 — Stage 2: contradictions (finish what ingest cut short)

At ingest, `SemanticConflictResolver` gives the model 3 seconds, so on a slow local model many
contradictions are never detected. Sleep re-runs the same check without that deadline. It is
bounded only by the model call's normal timeout and the structured-call gate.

- **Eligible:** selected `fact` and `instruction` memories that are currently visible, whose topic
  key does not start with `code:`, and whose payload is not `temporal_unresolved`. These are the
  same exclusions as today.
- **Candidates:** `store.conflictCandidates(profile, memory, 12)`, restricted to memories whose
  knowledge time (`MemoryTimes.knowledgeTime`) is **earlier** than the memory being slept, and not
  already in its fact group. Candidates may be slept or unslept. Checking each memory only against
  older ones still covers every pair: whichever memory of a pair is newer, the older one already
  existed when the newer one slept. It also means the newer statement is always the "incoming"
  side, so an older statement can never override a newer one.
- **Harvested memories:** candidates are scoped to the same source, and the user's own memories
  form one scope. This is the existing invariant.
- **Acceptance:** the same grounding rules as `SemanticConflictResolver`. Factor them out so
  ingest and sleep share one implementation. Exactly one accepted `replacement` or `correction`
  is applied. Zero or several accepted decisions means no change.
- **Applying a decision to stored memories** needs a **new `MemoryStore` operation**. Today a
  `ConflictDecision` only takes effect at assertion-append time (`SqliteTemporalStore.append`). The
  new operation relates an *already stored* memory's current assertion to the target revision:
  - `replacement`: move the slept memory's assertion into the target's fact group;
  - `correction`: close and invalidate the target revision as `append` does, then insert the
    corrected copy;
  - in both cases, record `conflict_evidence` plus `sleep_run_id` provenance, and re-resolve
    every affected fact group, all in **one temporal transaction**.

  It must keep every existing invariant: forgotten memories still participate in resolution but
  are never restored, history is retained, `superseded`/`supersedes` lineage is updated the same
  way ingest supersession updates it, and `asOf`/`knownAsOf` queries before the sleep see the old
  state. Re-validate the target revision inside the transaction and skip it if it changed since
  the model call. This is the riskiest piece of the design; see §9.
- Model calls fan out with the same bounded parallelism as the graph stage. Store writes stay on
  the task thread, preserving the single-writer rule.

### D5 — Stage 3: clusters

If the profile's `sleep.clusters` setting is on (default **on**), sleep calls
`ClusterRepository.startRun(profileId, "sleep")` once the per-memory stages finish. `startRun`
already returns the unfinished run if one exists. Cluster discovery already works off its own
durable change cursor (`cluster_discovery_changes`), so it picks up exactly what changed. Clusters
do not depend on `slept_at`.

The sleep task follows that run in a `clusters` lane until it reaches a terminal state, a `waiting`
state, or **30 minutes** pass. In the last two cases the cluster run carries on in `ClusterWorker`
and the sleep result reports it as still running. Cancelling sleep while it follows the cluster
run does **not** cancel the cluster run.

The per-profile clustering schedule (`cluster_schedules`, `activateDueSchedules`,
`ClusteringScheduleController`, `pieria cluster schedule|set-schedule`) is removed. Sleep is now
what drives clustering periodically. The migration drops the table. No values need carrying
over, because `sleep.clusters` defaults to on, which covers every profile that had the schedule
enabled. Manual cluster runs (`pieria cluster start` and friends) are unchanged.

### D6 — When an automatic sleep starts: due **and** idle

A `SleepScheduler` (`@Scheduled`, every `pieria.sleep.poll-ms`, default 5 minutes) starts at most
**one** automatic sleep at a time, daemon-wide, because the model is shared.

- **Due** (per profile): `sleep.auto` is on (default **on**), **and** at least
  `sleep.min-interval-hours` (default **20**) have passed since that profile's last successful
  sleep (auto or manual), **and** at least `sleep.min-new-memories` (default **25**) never-slept
  memories exist, **and** no sleep task is already running for it. 20 hours rather than 24 keeps the
  daily slot from drifting later each day. 25 avoids waking the model for a handful of memories.
  The count leaves out `task` memories and code-derived memories (`code:` keys). No stage does
  model work on them, and code re-indexing creates them in bulk, so counting them would trigger
  sleeps with nothing to do. They are still selected and stamped when a run happens.
- **Idle** (daemon-wide): no ingest, recall or remember request on any profile for
  `pieria.sleep.idle-minutes` (default **15**), **and** no running ingest, onboard, code, harvest
  or wiki-build task. A fixed clock time was rejected because a laptop is usually closed at 02:00.
  "Due and idle" catches up whenever the machine is next quiet. `ProfileAuditFilter` already sees
  every profile request and is a natural place to update a last-activity instant, but the
  mechanism is the builder's call. After a daemon start, idleness is counted from the start time.
- **Model reachable:** pre-flight as in D3. An unreachable provider skips the tick quietly; no task
  and no failed run are created.
- If several profiles are due, start the one with the most never-slept memories.
- **Waking up:** an *automatic* run checks for activity at every chunk boundary. If any ingest,
  recall or remember arrives, it stops before the next chunk and ends **succeeded** with
  `wokeEarly: true` and partial counts. The stamps mean the next idle window continues from there.
  It does not count as the profile's "last successful sleep" for the interval gate, so it resumes
  at the next idle window rather than 20 hours later. **On-demand runs never yield.**

### D7 — On-demand runs and concurrency

- One sleep per profile at a time. An on-demand request while a sleep is running for that profile
  returns **409** with the running task's id. The CLI then attaches to that task and polls it.
- An on-demand run does not wait for idleness or the due gate. It does pre-flight the model.
- Sleep and the onboarding/harvest graph passes (D9) can overlap. Both skip memories already
  `graph_adopted_at`, and `attachGraph` stays idempotent. That is acceptable.

### D8 — Configuration

Global defaults live in a `SleepProperties` record (`pieria.sleep.*`), with per-profile overrides
following the `WikiProperties.overlay` / `DaemonOverrides` pattern (`sleep.*`). New keys are
added to `config-schema.json`, so the console config page shows a **Sleep** section.

| Key (profile override) | Global key | Default | Tier |
|---|---|---|---|
| `sleep.auto` | `pieria.sleep.auto` | `true` | live |
| `sleep.budget` | `pieria.sleep.budget` | `500` | live |
| `sleep.min-interval-hours` | `pieria.sleep.min-interval-hours` | `20` | live |
| `sleep.min-new-memories` | `pieria.sleep.min-new-memories` | `25` | live |
| `sleep.clusters` | `pieria.sleep.clusters` | `true` | live |
| — | `pieria.sleep.idle-minutes` | `15` | live |
| — | `pieria.sleep.poll-ms` | `300000` | restart |
| — | `pieria.sleep.graph-batch-size` | `8` | restart |
| — | `pieria.sleep.graph-batch-char-budget` | `6000` | restart |
| — | `pieria.sleep.scan-page-size` | `500` | restart |
| — | `pieria.sleep.parallelism` | `8` | restart |

The `pieria.reminiscence.*` keys are renamed to the `pieria.sleep.graph-*`, `scan-page-size` and
`parallelism` keys above. For one release, the old keys are still read as fallbacks, with a
startup warning naming the new key, because users' `pieria.properties` files may set
`pieria.reminiscence.parallelism` through the console. `application.properties`,
`pieria-default.properties` (including the comment that ties `parallelism` to
`max-concurrent-structured-calls`) and `config-schema.json` move to the new names.

### D9 — Removing reminisce; graph adoption survives as a library

- **Removed:** `ReminiscenceController` (`POST /reminisce/async`, `GET /reminisce/orphans`),
  `ReminisceCommand` and its registration in `PieriaCli`, `ReminiscenceClient`,
  `OrphanCountResponse`, `ReminiscenceProperties`, the `reminisce.*` operation names in
  `ProfileAuditFilter`, and the `reminisce` entries in the console (`TasksPage` kind description,
  `GraphPage` empty-state text, which now points at sleep).
- **Kept and renamed:** the orphan-adoption engine becomes `GraphAdoptionService` (package
  `dev.alvo.pieria.graph`). It is used by sleep's graph stage and by the existing immediate passes
  after onboarding (`onboard-graph`) and harvest (`harvest-graph`). Those passes and their task
  kinds stay as they are. They stamp `graph_adopted_at`, not `slept_at`, because they are not a
  sleep. `ReminiscenceResult` becomes a `GraphAdoptionResult` with the same fields.
- No compatibility alias is kept for the removed endpoints or CLI command; the owner asked for a
  full replacement. README sections on reminiscence are rewritten for sleep.

### D10 — REST, CLI, task shape

**REST** (under `/v1/profiles/{name}`):

| Method | Path | Purpose |
|---|---|---|
| POST | `/sleep/async?limit=N` | Start an on-demand sleep over every never-slept memory, or the newest `N`. Returns `202 {taskId}`, or `409 {taskId}` if one is running. |
| GET | `/sleep` | Status: never-slept count, effective settings, last run summary, whether auto is due, and if not, why not (`not-due-interval`, `below-min-new`, `auto-off`, `running`). No model call. Replaces `/reminisce/orphans`. |
| GET | `/sleep/runs?limit=` | Sleep run history, newest first. |

`MemoryResponse` (shared) gains `sleptAt` and `sleepRunId`, both nullable. They are carried by
every endpoint that returns memories, and by `/export`. Audit operation names are `sleep.async`,
`sleep.status` and `sleep.runs`.

**CLI:**

```
pieria sleep                 # on-demand sleep over every never-slept memory; polls the task
pieria sleep --limit 200     # only the newest 200 never-slept memories
pieria sleep --dry-run       # print the GET /sleep status; no model calls
```

The command keeps the standard `--profile`, `--project-dir` and `--daemon-url` options. It is
tested against a throwaway localhost HTTP stub, per the testing conventions.

**Task:** kind `sleep`. Lanes are `graph`, `contradictions` and `clusters`, in that order. The
terminal result (`SleepResult`, registered in `DaemonNativeHints` for native serialization) looks
like:

```json
{
  "runId": "…", "trigger": "auto|manual", "sleptAt": "2026-11-30T03:12:00Z",
  "memoriesSlept": 212, "neverSleptRemaining": 0, "wokeEarly": false,
  "graph": {"scanned": 140, "adopted": 121, "entities": 388, "edges": 402},
  "contradictions": {"checked": 96, "replaced": 3, "corrected": 1},
  "clusters": {"runId": "…", "state": "completed", "stillRunning": false}
}
```

### D11 — Sleep run history

The migration adds a `sleep_runs` table with these columns: `id`, `profile_id` (FK, ON DELETE
CASCADE), `trigger` (`auto`|`manual`), `task_id`, `started_at` (= the stamp written to memories),
`finished_at`, `state` (`running`|`succeeded`|`failed`|`cancelled`|`interrupted`), `limit_applied`,
`memories_slept`, `woke_early`, `result` (JSON as above), `error`, and `stages` (the list of stages
the run executed, for a future targeted re-sleep).

On startup, rows left `running` by a previous process are marked `interrupted`, like
`HarvestScheduler.recover()`. "Last successful sleep" for the due gate means the latest
`succeeded` row with `woke_early = 0`. Profile deletion and export cover the table.

### D12 — Console

**Memory row:** a small moon icon (inline SVG, about 12px, muted colour) sits just before the
relative time on every memory with `sleptAt`. It uses the existing `Tooltip` component. Memories
that never slept show nothing.

```
 FACT  pieria.sleep.budget                              ☾  2h ago
 Sleep budget defaults to 500 memories per automatic run.
            ┌──────────────────────────────────────┐
            │ Slept 30 Nov 2026, 03:12             │
            └──────────────────────────────────────┘
```

The icon has an `aria-label` with the same text, so screen readers get the tooltip content.

**Memory detail:** a "Slept" line with the absolute date and time and the short run id, or "Not
slept yet".

**Memories page header:** "*N* not slept yet · **Sleep now**". The button starts an on-demand sleep
(`POST /sleep/async`), shows a toast with a link to the task, and is disabled with a hint while a
sleep is already running for the profile. The count comes from `GET /sleep`.

**Tasks page:** the `sleep` kind is described as "Consolidating new memories: graph links,
contradictions and clusters." The `reminisce` entry is removed.

**Config page:** a Sleep section, generated from `config-schema.json`.

### D13 — Profiles tree

Sleep is per profile. Writes land in one profile, as do supersession and clusters, per the
hierarchy invariant. A sleep on a parent does not sleep its children. Each profile is due on its
own, and settings resolve through the existing effective-config path. Contradiction candidates
come from the sleeping profile only, never its subtree.

## 5. Components (new or changed)

- `daemon/sleep/SleepService` — runs the three stages for a selected set, stamping per chunk.
- `daemon/sleep/SleepScheduler` — due/idle gate, auto start, wake-early signal, and startup
  recovery of `sleep_runs`.
- `daemon/sleep/SleepActivityTracker` (or equivalent) — last daemon-wide activity instant.
- `daemon/api/controller/SleepController` — the REST endpoints in D10.
- `daemon/graph/GraphAdoptionService` — the extracted orphan-adoption engine.
- `daemon/ingestion/SemanticConflictResolver` — acceptance and grounding logic shared with sleep.
- `MemoryStore` / `SqliteMemoryStore` / `SqliteTemporalStore` — selection, stamping, the
  post-hoc conflict operation (D4), and `sleep_runs` persistence.
- `config/SleepProperties` and the `DaemonOverrides.Sleep` overlay; config-schema entries.
- `shared` — `SleepResult`, `SleepStatusResponse`, `SleepRunResponse`, `SleepClient`;
  `MemoryResponse.sleptAt/sleepRunId`.
- `cli` — `SleepCommand`; `ReminisceCommand` and the `cluster schedule` actions removed.
- `console` — memory row icon and tooltip, detail line, header count and button, Tasks
  description, Graph page text, API types.
- Docs — README (operations table, REST table, config), a new `docs/phases/phase-18-sleep.md`
  charter, and an AGENTS.md "Key design constraints" bullet for the stamp and fail-closed rules.

## 6. Testing

Fake models throughout, as CI has no Ollama. At minimum:

- **Selection:** newest-first under the budget, `limit` on demand, forgotten memories excluded,
  memories created mid-run excluded, all stamped with the run start instant and run id.
- **Resume:** a cancel or failure mid-run leaves exactly the finished chunks stamped, and the
  next run continues from there.
- **Fail-closed:** the provider is unreachable at pre-flight, or goes away mid-chunk. The
  degraded chunk gets no `slept_at` and no `graph_adopted_at`.
- **Contradictions:**
  - `replacement` and `correction` applied post-hoc;
  - an older candidate never overrides a newer memory;
  - several accepted decisions means no change;
  - a target revision changed between the model call and the write is skipped;
  - forgotten competitors are never restored;
  - `asOf`/`knownAsOf` before the sleep still see the old state;
  - harvested scope is respected.
- **Clusters:** a run is started or reused, the 30-minute follow cap applies, cancelling sleep
  leaves the cluster run alone, and `sleep.clusters=false` skips the stage.
- **Scheduler** (with an injectable `Clock`, not a test seam on public API):
  - each due-gate condition, and the idle gate;
  - one automatic sleep daemon-wide, and choosing the profile with the most never-slept memories;
  - waking early on activity, after which the profile is still due at the next idle window;
  - startup recovery marks `running` rows `interrupted`.
- **REST:** 202/409, status reasons, run history, `sleptAt` on memory responses and export.
- **CLI:** run, `--limit`, `--dry-run` and attach-on-409, against a localhost HTTP stub.
- **Config:** old `pieria.reminiscence.*` keys honoured with a warning; profile overrides overlay
  the global defaults.
- **Console:** icon present only with `sleptAt`, tooltip text format, header button disabled while
  running.
- `./gradlew test` passes. Native compile and deploy are left to the owner.

## 7. Acceptance criteria

1. `pieria sleep` on a profile with never-slept memories completes a `sleep` task. Every covered
   memory shows `sleptAt` equal to the run start, and `GET /sleep` reports zero never-slept.
2. With defaults, an idle daemon starts an automatic sleep for a profile that is due within one
   poll interval. Activity during the run stops it at the next chunk boundary, and it resumes at
   the next idle window.
3. A contradiction that ingest missed because of the 3-second limit is resolved by sleep. The old
   revision stays in `/memories/{id}/history`.
4. Nothing named `reminisce` remains in the CLI, REST API, console or README. Onboarding and harvest
   graph passes still work.
5. The console shows the moon icon with a "Slept …" tooltip on slept memories only.

## 8. Calls made without the owner (check these)

- Defaults: budget **500**, interval **20 h**, at least **25** new memories, idle **15 min**, poll
  **5 min**, auto **on**, clusters **on**.
- Automatic runs take the **newest** never-slept memories first. On-demand runs take **all** of
  them.
- Contradiction re-check is a sleep stage. Supersession keeps history, so no memory is removed.
- An automatic run **yields to user activity**. A manual run never yields.
- The cluster schedule is folded into sleep and its CLI/REST removed.
- One release of fallback for `pieria.reminiscence.*` property keys.
- The console "Sleep now" button lives in the Memories page header.

## 9. Risks

- **Post-hoc conflict application (D4)** is a new write path into the bi-temporal store. It gets
  its own focused tests, and should land behind the rest of the stage so it can be reviewed in
  isolation.
- **Clusters on by default** turn on large-model synthesis for profiles that never opted in. On
  Anthropic or OpenAI this costs money; on local Ollama it costs GPU time. The 30-minute follow cap
  and `ClusterWorker`'s own slice limits (100 seeds, 10 publications, 30 min) bound a single night.
- **A first manual sleep on a large profile** (about 6,000 memories, roughly 3,700 eligible facts)
  is a long run. It is cancellable and resumable, and `--dry-run` shows the size first.
- **The existing backlog** (every memory is never-slept at deploy) makes each profile due at once.
  Automatic runs then drain it newest-first, 500 per day. A manual `pieria sleep` clears it in
  one go.
- **Idle detection** is daemon-wide. A user who works continuously for days never gets an automatic
  sleep. `GET /sleep` reports the reason, and on-demand runs cover this case.
