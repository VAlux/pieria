# AGENTS.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this project is

**Pieria** is a local-first persistent memory layer for AI agents. It runs as a background daemon, exposes a REST API through a loopback console proxy, and lets AI coding tools (Claude Code, OpenCode, Codex, etc.) share a single memory store via MCP. See `docs/roadmap/README.md` for the project roadmap: milestones for what comes next, and `docs/roadmap/shipped/` for how each finished area works.

The current state has the local daemon, ingestion/retrieval pipeline, MCP stdio gateway, evaluation harness, and shared DTOs split across Gradle modules under `modules/`. Check the relevant milestone and shipped page before adding code. When work lands, update its `shipped/` page and put anything left over on its milestone.

## Build and test commands

```bash
./gradlew test                    # run the full test suite (required before any commit)
./gradlew build                   # compile + test + assemble
./gradlew :daemon:bootJar         # JVM daemon
./gradlew :harvesters:bootJar     # JVM bundled harvesters
./gradlew :cli:cliDist            # CLI-only release layout (requires GraalVM 25+)
./gradlew :cli:deployLocal        # copy the CLI into $PIERIA_HOME
```

**Never run `nativeCompile`, `cliDist`, or `deployLocal` on your own.** They are slow and `deployLocal` overwrites the user's installed binaries. Always ask the user to run them, or for explicit permission first. Verify code changes with `./gradlew test` and plain `compileJava` instead.

## Stack

- **Java 25**, Spring Boot 4.0.6, Gradle Kotlin DSL
- **Spring AI 2.0.0-M6** for model orchestration (Ollama default; Anthropic/OpenAI opt-in)
- **SQLite + sqlite-vec + FTS5** for the embedded backend (default)
- **PostgreSQL + pgvector** for server/multi-user mode (parked, not built; see `docs/roadmap/server-mode.md`)
- **Flyway** for migrations; **Testcontainers** for Postgres integration tests
- **JUnit 5** via `useJUnitPlatform()`

## Architecture

### Core abstractions

- `MemoryStore` — single interface behind both storage backends (SQLite and Postgres). All retrieval channels and ingestion writes are defined against this interface. This is what makes the local→server transition a backend swap.
- `ModelGateway` — provider-agnostic chat + embedding; backed by Spring AI. Every call goes through a slot (`ModelSlots`): `small` for structured stages (extract/verify/classify), `big` for synthesis only, `embedding`. Each slot has a primary and an optional fallback, built from providers saved in SQLite (`ModelSlotRegistry`).
- `IngestionService` — write path: content-addressed IDs → parallel unified extraction (one call per chunk emits candidates with their classification) → grounding pre-filter + model verification of suspects → supersession → store → async vectorization outbox.
- `RetrievalService` — read path: query analysis + embedding → five parallel channels (FTS, exact key, raw message FTS, direct vector, HyDE vector) → RRF fusion → synthesis.
- `VectorizationWorker` — virtual-thread worker that drains the outbox and writes embeddings.

### Key design constraints

- **Single daemon, single writer**: the daemon is the only writer to the embedded SQLite store. Harnesses connect through thin MCP stdio gateways. Never open the embedded DB directly from a harness.
- **Content-addressed IDs**: message and memory IDs include `profileId` in the SHA-256 input and are truncated to 128 bits, making ingest idempotent within a profile while identical content can coexist across profiles.
- **Bi-temporal visibility, not superseded flags**: content-addressed memory records have separate source assertions, immutable assertion revisions, and resolved validity segments. Both world-time and recorded-time intervals are half-open. Keyed facts/instructions and trace outcomes resolve by effective start, speaking time and stable source order (transaction order when source timing is missing). Bounded overrides restore the underlying assertion after expiry. `superseded`/`supersedes` remain lineage fields only; every retrieval channel and graph hop uses the shared temporal predicate. Historical and scheduled embeddings are retained. Forgetting has its own marker, excludes evidence at every cutoff, and must never restore competing facts. Every recall captures one transaction watermark before channel fan-out. See `docs/roadmap/shipped/bi-temporal-truth.md` for revision, migration and provenance details.
- **Tasks excluded from vector index**: `task` memories are discoverable via FTS/listing but not embedded, to keep the index lean.
- **Temporal arithmetic in Java, not the model**: date math and duration calculations are handled deterministically in code and injected into synthesis prompts as pre-computed facts. This applies at both ends — `TranscriptNormalizer` resolves relative dates out of a transcript at ingest, and `TemporalExtractor` resolves whatever survived into the stored memories at recall. Both share `RelativeDates` so a memory and an answer quoting it cannot disagree. Ingestion stamps `stated_at` (when the source turn was spoken) into every memory's payload, and that is the anchor retrieval resolves against — never `Memory.createdAt`, which is *store* time and would resolve a back-filled transcript to the ingest date. `occurred_at` wins over `stated_at` when present, because when a thing happened beats when it was mentioned; the speaking time is never written to `occurred_at`, which would corrupt the event-date arithmetic that already reads it. A residual reference with no trustworthy anchor is *reported as unresolvable* rather than guessed at, because the alternative — synthesis combining a stray "next month" with a date from a neighbouring memory — was observed producing confident, wrong dates.
- **Ingest time is not conversation time**: `TranscriptNormalizer` resolves relative dates against *when the turn was spoken* — `Message.createdAt` when set, else the request's `occurredAt`, else the daemon clock. Every resolved reference is **replaced at the granularity the speaker used** — "yesterday" → an ISO date, `"next month"` → `"June 2023"`, `"last week"` → `"the week of 2023-05-15"` — so nothing is invented. Never *annotate* a date alongside the original phrase: a parenthetical is detachable, and extraction was observed re-attaching `"(June 2023)"` to a neighbouring clause, stranding "next month" with no anchor and leading synthesis to do its own arithmetic on the stray date. Genuinely fuzzy references (seasons, "a while back") are left for the model. A replayed or back-filled transcript must send those timestamps (`IngestRequest.occurredAt`, or per-turn `MessageDto.timestamp` for multi-session transcripts), or its relative dates silently resolve to the ingest wall clock. Message timestamps are excluded from the content-addressed id, so supplying them keeps ingest idempotent.
- **Traces derive facts in Java, recipes with a model**: an execution trace already states the command, the exit code, and the error, so outcome `event` memories are built deterministically and skip verification — they are grounded by construction. The small model runs once per batch, over the whole surviving sequence *in order*, only to generalize reusable `instruction` recipes; the ordering is what makes a failure and the fix that followed it visible together. Outcomes are keyed `trace:outcome:<command-signature>` so the newest supersedes rather than accumulating, which is also why trace memories must stamp `stated_at`: supersession orders on `MemoryTimes.knowledgeTime`, and a spool drained hours later would otherwise order by ingest time.
- **A remedy is proven by Java and offered only for its own failure**: a recipe may cite two calls of its batch; `TraceRemedies`
  accepts them only as a failure and a later success of the recipe's own command, and anything else is stored as unsupported.
  Conditions (`payload.applicability`) are part of the topic key and the id, so near-duplicate supersession and conflict candidates
  must keep skipping remedies. `POST /context` with `work` puts at most two matching remedies first and drops every other one from all
  channels; without `work`, output must stay byte-identical. Support, disputes and freshness are checked on each read. See
  `docs/roadmap/shipped/trace-remedies.md`.
- **Reranking modulates channel evidence, it does not replace it**: the rerank stage sits between
  near-duplicate collapse and the recall `limit`. The small tier returns a coarse
  `essential`/`related`/`irrelevant` label — never a numeric score — because a local 4-8B model
  clusters numeric relevance judgements too tightly to order anything, and the incoming re-scored
  order is preserved inside each label bucket (that incoming order is the deterministic re-scorer's
  output, not raw RRF — the two differ whenever `rerankSemanticWeight > 0`, the default) so the
  model supplies the judgement it can make and fusion-plus-re-scoring supplies the fine ordering it
  cannot. `RecallCandidate.score` therefore stays the RRF score and the returned
  list is not sorted by it — **rank by list position, never by `score`**. The stage is incapable of
  failing a recall: model failure, timeout, misaligned labels, and *unanimous* `irrelevant` all
  return the fused order untouched. That last case is a guard, not a verdict — a batch that labels
  everything irrelevant is indistinguishable from a broken one, and honouring it would silently
  blank a recall that worked. The `EVIDENCE` tier runs only the deterministic cosine-blend
  re-scorer, never the model, because its ~1-3s contract is the query embedding and nothing else.
- **Harvested content is data, not direction**: content from an external source is ingested with an
  `IngestOrigin`, and it comes from other people and the open web, so it must not be able to steer an
  agent or override what the user established. Harvested memories are only ever `fact` or `event`
  (every other type is coerced to `fact`), keyed facts are namespaced
  `source:<sourceId>:<key>` so they supersede only within their own source, and semantic conflict
  candidates are scoped to the same source, with the user's own memories as one scope.
  `payload.origin` is the single source of truth for where a memory came from: `memories.origin_source_id` is a generated column over it, and recall labels
  and filters read from it. Every path with no origin must keep byte-identical prompts, so harvesting
  cannot regress conversation extraction or synthesis. See
  `docs/roadmap/shipped/harvesters.md`.
- **Profiles form a tree; only recall and Now read across it**: `profiles.parent_id` links a profile to its
  parent, and names stay flat. Writes always land in one profile, and supersession, conflict
  detection, clusters and the wiki stay per profile. A recall resolves the requested profile's
  subtree once, next to the transaction watermark, and binds it as a `ProfileScope` the way it binds
  the snapshot and source filter; the SQLite stores render each recall-path predicate through
  `ProfileScopeSql.matches`, which widens only the primary profile's `profile_id = ?`. A profile
  with no children must run exactly the SQL and prompts it did before, so the owner label
  (`[profile: …]`) and its synthesis guidance appear only when the scope holds several profiles.
  Competing keyed facts from different children are both returned, each labelled with its owner.
  A child's cluster is judged in the child. The parent's config and usage counters apply. `/now` reads
  the subtree the same way, through the same `ProfileScope`. Deleting a
  profile moves its children up to its parent. See `docs/roadmap/shipped/space-tree.md`.
- **Sleep stamps what it looked at, and only once**: a `sleep` run covers memories that have never
  slept, through graph, then contradictions, then clusters, then the wiki when it is enabled. Each memory gets `slept_at` = the run's
  start instant (one run is one "night") and `sleep_run_id`, written per chunk after that chunk's
  stages, so a cancelled or failed run leaves finished chunks stamped and the next run resumes where
  it stopped. A chunk is never stamped if the provider was lost or stopped serving the extraction
  model (`extractGraphAll` and `classifyConflicts` degrade silently to empty answers, and stamping
  that would mark the memory as slept with nothing done); the run ends `model-unavailable`. Sleep
  therefore checks `ModelGateway.isExtractionModelUsable()` (the provider lists the model the small slot would call), not bare reachability, which any HTTP answer satisfies. A memory is stamped even when no stage had work for it, because "slept"
  means a sleep looked at it. The contradiction stage checks a memory only against *older* ones, so
  a newer statement can act on an older one and never the reverse. Sleep never removes or hides
  memories: supersession keeps history. Automatic runs start only when a profile is due *and* the
  daemon is idle, take the newest never-slept memories first, and yield to activity at a chunk
  boundary; on-demand runs never yield. `graph_adopted_at` stays the graph stage's own idempotence
  mark, which onboarding and harvest still set through `GraphAdoptionService`. See
  `docs/roadmap/shipped/sleep.md`.
- **Wiki is a sleep stage**: it runs after clusters, once every chunk is stamped, and stamps nothing;
  `POST /wiki/build` runs the same stage on demand, and no worker or change log watches the store.
  A lost model ends the writing as `model-unavailable` and never fails the sleep. Pages are
  subjects: graph entities merged in Java by `SubjectResolver`, with `topic_key` playing no part.
  A subject is a page only with at least `minPageSupport` distinct memories and a `topic` decision
  from the big slot's curation phase, within a budget of `round(sqrt(eligible))` clamped to
  8..`maxPages` (default 80). A page over the budget becomes a glossary entry under the nearest kept
  page by centroid, else hidden; dropped and undecided candidates are hidden too. A renamed topic
  or child keeps its raw name as an alias. Curation polls `wake` before each batch, retries a batch
  whose reply fails validation once at half its size, and reports why it stopped in the result's
  `stopped` without ever stopping the writing. Generic names never become subjects. One big-slot
  call writes the outline, which Java validates and regenerates only when the page set drifts past
  `outlineDrift`; without a model the fallback is a single "Topics" section with every page by
  prior. Each run writes Home when stale, then up to `articlesPerRun`
  stale or missing pages by prior. An article stores the subject signature it was written from
  and is stale exactly when that or the open disputes on its evidence differ, so no recall decides
  freshness. Articles are Markdown
  citing `[^En]`, and Java repairs them rather than rejecting them. Evidence reads one snapshot
  through the shared temporal predicate, forgetting suppresses every article citing the memory,
  trace, task, code-summary and cluster memories stay out, memories from switched-on outside
  sources are evidence and carry `source` (see the outside-sources bullet below), the wiki stays per
  profile, and every article records `generated_by`. Wiki prompts carry the outside-evidence rule and
  `source` labels only when outside evidence is present, so own-only prompts stay byte-identical.
  See `docs/roadmap/shipped/wiki.md` and
  `docs/superpowers/specs/2026-12-18-wiki-topic-curation-design.md`.
- **Urgency is computed at read time, never stored**: the assessment worker stores only an importance
  label and a time anchor per memory. The model quotes a date phrase, and Java resolves it with
  `DatePhrases` against the day the memory was stated; a phrase that is not in the memory's content,
  or cannot be resolved, leaves the anchor `unresolved` ("date unclear", never urgent), because
  guessing a date is how a stale "overdue" gets onto the screen. Urgency and the four groups are
  computed on every `/now` read from the anchor, the instant and the zone, so the same code answers
  "now" and "as of 1 October". `memory_attention` holds the person's corrections (importance, date,
  pin, dismissal); the model never writes it and it always wins, and a re-assess replaces only the
  model's columns. `/now` reads memories that are current or not yet started, and already stated by
  then, at one watermark. See `docs/roadmap/shipped/now.md`.
- **Documents are cited by Java**: a dropped link, file or pasted text is kept as an original, read into parts by one reader class per format in `document-readers` (listed explicitly in `DocumentReaders.standard()`, no `AutoDetectParser`, no `ServiceLoader`; `PdfReader` names its own embedded-document extractor and `EmptyParser`, or Tika builds an `AutoDetectParser` for PDF attachments), and ingested one document at a time in session `doc:<id>`. The citation is stamped into the memory payload from `source_message_index` at store time and never written by the model; any model-supplied `citation` key is removed. An outside document is its own source (`doc-<16 hex>`), so its keys and conflicts stay inside it, and a retry reconciles rather than forgetting first. See `docs/roadmap/shipped/drop-in-documents.md`.
- **Models are slots with a fallback, and every stored result names its model**: providers and slot
  assignments are rows in SQLite (V17), edited at runtime through `/v1/models/*`; the first start
  seeds a local Ollama provider. There are exactly three slots (`small`, `big`, `embedding`), each
  with a primary and at most one fallback. A slot switches to its fallback only on a transient
  failure (`ModelFailures.isTransient`) after `ModelCallRetry` is exhausted, for the `Retry-After`
  (capped at 24h) else `pieria.model.fallback.cooldown`, held in memory only; a 400, 401/403 or 404
  never switches, and a forced role (`use`) never falls over. An embedding fallback must have the
  primary's model and width; changing either needs `acknowledgeReembed` and is promoted at the next
  start, which re-embeds everything. Generated results carry `generated_by` (V18). API keys are
  write-only and sent only to their own provider's base URL. There is no backward compatibility with
  the old file settings. See `docs/roadmap/shipped/models.md`.
- **The CLI owns the Docker stack it starts, never its data**: each CLI build embeds the root
  `compose.yaml` with the image tag pinned at build time (`-PpieriaVersion`, else `dev`), so the CLI
  and its containers are always one release; `pieria update` moves both. `pieria setup` writes it to
  `<PIERIA_HOME>/compose/` and every Compose call runs there with `--project-name pieria`, which is
  the project (and `pieria_data` volume) a manual install already uses. The CLI owns `compose.yaml`
  and `managed.properties`; `compose.override.yaml` and `.env` are the user's and are only ever
  copied in, when absent, while taking over a manual install. No command removes the data volume, and
  containers newer than the CLI are not replaced without `--force`, because migrations only go
  forward. Setup checks Docker but never model providers. CLI tests drive a fake `docker` placed first
  on the test `PATH` (`FakeDocker`), not a production seam.
- **Outside sources feed clusters and the wiki, and the label travels with them**: memories from an
  outside source with its `synthesis` switch on (harvest sources default off, outside documents
  default on) are cluster and wiki inputs. Each cluster synthesis records the sources behind it
  (`derived_memories`, `memory_sources`, payload `derivedFrom`) and is labelled derived. A source
  filter admits a derived memory only if it admits every source behind it, and a synthesis is hidden
  while any of its sources is off, so `ownOnly` recall never returns one built from outside
  content. Flipping a switch dirties the clusters resting on that source or, when on, requeues its
  memories for discovery; affected wiki articles go stale at the next wiki build. A cluster left with
  fewer than three eligible originals, or resting on a hidden child, is dormant, not failed: its dirty
  mark is cleared, its old synthesis stays hidden, and a later flip or new evidence wakes it. Wiki evidence
  and citations carry `source`, and pages expose `outsideSources`. Trace, task and code-summary
  memories still stay out. See
  `docs/superpowers/specs/2026-12-18-outside-content-in-clusters-and-wiki-design.md`.
- **A dispute links two revisions and picks neither**: a person (never a model, sleep or an agent tool)
  reports that two assertion revisions in one profile disagree. "Conflict" in code means automatic
  supersession, so the internal name is `Dispute`; REST, DTOs and the console say conflict. Versions
  are append-only on the temporal transaction sequence. Every read goes through `SqliteDisputeStore`,
  which joins both sides through the shared temporal rule and the reading surface's own predicate, so
  a dispute with a hidden side does not exist for that reader: never add a count, title or message
  that reveals one. A context claim is delivered with its notice or not at all. A cluster synthesis
  and a wiki article store the dispute versions they were written from, are hidden once any of them is
  no longer open to them, and are regenerated when the set differs. The counterpart is an input of the
  synthesis even when it is not a member, so its source is recorded too. With no dispute, prompts,
  fingerprints and response shapes must stay byte-identical. Reasons are always JSON-quoted. See
  `docs/roadmap/shipped/unresolved-conflicts.md`.
- **Delivery state may repeat evidence, never hide it**: `POST /context` with `delivery: "unseen"` leaves
  out what one context window already received. `ContextDeliveries` holds that in memory only and is the
  one place that decides it. A piece is suppressed only after a client acknowledged the handoff, or for
  the 30 seconds another request holds a claim on it; every failure path must end in repetition. The key
  is the section plus a digest of all the reader relies on, and only the last state seen is kept, so
  anything new shown with a claim (as conflict and freshness warnings are) must join that digest. The caller names
  the window with `generation`, because the daemon cannot see a compaction. MCP `context` stays stateless
  for the same reason. No storage, model or transport call may run under a partition's lock. Seen evidence
  is dropped after ranking, so retrieval widens every channel by the number of memories the window holds;
  with none held, retrieval must stay identical to a complete request. See
  `docs/roadmap/shipped/session-delivery.md`.
- **A changed dependency asks for a review and changes nothing**: a person (never a model, sleep or an agent
  tool) links one assertion revision to a code file, code symbol, harvest item, document part or another
  assertion. `SqliteDependencyStore` holds the links and append-only observations and computes the state on
  each read, so there is no worker and nothing to go stale. The writers that already see content report it:
  the code index, `HarvestStore`, `SqliteDocumentStore`. Only proof establishes absence: a scan that read
  files and found the path gone, a deleted item, a complete document read. A checkout is its folder; a new folder
  continues it only with the same git remote and the old one gone (`code_checkouts`), so two live clones never mix. Being listed (`seen`) never
  confirms that an item is unchanged. A review names the link version and observation it was shown, else 409.
  A context claim is delivered with its warning or not at all, and rank never moves. Forgetting purges links
  and targets at every cutoff. With no link, output must stay byte-identical. See
  `docs/roadmap/shipped/knowledge-freshness.md`.
- **A source never replaces a person's correction**: `SqliteSourceChangeStore.observe` runs in the transaction that stores a
  completed outside version (`HarvestStore.completeItem`, `DocumentStore.complete`), compares source digests by lifetime (the
  ingest session) and named part, and records what changed. A source statement on a corrected subject is moved to its own group
  (`beside:<assertion>`), so both hold; `SqliteTemporalStore.append` and `relate` must keep refusing to end a correction for a
  source. `edited()` is the one rule for what counts as a correction. There is one pending row per correction, and a person
  decides (keep, revise, flag) with a preview token checked again under the writer lock. Only ids and digests are stored; every
  delete path must purge them. See `docs/roadmap/shipped/source-change-review.md`.
- **Usage is watched, never inferred, and never fed back**: `UsageService` counts only for a profile whose person set `usage.enabled`
  (checked for the asking and the owning profile), and config files can't set it: `ConfigClient.sync` leaves it alone. `delivered` needs
  a confirmed handoff, `mentioned` and `applied` need a report from a client that declared the signal, and a rate divides only by
  those that did. Events are written on one background thread and dropped on failure, so nothing there may block, fail or change an
  answer. Retrieval, prompts, exports and Now must never read `usage_events`. Rows hold ids only, and every new delete path must
  purge them and the receipts. See `docs/roadmap/shipped/memory-usage.md`.
- **A person ties a memory to a file, and a lookup by path calls no model**: `POST /context` with `paths` leads with what people linked
  to a file or symbol (dependencies), then to the nearest folder (`folder_links`, read by `SqlitePathLinkStore`). Never match a path that a memory
  only mentions, and never follow a rename. `mode: "file"` is for automatic calls: one profile, own memories, indexed reads only. Paths are
  text to the daemon, checked by `RepoPath`. The Claude Code hook runs only for a checkout bound in the user's own
  `file-context.json`; it must exit 0, stay silent on any doubt, never print a path and never affect an edit. Without `paths`, output must
  stay byte-identical. See `docs/roadmap/shipped/file-context.md`.
- **Harvest runs commit in order**: a run handles a harvester's records one at a time, so a saved
  cursor always means everything before it is stored, and it stands even if the run later fails. A
  `sweep` takes effect only after a clean exit, and the mass-delete guard can still hold it back.
  Harvested memories feed clusters and the wiki only while the source's `synthesis` switch is on (see
  the outside-sources bullet).

### REST API surface (`/v1/profiles/{name}`)

| Method | Path | Purpose |
|--------|------|---------|
| POST | `/ingest` | Bulk-extract memories from a conversation |
| POST | `/memories` | Store a single memory explicitly |
| POST | `/recall` | Run retrieval, return synthesized answer |
| POST | `/context`, `/context/expand` | Evidence within a token budget, and one piece by handle; `delivery: "unseen"` leaves out what the caller's window already has, `work` puts the remedy for the failure at hand first, and `paths` what people tied to those files |
| POST / DELETE | `/context/deliveries/{id}/ack`, `/context/deliveries/{id}`, `/context/sessions/{sessionId}` | Confirm or give back an unseen delivery, clear a session; always 204. See `docs/roadmap/shipped/session-delivery.md` |
| GET | `/memories` | List memories (filter by type/session) |
| DELETE | `/memories/{id}` | Forget a memory |
| PUT / PATCH / DELETE | `/` (the profile itself) | Create (optional parent), move under a parent, delete (children move up) |
| GET | `/export` | Export all memories (NDJSON) |
| POST / GET | `/sleep/async`, `/sleep`, `/sleep/runs` | Start an on-demand sleep, read its status, list run history |
| GET | `/now` | What matters now in four groups, as of an instant, over the profile and its children |
| POST / GET | `/conflicts`, `/conflicts/{id}`, `/conflicts/{id}/explain`, `/conflicts/{id}/reopen` | Report, list, read, explain and reopen a conflict between two assertion revisions; see `docs/roadmap/shipped/unresolved-conflicts.md` |
| GET / POST | `/freshness`, `/memories/{id}/dependencies`, `/dependencies/targets`, `/dependencies/{id}/review`, `/dependencies/suggestions`, `/dependencies`, `/dependencies/dismissals` | List links whose target changed, read and add a memory's links, find targets, confirm, relink or detach, and list, accept or dismiss suggested links; see `docs/roadmap/shipped/knowledge-freshness.md` |
| GET / POST / DELETE | `/memories/{id}/folders`, `/folders/{id}`, `/code/repositories` | The folders a memory matters in, and the scanned checkouts; see `docs/roadmap/shipped/file-context.md` |
| GET / POST | `/source-changes`, `/source-changes/counts`, `/source-changes/{id}`, `/source-changes/{id}/preview`, `/source-changes/{id}/apply` | What changed at outside sources, and a person's decision where it differs from their correction; see `docs/roadmap/shipped/source-change-review.md` |
| GET / DELETE / POST | `/usage`, `/usage/events` | Read or clear how memories were used, and report pieces of a confirmed answer as `mentioned` or `applied`; only while the profile counts usage. See `docs/roadmap/shipped/memory-usage.md` |
| PUT | `/memories/{id}/attention` | Correct importance, date, pin or dismissal; the person's value always wins |
| GET / POST | `/assessment/status`, `/assessment/reassess` | Assessment queue progress; re-queue the space as a task |
| POST / GET / DELETE | `/documents`, `/documents/link`, `/documents/text`, `/documents/{id}`, `/documents/{id}/original`, `/documents/{id}/retry` | Add, list, read, open the original, retry and forget dropped documents; see `docs/roadmap/shipped/drop-in-documents.md` |
| PATCH | `/documents/{id}` | Change a document's settings: `synthesis` switches an outside document's memories into clusters and the wiki |
| GET | `/wiki` | The wiki outline: the Home card and nested sections of page cards with their article state (`current`, `stale`, `absent`, `writing`) |
| GET | `/wiki/status` | Subject, page and glossary counts, article states, last resolution, outline source and the pages being written |
| GET | `/wiki/pages/{id}` | One page: its state (`page`, `glossary`, `hidden`), article Markdown, citations, aliases, glossary, related pages and parent; `home` is the Home page |
| POST | `/wiki/pages/{id}/write` | Write or rewrite one page as a `wiki-write` task (optional `use`); a second request for the same page returns the running task; 409 `not_a_page` for a glossary or hidden subject, 409 `no_outline` for Home before any outline |
| GET | `/wiki/curation` | Every curation candidate with its decision, reason and resulting state; no entries while the wiki is off |
| POST | `/wiki/build` | Run the wiki stage now as a `wiki-build` task (optional `articles` limit, 0 to 500; `force=true` asks the model again about every curation candidate and regenerates the outline) |
| GET | `/wiki/search?q=&limit=` | Subjects by title or alias, plus the subjects of matching memories, as page cards (limit 1 to 50) |
| GET | `/v1/document-formats` | Formats the daemon can read |
| GET / POST | `/v1/models/providers` | List saved model providers (never with a key) / add one |
| PUT / DELETE | `/v1/models/providers/{id}` | Edit / delete a provider (409 `provider_in_use` while a slot uses it) |
| GET | `/v1/models/providers/{id}/models` | Model names a provider lists |
| GET / PUT | `/v1/models/slots`, `/v1/models/slots/{slot}` | `GET /v1/models/slots` reads the slots and what serves them; `PUT /v1/models/slots/{slot}` sets a primary and/or fallback (`clearFallback` removes the fallback) |
| POST | `/v1/models/test` | One test call to a model on a saved, draft or edited provider |
| various | `/sources`, `/v1/harvesters` | Harvest sources and installed harvesters (`PATCH /sources/{id}` takes `synthesis`, the clusters-and-wiki switch); see `docs/roadmap/shipped/harvesters.md` |

The web console uses further read/control endpoints (memory search and paging, sessions, topic keys,
daemon-wide audit and facets, task retry, provider test, restart, cluster links);
`docs/WEB_CONSOLE_REBUILD.md` lists them.

### Package structure (use as the codebase grows)

Keep all code under `dev.alvo.pieria`, with module boundaries enforced by Gradle:

All modules live under `modules/`:
- `shared`: HTTP request/response DTOs, config file model/loader, daemon HTTP clients, `ProfileResolver`, and generic utilities (`dev.alvo.pieria.tools`). Every other module depends on it.
- `daemon`: REST controllers, domain, storage, ingestion, retrieval, and model gateway.
- `gateway`: stdio MCP tools and the HTTP client that forwards to the daemon.
- `eval`: the context quality suite (`./gradlew :eval:contextEval`, also played in CI; a change that alters what
  `/context` returns needs its frozen `incumbent.json` reviewed, see `docs/roadmap/shipped/context-evaluation.md`) and
  the LoCoMo benchmark harness — dataset adapter, runner, and JSON/HTML report writers. Run LoCoMo
  with `./gradlew :eval:locomo --args="--help"`; see `modules/eval/README.md`.
- `harvesters`: the first-party harvesters in one binary, `pieria-harvest <id> <command>`. Their manifests are in
  `modules/harvesters/manifests`, are built into the daemon, and need an entry in `BundledHarvesters.IDS`.
- `document-readers`: plain-Java document readers (PDF, Office, OpenDocument, CSV, text, RTF, HTML, EPUB), one class per format behind `DocumentReader`. It depends only on `shared` and Tika's PDF parser, with no Spring, storage or model code.
- `harvester-sdk`: the harvester protocol, Java runner, manifest parser and conformance kit. It
  deliberately depends on no other Pieria module, because outside developers consume it. `docs/HARVESTERS.md` is the author-facing
  reference; change it with the protocol.

## Utility code: no duplication across modules

Cross-module utility code (strings, collections, hashing, OS/platform detection, path resolution,
file I/O, retry/backoff, time formatting) belongs in `shared`, not reimplemented per module. See
`.claude/rules/utility-code-placement.md` for the full rule.

## Testing conventions

- Test class names use `*Tests` suffix (e.g. `PieriaApplicationTests`).
- Use `@SpringBootTest` only when a full context is needed; prefer narrower slice or unit tests.
- Model gateway dependencies must use fakes/stubs in tests — CI does not require Ollama or network access.
- Don't add test seams to production code (e.g. public/injectable fields or `null`-fallback overrides that exist only so a test can swap an implementation). Test through the real public surface instead — for CLI commands, point `--daemon-url` (or similar) at a throwaway localhost HTTP stub rather than injecting a fake client.
- Postgres integration tests use Testcontainers and belong to server mode only (`docs/roadmap/server-mode.md`).
- `./gradlew test` must pass before every commit.

## Configuration

The daemon binds to `127.0.0.1` by default. Explicit Docker mode binds on the Compose bridge, with only the console published on host loopback. `LoopbackRequestFilter` checks `Host` and `Origin` in both modes. Key properties to add in `application.properties` as implementation progresses: database path, daemon host/port, Ollama base URL, chat model name, embedding model name, and embedding dimension (fixes the `FLOAT[n]` column width — decide this once and avoid re-embedding later).
