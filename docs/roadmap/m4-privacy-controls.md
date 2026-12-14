# M4 — Privacy controls

- **Status:** proposed; not yet confirmed by the owner
- **Depends on:** nothing
- **Unblocks:** [M5 Personal connectors](m5-personal-connectors.md) (email and messengers)
- **Roadmap:** [README](README.md)

## Goal

A person can connect their most sensitive sources (email, private messages, health and money
documents) and know where each space's data can and cannot go.

## Why

Personal knowledge is far more sensitive than a coding session. The
[harvester design](../phases/phase-16-knowledge-harvesters.md) already put email last "since it
has the highest privacy risk". Today:

- One set of model slots serves every space (providers and slot assignments are saved in the
  daemon's database, [phase 21](../phases/phase-21-model-slots.md)). Pointing a slot at a hosted
  service sends every space's content there.
- The database file is not encrypted
  ([POTENTIAL_FEATURES #18](../POTENTIAL_FEATURES.md)).
- Source credentials sit in one file that only the user can read
  ([`HarvestSecretStore`](../../modules/daemon/src/main/java/dev/alvo/pieria/harvest/HarvestSecretStore.java)),
  not in the operating system's keychain.

## Scope

- **Per-space model policy.** Each space is *local only* or *may use* a named hosted provider. The
  policy covers every model call made for that space: extraction, embeddings, synthesis, the
  importance classifier (including [M1](m1-now.md)'s Jev option), and clusters and wiki. A call
  that would break the policy fails, and the space shows it. It never falls back silently.
- **Policy across the space tree.** Child spaces inherit the parent's policy and may only tighten
  it ([phase 17](../phases/phase-17-hierarchical-profiles.md)). A recall across several spaces
  that would send a local-only space's memories to a hosted synthesis model uses the strictest
  policy in its scope.
- **Encryption at rest** for the embedded database. Check first that SQLCipher works with
  sqlite-vec, FTS5 and the native build. The key is kept in the OS keychain.
- **Source credentials** move into the OS keychain where one is available.
- **A visible record of what left the machine.** Per space: which provider, how many calls, when.
  The data already exists in the inference usage counters (`profile_inference_usage`).

## Out of scope

- Multi-user access control ([POTENTIAL_FEATURES #19](../POTENTIAL_FEATURES.md); server mode is
  parked).
- Redacting content before sending it to a hosted model.

## Exit criteria

- A test proves a local-only space never triggers a call to a hosted provider, on any path.
- The database file can't be read without the key. The native build still works: the owner runs
  `nativeCompile`.
- The console shows each space's policy and the record of hosted calls.

## Builds on

- [Phase 7](../phases/phase-7-remote-chat-providers.md): remote chat providers
- [`EffectiveConfigResolver`](../../modules/daemon/src/main/java/dev/alvo/pieria/config/EffectiveConfigResolver.java):
  per-space settings
- [`modules/daemon/src/main/java/dev/alvo/pieria/model/`](../../modules/daemon/src/main/java/dev/alvo/pieria/model/):
  `ModelGateway` and usage accounting

## Sub-plans

| Sub-plan | Status | Link |
|---|---|---|
| Per-space model policy (design) | not started | — |
| Encryption at rest (spike, then design) | not started | — |

## Open questions

- **Should a new space default to local only?** That's safest, but slower and weaker on small
  machines.
- **Should one space be allowed several providers?** For example, local embeddings with hosted
  synthesis.
