# Server mode on PostgreSQL

- **Status:** parked; designed in outline (phase 6), not built
- **Depends on:** nothing
- **Roadmap:** [README](README.md)

## Goal

An opt-in server that several people share, with the same API and pipelines as the local daemon.

## Why it's parked

Pieria is now for one person, who needs several devices more than several users. This page keeps the
requirements in case that changes.

## Scope

- **A PostgreSQL store behind `MemoryStore`:** `JSONB` payloads, `TIMESTAMPTZ` times, generated text
  search columns, and pgvector with an HNSW index.
- **The same behaviour as SQLite,** proved by contract tests that run against both. That includes
  [bi-temporal visibility](shipped/bi-temporal-truth.md), the
  [graph](shipped/graph-and-clusters.md) and the [code index](shipped/developer-features.md), all of
  which exist only on SQLite today.
- **Sign-in required.** Tokens to start with, and never an open public port by default.
- **One person can't reach another's profile.** Prefer row-level security, designed together with
  connection pooling so one request's profile can't leak into the next.
- **Import from a local export,** repeatable, checked as untrusted input, and re-embedded on the server.
- **An operations guide:** versions, settings, migrations, sign-in, backup and restore.

## Out of scope

- Any change to local mode, which stays the default.

## Exit criteria

- Server mode starts only when it is configured, and refuses requests without credentials.
- Isolation tests cover reading, recall, listing, export, forgetting and replacing.
- A local export imports twice without duplicates.
- `./gradlew test` passes, with the PostgreSQL tests on Testcontainers.

## Builds on

- [`MemoryStore`](../../modules/daemon/src/main/java/dev/alvo/pieria/storage/MemoryStore.java)
- [POTENTIAL_FEATURES #16, #17 and #19](../POTENTIAL_FEATURES.md): change events, other backends, and
  access control
