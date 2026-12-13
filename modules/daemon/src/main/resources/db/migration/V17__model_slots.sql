-- Saved model providers, the three model slots with their primary/fallback assignments, and
-- per-model spend. The old per-tier usage table is dropped; its counters are not carried over.

CREATE TABLE providers (
  id                   TEXT    PRIMARY KEY,
  name                 TEXT    NOT NULL UNIQUE,
  dialect              TEXT    NOT NULL,           -- openai | azure
  base_url             TEXT    NOT NULL,
  api_key              TEXT    NOT NULL DEFAULT '',
  api_version          TEXT    NOT NULL DEFAULT '',
  max_concurrent_calls INTEGER NOT NULL DEFAULT 8,
  created_at           TEXT    NOT NULL,
  updated_at           TEXT    NOT NULL
);

CREATE TABLE slot_assignments (
  slot               TEXT NOT NULL,                -- small | big | embedding
  role               TEXT NOT NULL,                -- primary | fallback
  state              TEXT NOT NULL CHECK (state IN ('running', 'pending')),
  provider_id        TEXT NOT NULL REFERENCES providers (id),
  model              TEXT NOT NULL,
  disabled_effort    TEXT NOT NULL DEFAULT '',
  enabled_effort     TEXT NOT NULL DEFAULT '',
  input_price        REAL NOT NULL DEFAULT 0,      -- per million tokens
  output_price       REAL NOT NULL DEFAULT 0,      -- per million tokens
  embedding_dimension INTEGER,                     -- embedding slot only
  updated_at         TEXT NOT NULL,
  PRIMARY KEY (slot, role, state)
);

DROP TABLE profile_inference_usage;

CREATE TABLE profile_inference_spend (
  profile_id        TEXT    NOT NULL REFERENCES profiles (id) ON DELETE CASCADE,
  tier              TEXT    NOT NULL,              -- EXTRACTION | SYNTHESIS | EMBEDDING
  role              TEXT    NOT NULL,              -- primary | fallback
  provider_name     TEXT    NOT NULL,
  model             TEXT    NOT NULL,
  calls             INTEGER NOT NULL DEFAULT 0,
  prompt_tokens     INTEGER NOT NULL DEFAULT 0,
  completion_tokens INTEGER NOT NULL DEFAULT 0,
  cost              REAL    NOT NULL DEFAULT 0,
  updated_at        TEXT    NOT NULL,
  PRIMARY KEY (profile_id, tier, role, provider_name, model)
);
