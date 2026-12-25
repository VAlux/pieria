# Models: slots, fallback and provenance

- **Status:** shipped, December 2026 (phase 21). Replaces the hosted chat providers planned in
  phase 7.
- **Supports:** [M4 Privacy controls](../m4-privacy-controls.md),
  [M6 Install for everyone](../m6-install-for-everyone.md)
- **Roadmap:** [README](../README.md)

## Goal

Choose which model does which job, keep working when a provider is down, and always know which model
wrote what.

## Why

There was one provider, set in a file. A rate limit or an outage stopped every ingest and recall, any
change meant editing the file and restarting, and nothing recorded which model had written a memory.

## Decisions

- **Three slots:** `small` for structured stages, `big` for synthesis, `embedding`. Each has a
  primary and at most one fallback. A fallback has no fallback of its own.
- **Only a transient failure switches:** 429, 408, 5xx, a timeout or a connection failure, after the
  retries are used up. A 400/422, 401/403, 404 or unknown host never switches, because the person
  needs to see that error.
- **The cooldown** is the provider's `Retry-After`, capped at 24 hours, else
  `pieria.model.fallback.cooldown` (5 minutes). It lives in memory, so a restart starts on the
  primaries.
- **A forced role never falls over.** `use: primary|fallback` calls that member only, and answers
  `409 no_fallback` when the slot has none.
- **An embedding change is never silent.** The fallback must match the primary's model and width.
  Changing either needs `acknowledgeReembed`, waits for the next start, then re-embeds everything. The
  same model on another provider is live at once.
- **Everything is daemon-wide.** Per-space model policy belongs to [M4](../m4-privacy-controls.md).
- **Metered API keys only.** Consumer subscriptions are never reused.
- **Keys are write-only.** They are stored in the database and sent only to their own provider's base
  URL. Changing that URL without a key is `400 api_key_required`; moving to a loopback URL clears it.
- **No compatibility with the old file settings.**

## What shipped

- **First start** saves a local Ollama provider and assigns all three slots.
- **Routing.** While a slot cools down it serves from the fallback, and status says so. Calls already
  in flight can extend the cooldown but never shorten it. If the fallback fails too, the failure
  surfaces. Wiki writing makes one attempt per member and still falls back.
- **Readiness follows the router,** so background work waits only when the slot has nothing to call.
- **Safe saves.** Every affected member is validated and built before the first write. A provider that
  a slot uses can't be deleted (`409 provider_in_use`).
- **Safe errors.** A user sees the provider's own text only for 400, 404 and 422, where it names what
  to fix.
- **Provenance.** `generated_by` is stamped on memories, code summaries, recall answers, wiki
  articles, cluster summaries and importance assessments. Most can be regenerated with the other
  model through `use`.
- **Spend** is priced when it is recorded, so a later price change doesn't rewrite history.
- **Surfaces:** `/v1/models/*`, `pieria models`, the console's Models page, and `--models` for the
  evaluation harness.

A raw `PUT /v1/models/slots/{slot}` replaces the role it is given in full. The CLI keeps the values it
isn't given.

## Open work

Per-space policy and keychain storage are in [M4](../m4-privacy-controls.md).

## Built in

- [`model/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/model/)

## Design

- [Spec](../../superpowers/specs/2026-12-11-model-slots-and-fallback-design.md),
  [plan](../../superpowers/plans/2026-12-13-model-slots-and-fallback.md)
