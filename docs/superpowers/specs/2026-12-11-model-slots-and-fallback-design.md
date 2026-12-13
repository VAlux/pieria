# Model slots, saved providers and fallback — design

Status: draft for approval · 2026-12-13

## Intent

Today the daemon talks to exactly one LLM provider, fixed at startup from `pieria.provider.*` and
`pieria.model.*` in `pieria.properties`. Changing it means editing settings and restarting, and a
remote provider that runs out of quota or rate-limits makes model work fail until it recovers.

The user wants to keep several provider setups at once (a remote provider and a local Ollama, say),
mix them per kind of work, switch between them without retyping anything, and have work fall back to
another provider automatically when the first one's limits are exceeded.

## The model

**Three slots**, one per kind of model work:

| Slot | Today's knob | Used by |
|------|--------------|---------|
| `small` | `pieria.model.extraction-model` | extraction, verification, classification, graph, query analysis, rerank labels, importance assessment, conflict classification, trace recipes |
| `big` | `pieria.model.synthesis-model` | recall synthesis, wiki, cluster synthesis, code summaries, eval judging |
| `embedding` | `pieria.model.embedding` | vectorization, query embeddings |

**Saved providers** are named connections: name, dialect (`openai` | `azure`), base URL, API key,
Azure API version, and a max-concurrent-calls limit. A provider is stored once and referenced by any
number of slots.

**Each slot has one primary and at most one fallback.** Each of these is an *assignment*: a provider
plus a model name (Azure: deployment name), plus model-specific settings (below). So at most three
assignments are active and three are fallbacks. A fallback has no fallback of its own.

Slots mix freely: `small` and `big` on a remote provider, `embedding` on local Ollama, and so on.

Everything is daemon-wide, not per memory profile, as provider settings are today.

## Goals

- Save any number of providers; assign each slot a primary and an optional fallback from them.
- Switch the `small` and `big` slots, and any fallback, while the daemon runs — no restart.
- On a rate limit or outage of a primary, continue on the fallback, visibly, and return to the
  primary once it has had time to recover.
- Remove provider and model configuration from the file-based config entirely; the database is the
  only source of truth.
- Existing installs upgrade with no manual step and keep running against the same provider and models.

## Non-goals

- Per-profile provider or slot choices.
- Fallback chains longer than one, load balancing, or routing by cost or latency.
- New wire dialects (native Anthropic, Bedrock, …). Dialects stay `openai` and `azure`.
- OS keychain storage for API keys.
- Falling back on deterministic failures (400, 401/403, 404).
- Automatically regenerating assets after a model change. The user decides, per asset, using the
  provenance stamp.
- Mixing vectors from different embedding models.

## Anti-goals (a failure even if it "works")

- **Silent fallback.** If a slot is on its fallback, the user must be able to see it (status, console,
  log), and every stored result must say which model made it. Quality may differ on a fallback model,
  and that must never be invisible.
- **Hiding configuration mistakes.** A wrong key, model name or rejected request must surface as an
  error, not be papered over by the fallback.
- **A corrupted vector index.** No path may write vectors from a different embedding model or width
  into the index.
- **Leaking API keys** through any API response, log line, export, error message or status payload.

## Constraints

- Single daemon, single writer: all reads and writes of providers and slots go through the daemon's
  REST API. The CLI and console never open the DB.
- Native image: provider clients are built at runtime (no `@ConditionalOnProperty`), as
  `ProviderModelConfig` already does today.
- The existing transient/deterministic split in `ModelFailures.isTransient` stays the single
  definition of "worth retrying".
- Tests use fake gateways; no Ollama or network in CI.

## Approaches considered

- **A. Keep everything in `pieria.properties`** with dynamic keys (`pieria.providers.<name>.*`,
  `pieria.slots.small.primary=…`), re-read on save. Rejected: the console's settings screen and
  `GlobalConfigService` are built on a fixed schema of known keys, so a list of named providers needs
  a custom editor anyway, plus a file-reload path, since Spring binds properties once at startup.
- **B. Providers and slots in the daemon's database** behind REST and a console screen. **Chosen by
  the user.** It matches how the daemon already manages named, live entries (profiles, harvest
  sources) and keeps the fixed-key settings screen untouched. Cost: API keys now live in the SQLite
  file (plain text, as they are in the properties file today), and providers are no longer
  hand-editable.
- **C. A separate `providers.toml`** with file watching. Rejected: a third config file, plus reload
  logic, plus collisions between console writes and hand edits.

The user also chose to **remove provider configuration from the file-based config entirely**, rather
than keeping API keys in the properties file.

## What moves out of the file config

Removed from `pieria-default.properties`, `PieriaProperties`, `config-schema.json`, the console
settings schema and docs:

- `pieria.provider.*` (base-url, api-key, name, type, api-version)
- `pieria.model.extraction-model`, `synthesis-model`, `embedding`, `embedding-dimension`
- `pieria.model.max-concurrent-structured-calls` → per provider (a hosted provider takes 16–32, a
  single-GPU Ollama gains nothing past 4, so the limit belongs to the connection)
- `pieria.model.reasoning.disabled-effort` / `enabled-effort` → per assignment (`none` suits Qwen on
  Ollama, while OpenAI reasoning models need `minimal`/`low`, so the value belongs to the model)
- `pieria.stats.spend.*` (per-tier prices) → per assignment input/output price (a local model costs
  nothing; a remote one does, and a fallback may differ from its primary)

**Stays in the file**, because it describes the pipeline and not the provider: `pieria.model.retry.*`,
the reasoning on/off switches (`reasoning.structured`, `reasoning.synthesis`, `reasoning.stages.*`),
wiki timeouts, and every other non-provider knob. New file setting:
`pieria.model.fallback.cooldown` (default 5 minutes, see below).

`ProviderEnvironmentPostProcessor` goes away; the `/v1` base-URL normalisation it performs moves into
client construction for the `openai` dialect. The Spring AI OpenAI autoconfiguration must still back
off cleanly with no `spring.ai.openai.*` values set.

## Data

New Flyway migration with two tables (names are the builder's call):

- **providers**: id, unique name, dialect, base_url, api_key, api_version, max_concurrent_calls,
  created/updated timestamps.
- **slot_assignments**: slot (`small` | `big` | `embedding`), role (`primary` | `fallback`), provider
  id, model name, reasoning disabled/enabled effort (chat slots), input/output price per million
  tokens, embedding dimension (embedding slot only, recorded from a probe). Unique on (slot, role).
  Every slot always has a primary.

A provider referenced by any assignment cannot be deleted; the API answers 409 naming the slots.

## Upgrade and first start

On startup, if the providers table is empty:

1. Read the legacy keys (`pieria.provider.*`, `pieria.model.extraction-model` etc. and the other
   moved keys) from the environment as it is bound today: the user's `pieria.properties`, falling back
   to the shipped values when a key is absent there.
2. Create one provider from them, named after `pieria.provider.name` (default `ollama`), and assign
   it as the primary of all three slots, with the moved per-model and pricing values. No fallbacks.
3. Remove the migrated keys from the user's `pieria.properties` (`PropertiesFileEditor`, which keeps
   comments), so the API key does not linger in two places. Log one line listing what moved.

On a fresh install with no legacy keys this yields the same local Ollama setup shipped today, so the
shipped defaults now live in the seed code instead of `pieria-default.properties`.

The embedding primary's model and dimension must produce the same vector-index identity the install
already has, so the upgrade does not trigger a re-embed (see Embeddings).

If seeding fails, the daemon fails to start with a clear message rather than running with no
provider.

## Runtime: the slot router

A new component (call it `ModelSlots`) replaces the fixed `extractionChatClient`,
`synthesisChatClient`, `wikiChatClient` and `EmbeddingModel` beans as what `OpenAiModelGateway`
calls through.

- For each slot it holds an immutable snapshot: primary client, optional fallback client, their model
  names and per-model settings.
- Concurrency: one limiter **per provider**, replacing today's single process-wide
  `StructuredCallLimiter`, with the **same scope as today**: it gates only the structured `small`-slot
  calls (extraction, verification, classification). Recall synthesis, wiki and embeddings stay
  ungated, so a large onboarding run on a local Ollama with limit 4 cannot delay recall or the
  EVIDENCE tier's query embedding. Assignments on the same provider share its limiter; a `small`
  primary and fallback on different providers each count against their own.
- On a change saved through the API, it builds the new clients and swaps the snapshot atomically.
  Calls already in flight finish on the old clients; new calls use the new ones.
- The wiki client keeps its special transport (no SDK retries, wiki timeout), built per `big`
  assignment.
- `ModelProviderAdapter` becomes per assignment (chosen from the provider's dialect), not a singleton.

Live switching covers `small`, `big`, and the embedding **fallback**. Changing the **embedding
primary** to a different model or width is the one change that needs a restart (see below).

## Fallback behaviour

Per slot, independently:

1. A call goes to the primary and runs under `ModelCallRetry` exactly as today.
2. If it still fails and `ModelFailures.isTransient` says the failure is transient (429, 408, 5xx,
   connection failure, timeout), and the slot has a fallback, the slot **switches to its fallback**
   and the same call is retried there, under the same retry policy.
3. Deterministic failures (400/422, 401/403, 404, unknown host) never switch; they surface as today.
4. The slot stays on the fallback for a cooldown: the provider's `Retry-After` value when the 429
   carries one, otherwise `pieria.model.fallback.cooldown`. After the cooldown, the next call tries the
   primary again; success returns the slot to the primary, a transient failure goes back to the
   fallback with a fresh cooldown.
5. If the fallback also fails, the call fails with the fallback's error, as a single-provider failure
   does today, and the error says both were tried.
6. Fallback state is in memory only; a restart starts every slot on its primary.

**The fallback is a first-class model, not a degraded mode** (user decision). Every caller —
interactive or background: ingestion, recall, sleep, wiki, clusters, code summaries, assessment,
harvest — uses it the same way when the slot is on its fallback. Nothing pauses waiting for the
primary. What makes this safe is provenance (next section): every stored result says which model made
it, and the user decides what to redo.

Fallback is a property of the call path inside the gateway, so every caller gets it without change. Callers that already catch model failures
and degrade (graph, rerank, conflicts) keep degrading only if both members fail.

**Visibility:**
- A WARN log line on each switch and each return, with slot, from/to provider and model, and the
  sanitized reason (`ModelFailures.describe`).
- The status endpoint reports, per slot: primary and fallback (provider name + model), which one is
  serving, since when, cooldown end, and the last switch reason.
- Usage accounting records which assignment served each call (slot + role + provider name + model).

**Spend:** the cost of a call is computed from the serving assignment's price **when it is recorded**
and stored with it, so replacing or deleting an assignment never reprices history. Existing per-tier
rows in `profile_inference_usage` are attributed at upgrade to the seeded primaries, priced with the
`pieria.stats.spend.*` values being migrated. The stats view (console and `ProfileStatsCommand`)
stays per tier, with a breakdown by provider and model underneath.
- The console shows a "on fallback since …" badge on the slot.

## Model provenance on generated assets

User decision: anything the daemon generates with a chat model and keeps is stamped with the exact
model that produced it, so after a model change the user can see what each asset was made with and
choose what to regenerate. A model change never marks assets stale or regenerates them by itself.

**The stamp** (`generated_by`): slot, role (`primary` | `fallback`), provider name and model name at
the time of the call, and the instant. Provider *name*, not id, so the stamp still reads correctly
after the provider is edited or deleted. It is written by Java from the router's answer to "who served
this call", never by the model.

**What gets stamped:**

| Asset | Regenerable on demand | Notes |
|-------|----------------------|-------|
| Wiki page versions (`wiki_pages` / its versions) | yes, per page | the main case |
| Cluster syntheses (`cluster_syntheses`) | yes, per cluster | |
| Code summaries | yes, through the existing code-summary paths | |
| Importance assessments (`memory_assessments`) | yes, through the existing re-assess | |
| Memories (extraction) | no — re-ingest is the existing path | stamped in the payload for visibility only |
| Recall answers | not stored | the recall response says which model answered and whether it was a fallback |

Embeddings need no stamp: the embedding rule below guarantees one model per index.

**Wiki and cluster fingerprints stop including the model.** Today `WikiService.rendering()` hashes the
synthesis model into every page's fingerprint, so changing the model marks every page stale and a
fallback switch mid-job fails it as `inputs_changed`. The model leaves the fingerprint (prompt version,
reasoning settings and evidence stay), so a switch or a model change no longer invalidates anything;
staleness means "the evidence changed", as it should. Pages already stored keep their fingerprints
valid through the upgrade (the builder decides how: recompute, or a one-time migration), and existing
versions are stamped with the then-configured synthesis model as `primary`.

**Regenerating on demand with a chosen model.** The user's expected flow: a page was written by
fallback A; they change the fallback to model B and regenerate that page with B. So every on-demand
regenerate (the existing wiki `POST …/pages/{id}/evaluate`, cluster and code-summary equivalents,
re-assess) accepts an optional `use: primary | fallback`. Omitted, the slot routes normally (primary,
or fallback while cooling down). `use: fallback` forces the slot's current fallback for that job and
does **not** fall back to the primary if it fails (the user asked for that model). Forcing `primary`
likewise does not fall back.

**Seeing it:** the console shows the stamp on each wiki page, cluster and summary ("written by
local-ollama · gemma4:12b-mlx (fallback)"), and its lists can filter by model so the user can find
"everything written by model X" after a change. The read APIs expose the stamp and accept the filter.

## Embeddings

The user chose: **an embedding fallback must serve the same embedding model and width**, typically
the same model on another server.

- Saving an embedding assignment probes it (the existing probe already embeds one word and reports
  the width) and records the width.
- Saving an embedding fallback is refused unless its model name and recorded width equal the
  primary's. Saving a different embedding primary while a fallback exists is refused unless the
  fallback is changed in the same request or removed.
- The vector-index identity (`SqliteVectorIndex.modelIdentity`) becomes **model name + width only**,
  without the provider's base URL and dialect, since by definition the same model on another server
  is compatible. The upgrade must not treat this identity change as a model change; the builder
  decides how (for example, a migration rewriting the stored identity).
- **Changing the embedding primary to another model or width** is destructive (all memories are
  re-embedded). The API requires an explicit acknowledgement, as the existing `locked` config tier
  does, and stores it as a **pending** change, together with any embedding fallback saved in the same
  request. Until the restart the daemon keeps serving the *running* embedding assignments, and the
  slots API shows both running and pending. At startup the pending change becomes running and the
  index is rebuilt at the new model and width: an acknowledged width change drops today's fail-fast
  in `verifyDimensionOrFail()` and rebuilds; an *unexpected* width mismatch (no pending change) still
  refuses to start, as today.
- **The serving guard:** the router never serves an embedding member whose model and width differ from
  the running index identity, whatever is saved. The "fallback must match" check on save compares
  against the running primary when no change is pending, and against the pending primary when one is.
- Changing only the embedding primary's *provider* (same model and width) applies live.
- Query embeddings at recall go through the slot router like everything else, so they fall back the
  same way. If both members fail, recall keeps today's behaviour without the vector channels.

## Privacy: remote providers

`HarvestSourceService.usesRemoteModelProvider` decides whether harvested text will leave the machine.
It now answers "remote" when **any** assignment, primary or fallback in any slot, points at a
non-loopback host, because a fallback can send the same text out at any moment. Every other place that
reads `properties.provider()` (status, bootstrap logging, eval metadata, wiki prompt hash, probe) moves
to the slot router or the registry.

## API

Daemon-wide, outside `/v1/profiles/{name}` (exact paths are the builder's call):

- Providers: list, create, update, delete. The API key is write-only: responses return
  `hasApiKey: true|false`, never the key; an update with no key keeps the stored one.
- Provider models: list what a saved provider reports (`/v1/models` via the adapter), for the
  console's model pickers.
- Slots: read all three; set a slot's primary and/or fallback; clear a fallback. Validation as above.
  Response says whether the change is live or needs a restart.
- Test: the existing provider probe, extended to probe a saved provider or an unsaved draft for a
  given slot and model.
- Status: the existing status endpoint gains the per-slot view described under Visibility.

## Console

One screen, replacing the provider section of the settings page:

```
Providers                                          [+ Add provider]
  remote-openai   openai  https://api.openai.com   key ●   limit 24   [edit] [test]
  local-ollama    openai  http://127.0.0.1:11434   key —   limit 4    [edit] [test]

Model slots
  Small        primary   remote-openai · gpt-x-mini          ● serving
               fallback  local-ollama · qwen3.5:9b-mlx
  Big          primary   remote-openai · gpt-x               ▲ on fallback since 14:02 (rate limited)
               fallback  local-ollama · gemma4:12b-mlx         back to primary at 14:07
  Embedding    primary   local-ollama · mxbai-embed-large (1024)
               fallback  —
```

Model pickers list the provider's reported models and allow free text. Changing the embedding primary
model shows the re-embed warning and the acknowledgement.

## CLI

Since providers are no longer in a file, a headless install needs a way to manage them without the
console: a `pieria models` command group (list providers and slots, add/update/remove a provider, set
or clear a slot's primary/fallback, test). Names and flags are the builder's call; it talks to the
daemon's REST API only.

## Other consumers

- **Sleep** uses `isExtractionModelUsable()`; it is true when the `small` primary or its fallback lists
  the model.
- **Bootstrap / first-run model checks** check the slot router's primaries.
- **Eval harness** (`LiveDaemon`, `LiveModelGatewayFactory`) reads provider settings from
  `PieriaProperties` today and must keep working; the builder decides how eval configures slots (for
  example, flags that seed the registry of its throwaway database).

## Documentation

Update `AGENTS.md` (architecture constraints: slots, fallback, embedding rule), `docs/SPEC.md`, the
daemon README and `pieria-default.properties` comments, and the console settings docs. Add a phase
document under `docs/phases/` in the existing style.

## Testing

- Unit: fallback state machine (switch, cooldown with and without `Retry-After`, return, double
  failure, deterministic failures never switch); embedding compatibility validation; API-key
  write-only behaviour; legacy-key seeding and file key removal; remote-provider check across all
  assignments.
- Gateway tests with fake clients for each slot member, asserting a call on the primary that keeps
  returning 429 completes on the fallback.
- API tests for provider CRUD, slot updates, 409 on deleting an in-use provider, and the restart flag
  for an embedding-primary model change.
- Provenance: each stamped asset records the serving member (including after a mid-job switch);
  a model change leaves wiki and cluster fingerprints unchanged; `use: fallback` regenerates with the
  fallback and fails rather than using the primary; existing wiki versions survive the upgrade valid
  and stamped.
- Embedding pending change: the router never serves a member that mismatches the running index; an
  acknowledged width change rebuilds at startup; an unacknowledged mismatch still refuses to start.
- Upgrade test: a properties file with today's keys → one provider, three primaries, keys removed from
  the file, unchanged vector-index identity (no re-embed).

## Left to the builder

Table and column names, REST paths and DTO shapes, where the `generated_by` stamp is stored per asset
(columns or payload), how existing wiki fingerprints are kept valid, CLI command names and flags, the router's class
structure, how the vector-index identity is migrated, how eval configures slots, phase-doc numbering,
and console component layout within the sketch above.
