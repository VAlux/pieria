# Phase 21 - Model slots, fallback and provenance

## Current status

Implemented on the `feature/model-slots-fallback` branch: schema (`V17__model_slots.sql`,
`V18__generated_by.sql`, `V19__assessment_queue_use_role.sql`), slot routing with fallback, the
`/v1/models/*` API, the `pieria models` commands, the console's Models page, and `generated_by` on
every generated result. The design is in
`docs/superpowers/specs/2026-12-11-model-slots-and-fallback-design.md`.

## Context

Pieria had one model provider, set in a config file: one base URL and key, an extraction model, a
synthesis model, an embedding model and its width. A rate limit or an outage on that provider
stopped every ingest and recall, changing anything meant editing a file and restarting, and nothing
said which model had written a memory or a wiki page.

Model access is now three **slots** (`small`, `big`, `embedding`). Each has a primary and at most
one fallback, each naming a saved provider and a model on it. Providers and assignments live in
SQLite and change from the console, `pieria models` or the API.

**Decisions:**

1. Fallback is first-class, not a retry setting: a slot has a second model of its own, usually on
   another provider.
2. The switch happens only on a transient failure (`ModelFailures.isTransient`: 429, 408, 5xx,
   timeout, connection failure) after `ModelCallRetry` has used its attempts. A 400/422, 401/403,
   404 or unknown host never switches, because the fallback would fail the same way and the person
   needs to see the error.
3. The cooldown is the provider's `Retry-After` (seconds or an HTTP date), capped at 24 hours, else
   `pieria.model.fallback.cooldown` (default `5m`, needs a restart). After it, the next call tries
   the primary again. The state is in memory only; a restart starts on the primaries.
4. A fallback has no fallback, and a slot has at most one.
5. Everything is daemon-wide. There is no per-space provider or slot.
6. Every generated result records the model that made it (`generated_by`), so the person can see it,
   filter by it and regenerate with the other one.
7. An embedding change is a re-embed, so it is never silent (see below).
8. API keys are stored in the database and are write-only.
9. No backward compatibility. `pieria.provider.*`, `pieria.model.extraction-model`,
   `synthesis-model`, `embedding`, `embedding-dimension`, `max-concurrent-structured-calls`, the
   reasoning effort keys and `pieria.stats.spend.*` are gone and not read. Retry, the reasoning
   on/off switches and the wiki timeouts stay in the file.

**First start.** With no saved provider the daemon saves a local Ollama provider (`ollama`,
`http://127.0.0.1:11434`, key `ollama`, dialect `openai`, 8 concurrent calls) and assigns
`qwen3.5:9b-mlx` to `small`, `gemma4:12b-mlx` to `big` and `mxbai-embed-large` (width 1024) to
`embedding`, with effort `none` when thinking is off and no prices. Values from an old config file
are not carried over, so an existing `memories_vec` was built by a model this start cannot serve: when
its width differs from the seeded one it is rebuilt at the new width with a warning, rather than
refusing to start with nothing saved to correct.

**How a call is routed.** The router tries the primary, with `ModelCallRetry`. On a transient
failure that survives the retries it records the cooldown and the failure kind and HTTP status (never
provider text) and calls the fallback; while the cooldown is in the future the slot serves from the
fallback and status reports `serving: "fallback"`. Calls already in flight on the primary that fail
during the cooldown do not switch again: they only extend the cooldown when theirs ends later, and
never shorten it. If the fallback fails too, the failure surfaces. Errors that reach a user (API
bodies, task and sleep-run errors) carry the provider's own text only for HTTP 400, 404 and 422, where
it names the model to fix (`ModelFailures.forUser`).
Wiki generation makes one attempt per member (`callOnce`) and still falls back. A forced role (`use:
primary|fallback`) calls that member only and never falls over; `409 {code: "no_fallback", message}`
when the slot has none, the same on every endpoint that takes `use`. Readiness (`isExtractionModelUsable`) follows the router: judged on the fallback while the slot
cools down on it, otherwise on the primary when it is reachable, and on the fallback only when the
primary is not.

**Embedding changes and the vector index.** The index is identified by `hash(model, width)`. An
embedding fallback must match the effective primary's model and width, and the serving guard never
serves a member that does not match the running index. Changing the embedding model or width needs
`acknowledgeReembed`; without it the API answers `400 reembed_required`. An acknowledged change is
stored as pending (`restartRequired`) and promoted at the next start, when `memories_vec` is rebuilt
at the new width and every memory is re-embedded. The same model and width on another provider
changes nothing in the index, so it is live.

**Saving.** A save validates and builds every affected member before the first write, under one lock,
so a bad request leaves nothing half saved. Azure needs a key, `maxConcurrentCalls` must be at least
1, and a provider a slot still references cannot be deleted (`409 provider_in_use`, listing its
slots). A saved key is only sent to its own provider's base URL: changing the URL without a key is
`400 api_key_required`, and a move to a loopback URL saves an empty key. A key never appears in a
response, a log line, an exception message, a status payload or a `toString`.

**Provenance.** `generated_by` (provider and model) is stamped on:

- memories: every small-slot member that served during that ingest;
- code summaries (`use` on index picks the role);
- recall answers (`answeredBy`);
- wiki versions: the version id hashes the provider and model, and the prompt fingerprint
  `wiki-prompt-2` leaves the model out so a model change does not mark pages stale. A page is
  regenerated with `use`; the `generatedModel` filter on the directory and search keeps the ancestor
  directories of matching pages so the tree stays connected;
- cluster summaries: `use` on regenerate, and the list takes `generatedModel`. An identical body
  only re-stamps the synthesis when it is the one currently published for the same structure revision
  and inputs; otherwise (an older body coming back, A then B then A) it is published as a new
  synthesis with its own memory, so as-of reads keep their history and the wiki is notified;
- assessments: `use` on reassess, and `/now` items carry `generatedBy`. The role is saved on the
  queue rows (`assessment_queue.use_role`) so a forced re-assess survives a restart; a re-stamped row
  starts its attempts again, and a forced failure counts as an attempt. A re-assess asked with another
  `use` while one runs is `409 reassess_running`; the same `use` joins the running one.

Spend is recorded per serving model and priced when it is recorded (`profile_inference_spend`), so a
later price change does not rewrite history.

**Surfaces.** `/v1/models/providers`, `/v1/models/slots` and `/v1/models/test`; `/pieria-status`
carries `slots` and no URLs and `ApiVersion` is 4; `pieria models list | provider add|update|remove
| slot set|clear-fallback | test` (keys on `--api-key-stdin`; `slot set` keeps the values it is not
given); the console's Models page; and `--models <file>` for the eval harness.

## What shipped beyond or differently from the spec

- Status reports `serving: "fallback"` only while the cooldown is in the future.
- `lastSwitchReason` is the failure kind plus HTTP status. A failed model test reports the same way.
- The Models page and `pieria models list` show pending embedding changes next to the running ones.
- A raw `PUT /v1/models/slots/{slot}` replaces the role it is given in full (efforts and prices left
  out take the shipped defaults); the CLI keeps unspecified values from the existing assignment.

## Exit check

- Point `small` at a provider that returns 429, with a working fallback: ingest still completes,
  status shows `serving: "fallback"` until the cooldown ends, then the primary is tried again.
- Change the embedding model without `--acknowledge-reembed`: refused with `reembed_required`; with
  it, the change is pending until a restart, after which every memory is re-embedded.
- A memory, a wiki page, a cluster summary and a recall answer each name the model that wrote them.
