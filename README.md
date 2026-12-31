# Pieria

**A local-first, persistent memory layer for AI agents.**

[![release](https://github.com/VAlux/pieria/actions/workflows/release.yml/badge.svg)](https://github.com/VAlux/pieria/actions/workflows/release.yml)

> *Pieria* — the region at the foot of Mount Olympus that was the mythic home of the
> Muses and the site of the Pierian spring, the classical metaphor for the source of
> knowledge and memory.

Pieria gives your AI coding tools a shared, long-lived memory. You install it once, it
runs the daemon and console in Docker Compose, and every MCP-capable agent on your machine —
Claude Code, OpenCode, Codex, and others — reads and writes the same memory store. What
one tool learns, the next one already knows.

It runs entirely on your own machine. No cloud account, no API key, and no network
round-trip are required for a recall: the default setup pairs an embedded database with a
local model runtime (Ollama). Any OpenAI-compatible endpoint works — LM Studio, llama.cpp,
vLLM, OpenRouter, OpenAI, Azure OpenAI — and a multi-user server mode is opt-in, the same
code with a different backend.

---

## Why Pieria

AI agents forget everything between sessions, and their context windows fill up. Pieria is
the durable memory that survives compaction and restarts:

- It **extracts** durable knowledge from agent conversations — facts, events, instructions,
  and tasks — instead of forcing the agent to keep everything in context.
- It **deduplicates and supersedes** memories so the store stays accurate as it grows,
  rather than accumulating stale or contradictory entries.
- It **retrieves** the relevant subset on demand through fused multi-modal search, and
  returns a synthesized natural-language answer.

## Features

- **Local-first & private** — runs offline by default; nothing leaves your machine.
- **Shared across tools** — one memory store serves every MCP harness simultaneously.
- **Structured memory** — every memory is classified as a `fact`, `event`, `instruction`,
  or `task`, with per-type fields.
- **Smart ingestion** — content-addressed IDs make ingest idempotent; parallel extraction,
  verification, classification, and supersession keep the store clean.
- **Multi-modal retrieval** — seven parallel channels (memory full-text search, exact key
  lookup, raw-message search, direct vector, HyDE vector, symbol search, and graph
  traversal) fused with weighted Reciprocal Rank Fusion.
- **Knowledge graph** — ingestion extracts entities and relations alongside memories, so
  recall can traverse from a first-wave hit to what it's connected to.
- **Drop in documents** — add a link, a file or pasted text from the console; the original is kept and every memory it yields cites the page, slide, sheet or section it came from.
- **Sleep** — while the daemon is idle it goes back over new memories, adds missing graph links,
  re-checks contradictions without ingest's time limit, and refreshes clusters.
- **Now** — a background worker judges every memory's importance and finds any deadline or
  scheduled date in it. The console opens on Now, which groups memories as important and urgent,
  important, urgent, and neither, and `pieria now` prints the same view. Urgency is worked out
  from the date every time you look, so it never goes stale, and your corrections always win.
- **Code intelligence** — `pieria onboard --source-code` builds a tree-sitter symbol and
  call graph over Java, Kotlin, Scala, JavaScript/TypeScript, SCSS, Python, Go, Rust, Ruby, PHP,
  C#, C/C++, and Swift, making the codebase itself a
  retrieval channel.
- **Tunable recall cost** — three inference tiers (`evidence`, `analyzed`, `synthesized`)
  trade latency and model calls against answer richness, per call or per profile.
- **Deterministic temporal reasoning** — date math is computed in code, not guessed by a
  model.
- **Vendor-neutral & exportable** — your memories export to NDJSON; swap model providers or
  scale up to a shared Postgres server without a rewrite.

## How it works

```
  Agent harnesses ──► MCP stdio gateways ─┐
  (any MCP harness)    (thin clients)     │
                                          ├─► Local daemon ──► Embedded store (SQLite + vec + FTS5)
  pieria CLI ─────────────────────────────┘  (binds 127.0.0.1)  └─► Models (Ollama, default)
  (onboard / config / tasks)
```

A single background **daemon** owns the embedded database and pipelines and binds an HTTP
API to `127.0.0.1`. Each harness launches a tiny **MCP stdio gateway** that forwards tool
calls to the daemon. Because the embedded database is single-writer, funnelling every
harness through one daemon both avoids write-lock contention and delivers the shared-memory
goal. The `pieria` CLI is a third, short-lived client of the same HTTP API.

The daemon runs two pipelines over a pluggable storage backend:

- **Write path (ingest):** conversation → normalize → chunk → parallel unified extraction
  (memory plus classification) → verification against the source chunk → optional correction
  reclassification → graph extraction → conservative semantic conflicts → temporal assertion resolution → store → async
  vectorization. The call returns before vectorization completes; a virtual-thread worker
  drains the outbox.
- **Read path (recall):** query analysis + embedding → parallel retrieval channels →
  weighted RRF fusion → deterministic temporal facts → synthesis.

Long-running work (onboarding, code indexing, sleep, async ingest) is submitted as a
**daemon task** and polled — `pieria task list` shows what's in flight. Progress is reported only
as an ordered `lanes` array. Each lane has a stable name, state (`QUEUED`, `RUNNING`, `WAITING`,
`COMPLETED`, `FAILED`, or `CANCELLED`), phase, counters, and phase-start timestamp. Async ingest uses
`ingest`, direct code indexing uses `code`, and graph enrichment uses `graph`. Sleep uses `graph`,
`contradictions` and `clusters`, in that order. Onboarding uses
only the applicable `content` and/or `code` lanes: mixed plans run both concurrently, code summaries
wait for content, and graph enrichment is considered only after both lanes finish.

### Ingestion pipeline

```mermaid
flowchart TD
    C["ingest(sessionId, messages)"] --> N["Normalize transcript"]
    N --> RM["Store raw messages<br/>(content-addressed, insert-or-ignore)"]
    RM --> CH["Chunk on message boundaries<br/>(overlapping)"]

    CH --> X1

    subgraph X1["Extraction — parallel, virtual threads (chunks × passes × samples)"]
        direction LR
        FP["Full pass"]
        DP["Detail pass<br/>(if transcript long enough)"]
    end

    X1 --> MG["Merge + de-duplicate by content"]
    MG --> V["Verify against source chunk<br/>(one batched call per chunk)"]
    V --> VD{"verdict"}
    VD -- "drop" --> DR["Discarded"]
    VD -- "pass · correct" --> CL["Classify + enrich<br/>(type, topic key, interrogative queries)"]

    CL --> GT{"type"}
    GT -- "task" --> ST
    GT -- "fact · event · instruction" --> GX["Graph extraction<br/>(entities + relations, batched)"]
    GX --> ST["Store (single writer)<br/>supersede prior topic_key"]

    ST --> TQ{"type"}
    TQ -- "task" --> DONE["Return stored memories"]
    TQ -- "other" --> OB["Vectorization outbox"]
    OB -.-> DONE
    OB --> VW["VectorizationWorker<br/>(async, drains outbox)"]
    VW --> EMB["Embeddings written"]

    RE["remember(memory)"] --> ST

    classDef stage fill:#1f2933,stroke:#9aa5b1,color:#f5f7fa;
    class C,N,RM,CH,MG,V,CL,GX,ST,OB,VW,EMB,DONE,DR,RE stage;
```

Each chunk is verified, classified, graph-extracted, and stored before the next one starts, so an
interrupted ingest keeps every memory it finished. The call returns once the last chunk is stored —
`OB -.-> DONE` marks that vectorization is enqueued, not awaited. `task` memories skip both graph
extraction and the vector index; explicit `remember` writes join at the store stage, bypassing the
model entirely.

> **Extraction is stochastic:** `--extraction-samples n` repeats each pass `n` times per chunk and
> unions the results, catching more facts at proportionally more model calls.

### Retrieval pipeline

```mermaid
flowchart TD
    Q["recall(query, mode)"] --> A{"Query analysis"}
    A -- "evidence" --> AD["Deterministic analyzer<br/>(no model call)"]
    A -- "analyzed · synthesized" --> AM["Model analyzer<br/>(+ HyDE statement)"]
    AD --> E["Embed query<br/>(+ HyDE, when analyzed)"]
    AM --> E

    E --> W1

    subgraph W1["Wave 1 — primary channels (parallel, virtual threads)"]
        direction LR
        EK["Exact key"]
        MF["Memory FTS"]
        MSG["Message FTS"]
        DV["Direct vector"]
        HV["HyDE vector"]
        SF["Symbol FTS<br/>(if weight &gt; 0)"]
    end

    W1 -- "hits seed wave 2" --> W2

    subgraph W2["Wave 2 — graph traversal (seeded from wave-1 hits)"]
        direction LR
        GR["Memory graph<br/>(if weight &gt; 0)"]
        CG["Code graph<br/>(if weight &gt; 0)"]
    end

    W1 --> RRF["Weighted Reciprocal Rank Fusion → top-N evidence"]
    W2 --> RRF
    RRF --> M{"mode"}
    M -- "evidence · analyzed" --> RE["RecallResult<br/>evidence memories, null answer"]
    M -- "synthesized" --> T["Temporal facts<br/>(deterministic, computed in Java)"]
    T --> S["Synthesis (large model)"]
    S --> R["RecallResult<br/>answer + evidence memories"]

    classDef stage fill:#1f2933,stroke:#9aa5b1,color:#f5f7fa;
    class Q,AD,AM,E,RRF,T,S,R,RE stage;
```

**Recall tiers.** Each tier is a superset of the one above it, so a caller trades latency and
inference cost against answer richness:

| Mode | Query analysis | Synthesis | Typical latency |
|------|----------------|-----------|-----------------|
| `evidence` | Deterministic (no model call) | No — `null` answer | ~1–3 s |
| `analyzed` | Model-driven, plus HyDE | No — `null` answer | seconds |
| `synthesized` (default) | Model-driven, plus HyDE | Yes — large model | tens of seconds |

`synthesized` is the default for `POST /recall`, where a caller has asked for an answer and is
waiting for it. The `recall` **MCP tool defaults to `evidence`** instead and lets the model opt up
via `mode`: an agent weighs a tool's advertised cost against calling it at all, so the surface it
sees has to be the cheap one. The auto-recall injection hooks use `evidence` too. Set a
profile-wide default with `pieria.retrieval.recall-mode` in `.pieria/config.toml`, or override per
call via the `mode` field.

> **Channel failure is graceful:** a critical local-storage channel (FTS / exact-key) failing
> aborts the recall, while a best-effort vector or graph channel that fails or exceeds
> `channel-timeout-ms` is logged and contributes nothing.

## Stack

- **Java 25**, **Spring Boot 4.0.6**, Gradle (Kotlin DSL)
- **Spring AI** for provider-agnostic chat + embeddings over any OpenAI-compatible endpoint
  (Ollama default) or Azure OpenAI
- **SQLite + sqlite-vec + FTS5** embedded backend (default); **PostgreSQL + pgvector** for server mode
- **tree-sitter** for the source-code symbol and call-graph index
- **picocli** for the CLI, **Flyway** migrations, **JUnit 5** tests, **GraalVM native-image**
  for the host CLI

The repository is split into Gradle modules under `modules/`:

| Module    | Responsibility                                                        |
|-----------|-----------------------------------------------------------------------|
| `shared`  | HTTP DTOs, the daemon HTTP client, config model + TOML codec, `ProfileResolver`. |
| `daemon`  | REST controllers, domain, storage, ingestion, retrieval, code index, model gateway. |
| `gateway` | stdio MCP tools that forward to the daemon.                          |
| `cli`     | the `pieria` command — harness wiring, onboarding, profiles, tasks, self-update. |
| `eval`    | offline evaluation harness — fixtures, runner, benchmark adapters.    |

---

## Installation

### Quick install

Pieria runs in Docker. Install [Docker Desktop](https://docs.docker.com/desktop/) (or OrbStack or Colima on macOS, Docker Engine on Linux), then install the `pieria` CLI. The CLI starts and controls Pieria's containers, and provides MCP, harness hooks and terminal commands.

**macOS ARM64 and Linux x86-64**

```bash
curl -fsSL https://raw.githubusercontent.com/VAlux/pieria/main/packaging/install.sh -o install.sh
bash install.sh --version vX.Y.Z
```

**Windows x86-64**

```powershell
Invoke-WebRequest https://raw.githubusercontent.com/VAlux/pieria/main/packaging/install.ps1 -OutFile install.ps1
.\install.ps1 -Version vX.Y.Z
```

Replace `vX.Y.Z` with the release tag. The installers verify the CLI archive checksum and add the executable to your PATH. Use `--dry-run` or `-DryRun` to preview the installation.

Then start Pieria:

```bash
pieria setup
```

`setup` checks Docker, pulls the images for the CLI's release, starts them and waits until Pieria answers. If something is missing, `pieria setup --check` lists each check and how to fix it. The console is at [127.0.0.1:8077/console/](http://127.0.0.1:8077/console/), where you configure a model provider under Models (or use `pieria models`). `pieria update` later moves the CLI and the containers to a new release together. See [docs/DOCKER.md](docs/DOCKER.md) for the files the CLI manages, taking over a manual Compose install, and running Compose yourself. If you already ran Pieria as a native service, follow the [migration instructions](docs/DOCKER.md#move-an-existing-native-installation).

### Wire a harness

From inside a project, register `pieria mcp` and the lifecycle hooks for your tool:

```bash
pieria harness install claude-code        # or: codex, opencode
pieria harness install claude-code --user # wire ~/.claude instead of this repo
```

Preview, inspect, or undo:

```bash
pieria harness install claude-code --dry-run   # preview the changes first
pieria harness list                            # see what's wired
pieria harness uninstall claude-code           # undo
```

Installing wires `pieria mcp`, the lifecycle hooks (session-start memory pointer and
PreCompact/Stop ingest), and the `/pieria-remember` slash command. The hooks
fail closed — if the daemon or the model provider is unreachable they silently no-op rather
than blocking your session.

Recall has no slash command on purpose: the session-start pointer tells the model to call the
MCP `recall` tool, which lets it pick an inference tier per query. From a terminal, use
`pieria profile recall`.

The default convention is **profile-per-repo**: the profile name is derived from the git
remote or project directory, so pointing every harness at the same profile gives shared
memory across tools.

### Seed the profile from project sources

A fresh profile starts empty, so `recall` returns nothing until a few sessions have
accumulated. `pieria onboard` solves this cold start by seeding the profile from sources you
already have. [Mount the repository and map its path](docs/DOCKER.md#mount-a-repository-for-onboarding)
when the daemon runs in Compose. Pass the same `--path-map` for each local onboarding example below.

```bash
pieria onboard --path-map "$PWD" /repositories/project  # both lanes, run concurrently
pieria onboard --content               # content lane only: markdown, text, PDF, and web
pieria onboard --source-code           # code lane only: tree-sitter symbol and call-graph index
pieria onboard --content --source-code # explicit equivalent of the default
pieria onboard --dry-run               # list the sources that would be sent, contact nothing
```

The bundled Tree-sitter language packs support: C, C++, C#, Go, Java, JavaScript, Kotlin, PHP,
Python, Ruby, Rust, Scala, SCSS, Swift, TypeScript, and TSX. Plain CSS and indented Sass are not
parsed. After upgrading Pieria to a release with new or updated language packs, run
`pieria onboard --source-code --reindex` once so previously indexed files are rebuilt with the
installed grammars.

The daemon image includes the pinned grammar set.

With no positional argument it scans the project directory. Give it **targets** and it
onboards only those, dispatching each by type:

```bash
pieria onboard docs/SPEC.md               # a single content-only .md / .txt / .pdf file
pieria onboard ./docs ./adr               # directories: content + code by default
pieria onboard https://example.com/guide  # a content-only http(s) URL → fetched web page
```

Source-code selection requires directory targets. Individual document files and URLs participate
only in the content lane; code-only mode warns and skips them, and exits with status 2 without
contacting the daemon when no directory target remains. “All” always means all applicable lanes, so
file and URL targets stay content-only even with the default or both selectors.

Documents are enumerated via `git ls-files` (so build output and gitignored files are
skipped) and run through the normal ingest pipeline — the daemon's extraction, verification,
and supersession keep low-signal content out. `CLAUDE.md` and `AGENTS.md` are excluded by
default since harnesses already load them into context every session; pass
`--include-agent-docs` to seed them too. Re-running is idempotent: unchanged content adds no
duplicate memories.

Useful flags:

| Flag | Effect |
|------|--------|
| `--content` | Select markdown, plain-text, PDF, and web onboarding only. |
| `--source-code` | Select only the symbol + call-graph index from directory targets. With `--content`, explicitly select both lanes. |
| `--summarize` | After indexing, write LLM-synthesized architecture and per-module summary memories. |
| `--reindex` | Re-parse every source file even if unchanged. Use after a parser upgrade. |
| `--refresh` | Re-ingest content documents even if unchanged. |
| `--extraction-samples <n>` | Run `n` independent extract passes per chunk and union the results. Extraction is stochastic, so more samples catch more facts — at proportionally more model calls. |
| `--include-agent-docs` | Also seed `CLAUDE.md` / `AGENTS.md`. |
| `--no-enrich-graph` | Finish core onboarding without scheduling graph enrichment. |
| `--wait-for-enrichment` | Wait for the graph child task too (mutually exclusive with `--no-enrich-graph`). |
| `--profile`, `--daemon-url`, `--config-dir` | Standard overrides. |

The CLI pushes project profile overrides first, then submits every selected source as one daemon
task. The daemon derives content and code lanes from that source list and runs both concurrently when
both apply. “Core ready” means raw messages are searchable, extracted memories are verified and
stored, and non-task memories are queued for embedding. Embeddings drain asynchronously and may
briefly show as a stats backlog. Graph extraction runs in a separate `onboard-graph` child task by
default; the CLI prints its id and exits successfully without waiting. If the daemon restarts
mid-enrichment, the orphan rows stay available to the next `pieria sleep` run.

Each source is isolated from the next: if markdown, text, PDF, web, or source-code onboarding fails,
the daemon logs the full failure and continues with the remaining sources. The terminal task result
contains an `errors` list, and the CLI prints the complete list after reporting successful sources;
partial onboarding exits with status 1 so automation does not mistake it for complete success.

> Requires the daemon to be running and a model provider reachable.

### Sleep: consolidate new memories

Some work is too slow or too global to do while ingesting. Sleep is the daemon going back over
everything that happened since it last slept, in three stages, and marking what it looked at:

1. **Graph links.** Memories written directly (via the `remember` tool, or `pieria profile remember`)
   skip the ingest pipeline's graph-extraction stage, so they land with no entity-relation edges —
   invisible to the graph retrieval channel. Sleep extracts graph fragments for them, batched to
   keep each `extractGraph` call inside the model's context window and run
   `pieria.sleep.parallelism` batches at a time.
2. **Contradictions.** Ingest gives the semantic-conflict check 3 seconds, so on a slow local model
   many contradictions go undetected. Sleep re-runs the same check with no such deadline. A newer
   statement may replace or correct an older one; the older revision stays in the memory's history.
3. **Clusters.** Sleep starts a cluster run for the profile, so clusters refresh on sleep's rhythm.
   The per-profile 02:00 cluster schedule is gone. Manual `pieria cluster start` still works.

Every memory a sleep covered carries `sleptAt` (the run's start time) and `sleepRunId`, shown on
memory listings, `/export` and as a small moon icon in the console. Memories that never slept carry
neither. Sleep never deletes or hides a memory.

**Automatic.** On by default. A profile sleeps when it is due and the daemon is idle: at least 20
hours since its last sleep, at least 25 new memories, and no ingest, recall or remember request on
any profile for 15 minutes. One automatic sleep runs at a time, over the newest 500 never-slept
memories. If you start working while it runs, it stops at the next chunk boundary and carries on in
the next idle window.

**On demand.** Runs over every never-slept memory, never yields to activity, and does not wait for
the due gate. Only one sleep runs per profile; a second request attaches to the running task.

```bash
pieria sleep               # sleep every never-slept memory; polls the task
pieria sleep --limit 200   # only the newest 200
pieria sleep --dry-run     # show the never-slept count and whether auto is due; no model calls
```

Defaults can be changed daemon-wide under `pieria.sleep.*` and per profile under `sleep.*`
(`auto`, `budget`, `min-interval-hours`, `min-new-memories`, `clusters`), from the console Config
page or `PUT /v1/profiles/{name}/config`.

Memories derived by the source-code indexer never take this path. Their content is machine-generated
("Source file X (java) defines: class A, method b."), so their graph — the file node, its curated
dependencies, and the top-level types it defines — is projected deterministically from the
Tree-sitter parse at index time and marked as settled. That is both faster and more precise than
asking a model to rediscover symbols the parser already resolved. The interpretive summaries under
`code:summary:*` are genuine model prose and are enriched normally.

### Drop in documents

In the console, the Add button (or dropping onto any screen) takes a link, files or pasted text. Pieria
keeps the original, reads it in the background and cites it from each memory, so you can open the
source and check. Dropping the same thing again says "already added".

Formats: PDF; Word, Excel and PowerPoint (`.docx`, `.xlsx`, `.pptx` and macro-enabled twins);
OpenDocument (`.odt`, `.ods`, `.odp`); CSV and TSV; plain text, Markdown and RTF; HTML; EPUB. Files
can be up to 25 MB, and up to 100 per drop. Scanned PDFs need OCR, which isn't supported yet, and the
old `.doc`, `.xls` and `.ppt` aren't read.

A document is treated as outside content, like a harvested page, unless you tick "These are my own
notes" (files and pasted text only). `GET /v1/document-formats` lists what the daemon accepts.

### Bring in outside knowledge

Harvesters are plugins that collect knowledge from places like websites, Jira or Teams. Install one, add a source, preview it, then start it:

```bash
pieria harvester install ./my-harvester     # a directory or .zip; shows what it is and asks first
pieria source add my-harvester --id docs --set url=https://example.com --secret-env token=MY_TOKEN
pieria source run docs --dry-run            # counts the work without calling the model
pieria source resume docs                   # new sources start paused
```

Pieria ships four harvesters that need no install step: `html`, which crawls a website, `jira` and `confluence`, which read Atlassian Cloud or Data Center, and `teams`, which reads Microsoft Teams.

```bash
pieria source add html --id docs --set seeds=https://docs.example.com/ --set maxPages=200
pieria source run docs --dry-run            # pages and chunks, without calling the model
pieria source run docs
```

The crawler stays on the start URLs' hosts unless you set `allowedHosts`, follows `robots.txt`, and only deletes memories after a crawl that saw the whole site.

```bash
# Cloud: your account email and an API token. Data Center: leave out email and use a personal access token.
pieria source add jira --id acme-jira --set baseUrl=https://acme.atlassian.net --set email=me@acme.com \
  --set 'jql=project = ACME AND created >= -365d' --secret-env token=JIRA_TOKEN
pieria source add confluence --id acme-wiki --set baseUrl=https://acme.atlassian.net/wiki --set email=me@acme.com \
  --set spaces=OPS,DEV --secret-env token=JIRA_TOKEN
```

Each Jira issue becomes a thread of its description and comments, and each Confluence page or blog post a document. Later runs fetch only what changed. Once every `sweepHours` (default 24) a run lists every issue or page still in scope, and memories of the rest are forgotten.

Teams signs in as you, with a code you enter in the browser. First register an app in Microsoft Entra: add the **Mobile and desktop applications** platform, turn on **Allow public client flows**, grant the delegated permissions `User.Read` and `Chat.Read`, and copy its Application (client) ID. Then:

```bash
pieria source add teams --id teams-chats --set clientId=<application-id> --mode raw
pieria source authorize teams-chats         # shows a code to enter at microsoft.com/devicelogin
pieria source run teams-chats --dry-run
```

Each chat becomes one item per day, in `timeZone` (default UTC). `--mode raw` keeps busy chats searchable without model calls. To read channels as well, add `Team.ReadBasic.All`, `Channel.ReadBasic.All` and `ChannelMessage.Read.All` to the app, set `channels` to names like `Eng/Ops`, and sign in again; `ChannelMessage.Read.All` needs a tenant admin's consent.

The console's Sources page, at `/console/p/<profile>/sources`, does the same from the browser: add a source from a form built from the harvester's settings, dry-run or run it, sign it in, replace a credential, and read its run history. Installing a harvester stays `pieria harvester install`. To write your own, see [docs/HARVESTERS.md](docs/HARVESTERS.md) and the sample in [harvest-examples/notes](harvest-examples/notes).

Harvesters run with the daemon container’s permissions. Install only ones you trust. If a source's text would go to a remote model provider, `source add` says so. Harvested memories appear in recall labelled as untrusted. See `pieria source --help` for the other commands.

### Update

```bash
pieria update --version vX.Y.Z
```

The updater verifies the matching archive and replaces the CLI, then starts the containers of the same release when the CLI manages them (`--cli-only` skips that). Restart your harness to load the new MCP executable. If you run Compose yourself, download the desired release's pinned Compose file, then run `docker compose pull` and `docker compose up -d` from the Compose directory.

### Build from source

```bash
./gradlew test
./gradlew :daemon:bootJar :harvesters:bootJar       # JDK 25
./gradlew :cli:cliDist                             # GraalVM 25
docker compose -f compose.yaml -f packaging/docker/build.compose.yaml build
```

The build tags both images `dev`. A CLI built without `-PpieriaVersion` is pinned to `dev` too, so `pieria setup` runs those local images.

For console development, run `npm ci` and `npm run dev` from `console/`. Vite proxies `/v1`, `/pieria-health`, and `/pieria-status` to the local API endpoint. Use `npm test` and `npm run build` to verify console changes.

---

## Usage

### MCP tools

Harnesses use these MCP tools:

| MCP tool   | Purpose                                                              |
|------------|----------------------------------------------------------------------|
| `context` | Retrieve evidence within a token budget, with citations and handles for omitted details. Given the `command` that failed, it leads with a fix that worked for that failure. |
| `memory_get` | Expand one context handle at the original snapshot. |
| `recall`   | Run retrieval with optional `asOf` and `knownAsOf`; returns a synthesized answer, or raw evidence in the cheaper `mode` tiers. |
| `remember` | Store a single memory explicitly (bypasses the model pipeline).      |
| `list`     | List memories (filter by type/session).                              |
| `forget`   | Mark a memory as no longer valid.                                    |
| `revisions` | Read assertion revision history and knowledge intervals. |
| `revise` | Correct assertion content or validity bounds. |

`ingest` is deliberately **not** a tool. Bulk ingestion is driven by harness lifecycle hooks
(at compaction, on stop, at session end), so the primary agent never burns context designing
storage queries.

### Bounded context

Use `context` when you know how much text will fit in the agent's context window. The default
budget is 1,500 tokens. The allowed range is 1 to 16,384. The daemon measures the entire rendered
text with the bundled `o200k_base` encoding. Other model tokenizers may count it differently.

In the web console, choose **Recall → Context** or search for **Build agent context** in the
command palette. Set a token budget, ask your question and use **Copy context** to copy the
measured text. Open any included or omitted piece to read nearby passages separately.

```bash
pieria context "Why did we choose SQLite?" --budget 800
pieria context "Why did we choose SQLite?" --profile work --json
pieria context --profile work --expand '<handle>' --budget 3000
```

The plain output includes the evidence, owner and source labels where applicable, and a count
of omitted pieces. Use `--json` for exact counts, structured citations and up to 50 omitted
handles. Pass a handle to MCP `memory_get` or CLI `--expand` using the same profile. Handles
expire after 15 minutes and can disappear earlier on eviction or daemon restart. Request
context again if a handle is unavailable. [Recall quality](docs/roadmap/shipped/recall-quality.md)
describes the API, selection rules and errors.

#### Only what this session has not seen

A script or agent wrapper that asks several times can skip evidence it already received:

```bash
pieria context "How does the outline change?" --delivery unseen --session "$SESSION" --generation window-2
```

`--generation` names the current context window. Change it whenever the window loses text, for example
after compaction, and everything is offered again. A claim also returns when its citation, validity or
conflict warning changes. The daemon keeps this history in memory only. The MCP tool always returns
everything, because it cannot tell when a client's window was compacted.
[Session delivery](docs/roadmap/shipped/session-delivery.md) describes the API.

#### A fix that worked before

Name the command that failed and how, and a remedy learned for exactly that failure leads the answer:

```bash
pieria context "Why does this fail?" --command "./gradlew :daemon:test" --failure test.failed
```

The command is read, never run. MCP `context` takes the same `command` and `failure`. The classes are `test.failed`, `compile.failed` and `dependency.unresolved`.
[Trace remedies](docs/roadmap/shipped/trace-remedies.md) describes when a remedy applies.

#### What belongs to a file

On a memory's page in the console, link it to a file or method it depends on, or to a folder it matters in. Then ask by path:

```bash
pieria context --path src/Temporal.java            # what you tied to this file and its folders
pieria context "Why this order?" --changed         # the same for every changed file, with a question
```

MCP `context` takes `paths` too. Claude Code can also be told by itself, when it opens or changes such a file:

```bash
pieria file-context enable      # this checkout only; "disable" removes it, "status" lists where it is on
```

It needs a scanned checkout (`pieria onboard --source-code`). It never blocks an edit and stays silent when nothing is
tied to the file or the daemon is slow. [File context](docs/roadmap/shipped/file-context.md) has the details.

#### Which memories get used

Counting is off until you switch it on for a profile, under **Profile config → Usage** in the console. An agent
wrapper can then say what it did with an answer:

```bash
pieria context "Why did we choose SQLite?" --usage        # prints "Usage receipt: <id>" to standard error
pieria usage report --receipt '<id>' --applied '<handle>' # this piece informed what I did
pieria usage --days 30                                    # what was delivered, opened, cited and used
```

The counts stay on this machine for 30 days and hold no text. Switching counting off deletes them. Reports are
voluntary and don't prove that a memory was right. [Memory usage](docs/roadmap/shipped/memory-usage.md) has the details.

### Command line

```bash
pieria status                                     # daemon health
pieria start | stop | restart | logs               # show Compose commands
pieria mcp                                         # MCP stdio server
pieria harness install | uninstall | list          # wire an agent harness
pieria file-context enable | disable | status      # tell Claude Code what you tied to a file
pieria onboard [TARGET...]                         # seed a profile from docs / PDFs / URLs / code
pieria sleep                                        # consolidate never-slept memories
pieria now [--as-of DATE]                           # what matters now, in four groups
pieria assess status | reassess [--wait]           # importance assessment progress; re-assess a space
pieria task [<id>] | task list | task kill <id>    # inspect and control daemon tasks
pieria config show | config sync                   # inspect / push layered configuration
pieria models list | provider add|update|remove | slot set|clear-fallback | test   # providers and model slots
pieria update                                      # self-update the CLI
```

Profiles can nest like folders. Each agent keeps writing to its own profile, and a recall on a
profile also reads every profile below it, so a parent answers for all of its projects at once.
Each recalled memory then names the profile it came from. Arrange the tree with
`pieria profile parent` or by dragging profiles on the console's Profiles page.

Profile management and direct store access live under `pieria profile`:

```bash
pieria profile list                    # every profile the daemon knows about, as a tree
pieria profile resolve                 # which profile this directory maps to
pieria profile create <name>           # create an empty profile (--parent <p> to nest it)
pieria profile parent <name> <parent>  # put a profile under another (--none for top level)
pieria profile delete <name>           # delete a profile and all its memories
pieria profile stats <name>            # counts, storage, and inference spend
pieria profile memories <name>         # list memories (filter by type/session)
pieria profile recall <name> <query>   # run retrieval from the shell
pieria profile remember <name> ...     # store one memory explicitly
pieria profile forget <name> <id>      # mark a memory invalid
pieria profile audit <name>            # search profile calls, callers, and Pieria outputs
pieria profile export <name>           # export all memories as NDJSON
```

### REST API

`POST /v1/profiles/{name}/recall` also accepts `includeSources` and `excludeSources`, lists of harvest source ids. Harvester and source management is under `/v1/harvesters` and `/v1/profiles/{name}/sources`.

The daemon exposes an HTTP API on `127.0.0.1:8077`. Most routes are scoped by profile.

| Method | Path                                  | Purpose                                     |
|--------|---------------------------------------|---------------------------------------------|
| GET    | `/v1/profiles`                        | List profiles.                              |
| PUT    | `/v1/profiles/{name}`                 | Create a profile; optional body `{"parent": "…"}`. |
| PATCH  | `/v1/profiles/{name}`                 | Move a profile: `{"parent": "…"}` or `null`. |
| DELETE | `/v1/profiles/{name}`                 | Delete a profile and its memories; its sub-profiles move up. |
| POST   | `/v1/profiles/{name}/ingest`          | Bulk-extract memories from a conversation.  |
| POST   | `/v1/profiles/{name}/ingest/transcript` | Stream a transcript as NDJSON.            |
| POST   | `/v1/profiles/{name}/ingest/async`    | Same, submitted as a background task.       |
| POST   | `/v1/profiles/{name}/memories`        | Store a single memory explicitly.           |
| POST   | `/v1/profiles/{name}/recall`          | Run retrieval (JSON, or `text/plain`).      |
| POST   | `/v1/profiles/{name}/context`         | Retrieve evidence within a token budget. |
| POST   | `/v1/profiles/{name}/context/expand`  | Open a piece using its original snapshot. |
| GET    | `/v1/profiles/{name}/memories/{id}/revisions` | Read assertion revision history. |
| GET    | `/v1/profiles/{name}/memories/{id}/history` | Read the complete fact-group timeline at optional `asOf`/`knownAsOf`. |
| POST   | `/v1/profiles/{name}/memories/{id}/revisions` | Correct or invalidate an assertion. |
| GET    | `/v1/profiles/{name}/memories`        | List memories (filter by type/session).     |
| DELETE | `/v1/profiles/{name}/memories/{id}`   | Forget a memory.                            |
| GET    | `/v1/profiles/{name}/stats`           | Counts, storage, and inference spend.       |
| GET    | `/v1/profiles/{name}/graph`           | The entity-relation graph as JSON.          |
| GET    | `/v1/profiles/{name}/graph/view`      | A browsable HTML view of the graph.         |
| GET    | `/v1/profiles/{name}/export`          | Export all memories (NDJSON).               |
| GET    | `/v1/profiles/{name}/audit`           | Search cursor-paginated profile audit events. |
| GET    | `/v1/profiles/{name}/audit/{id}`      | Read one event with retained request/response bodies. |
| GET/PUT/DELETE | `/v1/profiles/{name}/config`  | Read, push, or clear per-profile overrides. |
| POST   | `/v1/profiles/{name}/code`            | Index source files (deterministic, model-free). |
| POST   | `/v1/profiles/{name}/code/async`      | Index as a background task, optional summarization. |
| GET    | `/v1/profiles/{name}/code/status`     | Code-index counts.                          |
| GET    | `/v1/profiles/{name}/code/repositories` | The scanned checkouts and their ids. |
| POST   | `/v1/profiles/{name}/onboard/async`   | Onboard an ordered source plan; graph enrichment becomes a child task. |
| GET    | `/v1/profiles/{name}/now`             | What matters now in four groups (`asOf`, `group`, `limit`, `cursor`, `includeDismissed`), over the profile and its sub-profiles. |
| POST / GET | `/v1/profiles/{name}/conflicts` | Report two memories that disagree; list the open conflicts. |
| GET    | `/v1/profiles/{name}/conflicts/{id}` | One conflict with its history. |
| POST   | `/v1/profiles/{name}/conflicts/{id}/explain`, `/reopen` | Explain a conflict or open it again. |
| GET    | `/v1/profiles/{name}/source-changes`, `/counts`, `/{id}` | What changed at the sources, counts per source, and one comparison with your correction. |
| POST   | `/v1/profiles/{name}/source-changes/{id}/preview`, `/apply` | Preview and apply a decision: keep, revise or flag. |
| GET / DELETE | `/v1/profiles/{name}/usage` | How memories were used (`days`, 1 to 30), if the profile counts it; clear the data. |
| POST   | `/v1/profiles/{name}/usage/events` | Report pieces of a confirmed answer as `mentioned` or `applied`. |
| GET    | `/v1/profiles/{name}/freshness` | Memories whose support changed or is missing. |
| GET / POST | `/v1/profiles/{name}/memories/{id}/dependencies` | What a memory depends on; link it to something. |
| GET / POST | `/v1/profiles/{name}/memories/{id}/folders` | The folders a memory matters in; add one. |
| DELETE | `/v1/profiles/{name}/folders/{id}` | Remove such a folder. |
| GET    | `/v1/profiles/{name}/dependencies/targets` | Find or suggest what a memory could depend on. |
| POST   | `/v1/profiles/{name}/dependencies/{id}/review` | Confirm, relink or detach a dependency. |
| GET    | `/v1/profiles/{name}/dependencies/suggestions` | Links worth making: code that the space's memories name. |
| POST   | `/v1/profiles/{name}/dependencies`, `/dependencies/dismissals` | Accept or dismiss suggested links in bulk. |
| PUT    | `/v1/profiles/{name}/memories/{id}/attention` | Correct importance, date, pin or dismissal. |
| GET    | `/v1/profiles/{name}/assessment/status` | Assessment queue depth, failures and last assessment. |
| POST   | `/v1/profiles/{name}/assessment/reassess` | Re-queue the profile and its sub-profiles for assessment, as a task. |
| POST   | `/v1/profiles/{name}/sleep/async`     | Start an on-demand sleep (`?limit=N`); `409` with the running task id if one is running. |
| GET    | `/v1/profiles/{name}/sleep`           | Never-slept count, effective settings, last run, whether auto is due (no model call). |
| GET    | `/v1/profiles/{name}/sleep/runs`      | Sleep run history, newest first.            |
| POST   | `/v1/profiles/{name}/documents`       | Add files (multipart; up to 100, 25 MB each). |
| POST   | `/v1/profiles/{name}/documents/link`, `/documents/text` | Add a link or pasted text. |
| GET    | `/v1/profiles/{name}/documents`, `/documents/{id}` | List documents; read one with its parts. |
| GET    | `/v1/profiles/{name}/documents/{id}/original` | The original file. |
| POST   | `/v1/profiles/{name}/documents/{id}/retry` | Read a document again. |
| DELETE | `/v1/profiles/{name}/documents/{id}`  | Forget a document, its memories and its file. |
| GET    | `/v1/document-formats`                | Formats the daemon can read.                |
| GET/DELETE | `/v1/tasks`, `/v1/tasks/{id}`     | List, inspect, and cancel daemon tasks.     |
| POST | `/v1/tasks/{id}/retry`, `/v1/tasks/retry-failed` | Retry one attempt or send a JSON array of failed task IDs for bulk retry. Bulk retry returns the number restarted. |
| GET    | `/pieria-health`, `/pieria-status`    | Liveness and daemon status.                 |

Task status and task-list entries intentionally have no root-level scalar progress fields. Their
progress contract is:

```json
{
  "status": "RUNNING",
  "lanes": [
    {
      "name": "content",
      "state": "RUNNING",
      "phase": "source 1/2 markdown: extract",
      "done": 3,
      "total": 8,
      "phaseStartedAtEpochMs": 1784650000000
    },
    {
      "name": "code",
      "state": "WAITING",
      "phase": "waiting for content",
      "done": 42,
      "total": 42,
      "phaseStartedAtEpochMs": 1784650001000
    }
  ]
}
```

Every profile-scoped call except audit browsing itself is appended to the profile's audit history.
Events include request correlation, operation, caller/harness/channel, timing, status, errors, and
request/response payloads. Pieria retains the first 1 MiB of each body by default while hashing and
counting the complete byte stream; configure the cap with `pieria.audit.max-body-bytes`. Async work
adds a linked terminal event with its result. Deleting a profile also deletes its audit history.

Pieria's gateway, CLI, console, and installed hooks declare their identity with `X-Pieria-Client`,
`X-Pieria-Harness`, `X-Pieria-Channel`, and `X-Pieria-Client-Version`. These headers provide useful
local attribution, not authenticated identity; untagged callers appear as direct API access.

Example recall:

```http
POST /v1/profiles/my-project/recall
{ "query": "What package manager does the user prefer?", "mode": "synthesized" }

200 OK
{ "answer": "The user prefers pnpm over npm.", "memories": [ ... ] }
```

Temporal recall accepts independent world-time (`asOf`) and knowledge-time (`knownAsOf`) cutoffs.
Both default to request time and accept ISO timestamps with offsets. A future world time is valid;
a future knowledge cutoff is rejected. Both intervals use inclusive starts and exclusive ends.

```json
{ "query": "Who owns the service?", "mode": "evidence",
  "asOf": "2026-03-15T00:00:00Z", "knownAsOf": "2026-04-01T00:00:00Z" }
```

Remember accepts optional `validFrom`, `validTo`, and `checkConflicts` (false by default).
A bounded replacement restores the predecessor after expiry when its asserted interval permits.
Memory responses include assertion/segment provenance; recall includes resolved timestamps and
coverage limitations. Explicit temporal recalls omit unversioned symbol/code-graph evidence.

Read `GET /v1/profiles/{name}/memories/{id}/revisions`, then correct a revision with:

```http
POST /v1/profiles/my-project/memories/MEMORY_ID/revisions
{ "assertionId": "ASSERTION_ID", "expectedRevisionId": "REVISION_ID",
  "content": "Carol owns the service", "validFrom": "2026-03-01T00:00:00Z" }
```

Omitted correction fields retain their values; `openEnded=true` removes an end bound.
Alternatively supply `invalidateAt` to end validity at an instant. Concurrent edits return 409.
Revision and resolved segment history are included in exports. Forgotten content is excluded at every cutoff and from
history/export.

```sh
pieria profile recall my-project "Who owns the service?" --as-of 2026-03-15T00:00:00Z --known-as-of 2026-04-01T00:00:00Z
pieria profile remember my-project --type fact --content "Bob owns the service" --topic-key service.owner --valid-from 2026-03-01T00:00:00Z --valid-to 2026-04-01T00:00:00Z
pieria profile revisions my-project MEMORY_ID
pieria profile revise my-project MEMORY_ID --assertion ASSERTION_ID --expected-revision REVISION_ID --content "Carol owns the service"
```

See [Bi-temporal truth](docs/roadmap/shipped/bi-temporal-truth.md) for how competing facts are resolved.

Onboarding request body:

```json
{
  "sources": [
    { "type": "markdown", "root": "/abs/project", "includeAgentDocs": false },
    { "type": "source-code", "root": "/abs/project", "reindex": false }
  ],
  "enrichGraph": true
}
```

The terminal core task result contains per-source and aggregate counts plus optional
`graphEnrichmentTaskId` and `graphCandidates` fields.

---

## Configuration

The daemon binds to `127.0.0.1` by default and never exposes a public interface in local
mode. The embedded database and config live under an OS-appropriate data directory
(`~/.local/share/pieria/` by default).

### Layers

Configuration is resolved in three layers, most specific winning:

1. **Code defaults** — the daemon's built-in `application.properties`.
2. **Global config** — `config.toml` in the OS config directory (`$PIERIA_CONFIG_DIR` to
   override). Process-global settings live only here: database path, daemon host/port, the
   vectorization worker. Model providers and slots are not in a file; see [Models](#models).
3. **Project config** — `.pieria/config.toml` in the repo. Only the request-time tuning
   subset (`[pieria.ingestion]`, `[pieria.retrieval]`) is accepted here; the daemon
   whitelists it and rejects anything else.

`pieria config sync` deep-merges the global and project layers and pushes the result to the
daemon as this profile's overrides. `pieria config show` prints what the daemon is actually
using for the current profile.

### Models

Model access sits behind three **slots**: `small` (the structured stages: extract, verify,
classify, graph, query analysis), `big` (synthesis only) and `embedding`. A slot has a **primary**
model and, optionally, one **fallback**. Providers (a name, a base URL, an API key and a dialect,
`openai` for any OpenAI-compatible endpoint or `azure`) are saved in the daemon's database, and a
slot assignment names a provider and a model on it. Nothing about models is read from a config
file. On first start the daemon saves a local Ollama provider at `http://127.0.0.1:11434` and fills
the slots with `qwen3.5:9b-mlx` (small), `gemma4:12b-mlx` (big) and `mxbai-embed-large`
(embedding, width 1024).

Manage them on the console's Models page or from the terminal:

```bash
echo "$OPENAI_API_KEY" | pieria models provider add --name openai --dialect openai \
  --base-url https://api.openai.com --api-key-stdin
pieria models test openai small gpt-4o-mini
pieria models slot set small --primary ollama/qwen3.5:9b-mlx --fallback openai/gpt-4o-mini
pieria models slot clear-fallback small
pieria models list
```

Any OpenAI-compatible endpoint works as a provider: LM Studio, llama.cpp, vLLM, OpenRouter, OpenAI
itself. For Azure OpenAI use the `azure` dialect, the resource endpoint as the base URL, an
`--api-version`, and deployment names as the model names; Azure needs a key. API keys are
write-only: no response, log line or status payload shows one, and a saved key is only sent to its
own provider's base URL, so changing a provider's URL needs the key entered again.

**Fallback.** A slot switches to its fallback only when the primary fails in a transient way (rate
limit, 5xx, timeout, connection failure) and the retries are used up. A rejected request, a bad key
or a missing model never switches. The slot then serves from its fallback for a cooldown: the
provider's `Retry-After` when it sent one, else `pieria.model.fallback.cooldown` (default `5m`,
needs a restart to change), never more than 24 hours. After it, the next call tries the primary
again. This state is kept in memory, so a restart starts every slot on its primary. The console and
`pieria models list` show which model each slot is serving and why it last switched (the failure
kind and HTTP status, never provider text).

**Which model wrote it.** Memories, code summaries, recall answers, wiki pages, cluster summaries
and importance assessments record the model that produced them. The console shows it, and the wiki
and clusters can be filtered by model. A wiki page, a cluster summary or an assessment can be
regenerated on a chosen role (primary or fallback); a forced role never falls over to the other.

Reasoning is controlled per stage: off for the structured stages, on for synthesis
(`pieria.model.reasoning.*`), and the effort values sent for off and on are set per slot
assignment. Setting `logging.level.dev.alvo.pieria.model=DEBUG` in the runtime `pieria.properties`
traces each model call with stage, model, prompt size, and latency, the fastest way to watch a
slow onboarding ingest make progress.

Each provider has a **max concurrent calls** limit (default `8`, at least `1`): a fair
daemon-wide admission limit for that provider's small-slot HTTP attempts (`extract`, `verify`,
`classify`, graph extraction, and query analysis). Per-ingest `max-extraction-concurrency` and
`pieria.sleep.parallelism` control local fan-out; the provider limit caps aggregate work across
simultaneous tasks, so raising a local knob past it has no effect. Hosted providers are round-trip
bound and take `16`-`32` comfortably; a single-GPU local Ollama gains little past a handful, so
lower it back to `4` there. Embedding and synthesis are not included.

> **Changing the embedding model or its width re-embeds every memory.** The vector index is
> identified by the model and the width. A fallback for the embedding slot must have the same model
> name and width as the primary. A change of either needs `--acknowledge-reembed` (or the console's
> confirmation); without it the daemon answers `reembed_required`. An acknowledged change is saved
> as pending and takes effect at the next daemon start, which rebuilds the vector index at the new
> width and re-embeds the whole store. Moving the same model and width to another provider takes
> effect at once.

### Retrieval tuning

Each channel carries a weight; setting a weight to `0` disables that channel entirely. The
graph and code channels are the usual ones to turn off if you haven't run
`onboard --source-code` or let a `sleep` run.

```toml
# .pieria/config.toml
[pieria.retrieval]
recall-mode = "analyzed"    # profile-wide default tier
weight-exact-key = 3.0      # exact topic-key hits dominate
weight-fts-memory = 1.0
weight-direct-vector = 1.0
weight-hyde-vector = 1.0
weight-fts-message = 0.5    # raw messages are noisy — deliberately down-weighted
weight-graph = 1.0
weight-symbol-fts = 1.0
weight-code-graph = 1.0
channel-timeout-ms = 3000
```

### Spend

`pieria profile stats` shows the tokens Pieria actually spent, per tier and per model that served
the calls. Set a slot assignment's input and output price (dollars per 1M tokens, `--input-price`
and `--output-price` on `pieria models slot set`) and calls are costed at the price in force when
they were made; left at `0.0`, only token counts show.

## Data portability

Every memory is exportable via `GET /export` as newline-delimited JSON. Your memories are
yours — and the same export is the migration path to server mode: export from SQLite,
import into Postgres, re-embed.
