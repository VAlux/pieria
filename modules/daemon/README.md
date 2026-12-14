# Daemon

The `daemon` module is the persistent background service that owns everything stateful in Pieria: the SQLite database, the ingestion pipeline, the retrieval pipeline, and the model gateway. It is the **single writer** of the embedded store and the only process that talks to the model provider (Ollama by default). All other components — the MCP gateway, harness hooks — connect to it over HTTP.

## Responsibilities

- Bind a REST API on `127.0.0.1:8077` (local mode; never a public interface).
- Own the embedded SQLite database with `sqlite-vec` for vector search and FTS5 for full-text search.
- Run the ingestion pipeline: extract, verify, classify, deduplicate, and store memories from conversation transcripts.
- Run the retrieval pipeline: five parallel search channels fused via Reciprocal Rank Fusion, followed by LLM synthesis.
- Async-vectorize new memories via a transactional outbox + virtual-thread worker.
- Perform first-run setup: create app-data directories, check for required Ollama models, print the MCP config snippet.

## Package structure

```
dev.alvo.pieria
├── api/
│   ├── controller/      HealthController, ProfileController, StatusController
│   ├── conversion/      MemoryResponseConverter (domain → HTTP response)
│   └── error/           GlobalExceptionHandler
├── config/              Spring configuration, first-run, DataSource, sqlite-vec extension loader
├── domain/              Pure domain records: Memory, Profile, Message, Chunk, Classification, …
├── ingestion/           IngestionService, Chunker, TranscriptNormalizer, VectorizationWorker
├── model/               ModelGateway interface, OpenAiModelGateway
├── retrieval/
│   ├── channel/         Retrieval channels: FTS memory, FTS message, exact key, direct vector, HyDE vector, graph
│   ├── RetrievalService.java
│   ├── ReciprocalRankFusion.java
│   ├── DeterministicQueryAnalyzer.java
│   └── TemporalExtractor.java
└── storage/             MemoryStore interface, SqliteMemoryStore, SqliteVectorIndex
```

## Key abstractions

**`MemoryStore`** — the single persistence seam. All ingestion writes and retrieval reads go through this interface. Swapping it for a Postgres implementation (Phase 6) requires no changes to the ingestion or retrieval services.

**`ModelGateway`** — provider-agnostic access to chat and embedding models. Two tiers: a small/fast model for structured stages (extraction, verification, classification, query analysis) and a large model for final synthesis only. Default implementation: `OpenAiModelGateway`.

**`IngestionService`** — the write path. Given a list of messages and a session ID: generates content-addressed IDs → runs full + detail extraction in parallel (structured concurrency) → verifies each candidate → classifies and keys → handles supersession → stores → enqueues vectorization.

**`RetrievalService`** — the read path. Given a recall query: analyses the query and embeds it in parallel → fans out to the five primary channels in parallel (structured concurrency) → runs the graph channel as a second wave seeded from the first wave's hits → fuses everything with RRF → synthesizes a natural-language answer.

## REST API

All endpoints are scoped under `/v1/profiles/{name}`.

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/ingest` | Bulk-extract memories from a conversation transcript |
| `POST` | `/memories` | Store a single memory explicitly |
| `POST` | `/recall` | Run retrieval, return a synthesized answer |
| `GET` | `/memories` | List memories (filter by type and/or session) |
| `DELETE` | `/memories/{id}` | Forget a memory (marks it superseded, never deletes) |
| `GET` | `/export` | Export all memories as NDJSON |
| `GET` | `/pieria-health` | Health: db status + model provider reachability |
| `GET` | `/status` | Operational status: outbox depth, vector search availability |

## Configuration

All properties are in `src/main/resources/application.properties`. Key ones:

| Property | Default | Description |
|---|---|---|
| `pieria.daemon.host` | `127.0.0.1` | Bind address (never change in local mode) |
| `pieria.daemon.port` | `8077` | Listen port |
| `pieria.db.path` | *(OS app-data dir)* | SQLite database file path |
| `pieria.model.fallback.cooldown` | `5m` | How long a slot stays on its fallback after a transient primary failure, when the provider sends no `Retry-After` (capped at 24h; restart to change) |
| `pieria.retrieval.vector-enabled` | `true` | Disable if `sqlite-vec` is not available |
| `pieria.first-run.enabled` | `true` | Run first-run setup on startup |

Override any property with an environment variable using Spring's `UPPER_SNAKE_CASE` convention, e.g. `PIERIA_DAEMON_PORT=9000`.

Model providers and the models behind the `small`, `big` and `embedding` slots are not properties. They are stored in the database and managed through `/v1/models/*` (see below), the console's Models page or `pieria models`.

### Graph retrieval channel

The entity-relation graph adds a **second retrieval wave**. The five primary channels run first; the graph channel then traverses the relationship graph — seeded from the entities named in the query **and** the entities attached to the top candidates the primary channels surfaced — and its hits are fused into the same weighted Reciprocal Rank Fusion. Graph traversal at recall time is indexed SQL only (the entity/relation extraction happens at ingest), so the second wave adds little latency beyond not overlapping the first wave.

All graph parameters live under `pieria.retrieval.*` in `application.properties`:

| Property | Default | Description |
|---|---|---|
| `pieria.retrieval.weight-graph` | `1.0` | RRF fusion weight for the graph channel. **`0` disables the channel entirely** — the second wave is skipped, so there is no traversal cost (use this to A/B the graph's contribution). A primary-tier signal: below `weight-exact-key` (`3.0`), comparable to the FTS/vector channels (`1.0`). |
| `pieria.retrieval.graph-depth` | `2` | Neighborhood expansion depth, in hops, from the seed entities. `1` = only entities directly linked to a seed; `2` = also their neighbors. Higher values widen recall of indirectly-connected memories but risk topic drift; keep small. |
| `pieria.retrieval.graph-fanout` | `20` | Maximum number of *newly-discovered* entities followed per hop (most-recent edges first). Bounds the combinatorial blow-up of expansion on densely-connected nodes. |
| `pieria.retrieval.graph-seed-limit` | `8` | Maximum seed entities taken from each source — the query entities, and the wave-1 candidate memories — before expansion. Caps how wide the traversal starts. |

Two shared retrieval properties also bound the graph channel: `pieria.retrieval.channel-limit` caps how many memories the graph channel returns before fusion, and `pieria.retrieval.channel-timeout-ms` bounds the graph wave like any other channel. The graph channel is **non-critical** — if it times out or errors it is logged and contributes nothing, and recall still succeeds on the primary channels.

**Tuning guidance.** The defaults are deliberate placeholders; `weight-graph` in particular is best set from Phase 5 evaluation data rather than assumed. The graph helps most on relational / multi-hop queries ("what depends on the auth service?") and on sparse-but-connected facts, and less on simple lookups already covered by FTS/vector. Start by confirming the contribution with `weight-graph=0` vs `1.0`; raise `graph-depth` to `2`+ only if recall of indirectly-related memories is lacking and precision holds.

### Models: providers, slots and fallback

The daemon talks to any provider that exposes an **OpenAI-compatible API** (`/v1/chat/completions`, `/v1/embeddings`, `/v1/models`), or to Azure OpenAI. Providers and slot assignments live in SQLite (migration `V17__model_slots.sql`) and change at runtime, with no code change and no restart except where noted. A provider's base URL is always the API **root**; the daemon appends `/v1/...` itself.

On the first start with no saved provider the daemon saves one local Ollama provider (`ollama`, `http://127.0.0.1:11434`, key `ollama`, 8 concurrent calls) and assigns `qwen3.5:9b-mlx` to `small`, `gemma4:12b-mlx` to `big` and `mxbai-embed-large` (width 1024) to `embedding`, with no fallbacks. The old `pieria.provider.*` and `pieria.model.*-model` properties are not read.

| Method | Path | Purpose |
|---|---|---|
| `GET` / `POST` | `/v1/models/providers` | List saved providers (never with a key) / add one |
| `PUT` / `DELETE` | `/v1/models/providers/{id}` | Edit / delete; `409 provider_in_use` (with the slots) while a slot references it |
| `GET` | `/v1/models/providers/{id}/models` | Model names the provider lists |
| `GET` | `/v1/models/slots` | Both roles of each slot, any pending embedding change, what is serving, the cooldown end and the last switch reason |
| `PUT` | `/v1/models/slots/{slot}` | Set `primary` and/or `fallback` (`clearFallback` removes it, `acknowledgeReembed` accepts a re-embed); answers `restartRequired` |
| `POST` | `/v1/models/test` | One call to a model on a saved provider, a new draft, or an unsaved edit of a saved one |

Rules the API enforces:

- Saving validates and builds every affected member before the first write, under one lock, so a bad request leaves nothing half saved. Azure needs a key, and max concurrent calls must be at least 1.
- API keys are write-only. A saved key is sent only to its own provider's base URL: changing the URL without a new key is `400 api_key_required`, except a move to a loopback URL, which saves an empty key.
- An embedding fallback must have the same model and width as the effective primary. Changing the embedding model or width without `acknowledgeReembed` is `400 reembed_required`; an acknowledged change is saved as pending (`restartRequired: true`) and promoted at the next start, which rebuilds `memories_vec` at the new width and re-embeds every memory. The same model and width on another provider is live. The vector index is identified by `hash(model, width)`, and the router never serves an embedding member that differs from it.
- A slot switches to its fallback only on a transient failure (429, 408, 5xx, timeout, connection failure) after `pieria.model.retry.*` is used up. The cooldown is the `Retry-After` (seconds or an HTTP date, capped at 24h) or `pieria.model.fallback.cooldown`. It is kept in memory only. `serving: "fallback"` is reported only while the cooldown is in the future, and `lastSwitchReason` is the failure kind and HTTP status, never provider text. Wiki generation makes one attempt per member and still falls back. A forced role (`use: "primary"` or `"fallback"`) never falls over; `409 no_fallback` when the slot has no fallback.
- Readiness (`isExtractionModelUsable`) follows the router: on the fallback while the slot cools down on it, otherwise on the primary when it is reachable, and on the fallback only when the primary is unreachable.

Generated results record the model that made them (`V18__generated_by.sql`): memories (every small-slot member that served the ingest), code summaries, recall (`answeredBy`), wiki versions, cluster summaries and assessments. `use` on code index, wiki page evaluate, cluster regenerate and `/assessment/reassess` picks the role; the wiki directory and search and the cluster list take a `generatedModel` filter (the wiki tree keeps the directories that lead to matching pages). Wiki prompt fingerprint `wiki-prompt-2` leaves the model out, so changing a model does not mark pages stale. A forced re-assess stores its role on its queue rows (`V19__assessment_queue_use_role.sql`). Spend is recorded per serving model and priced when recorded (`profile_inference_spend`). `/pieria-status` reports `slots` (no URLs), and the API version is 4.

Examples (the `pieria models` CLI wraps the same endpoints; read a key, where the provider needs one, with `--api-key-stdin`):

```bash
pieria models provider add --name lmstudio --dialect openai --base-url http://localhost:1234
pieria models provider add --name azure --dialect azure --base-url https://<resource>.openai.azure.com \
  --api-version 2024-10-21 --api-key-stdin < azure.key
pieria models slot set small --primary lmstudio/qwen2.5-7b-instruct --fallback ollama/qwen3.5:9b-mlx
pieria models slot set embedding --primary lmstudio/text-embedding-nomic-embed-text-v1.5 --acknowledge-reembed
```

For Azure, model names are your **deployment names**, not model IDs. `pieria models slot set` keeps the values you leave out (efforts, prices) from the existing assignment, while a raw `PUT /v1/models/slots/{slot}` replaces the role it is given in full.

## Building and running

```bash
# Run locally (requires Ollama on localhost:11434)
./gradlew :daemon:bootRun

# Build the executable jar
./gradlew :daemon:bootJar
# → modules/daemon/build/libs/pieria.jar

# Build a GraalVM native executable (requires GraalVM 25+)
./gradlew :daemon:nativeCompile
# → modules/daemon/build/native/nativeCompile/pieria-daemon

# Run the jar directly
java -jar modules/daemon/build/libs/pieria.jar
```

## Testing

```bash
./gradlew :daemon:test
```

Tests use an embedded SQLite store and a `FakeModelGateway` (deterministic, no Ollama required). The `GatewayDaemonSmokeTests` integration test boots the full daemon on a random port and exercises the complete round trip — remember → list → recall → forget — against the real store. The `ServiceScriptTests` verify the packaging shell scripts (launchd, systemd, Windows service) produce the expected output without a running daemon.
