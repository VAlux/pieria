-- Sleep: a background pass that settles recent memories (graph, contradictions, clusters). A memory
-- that has been through a pass carries the time and the run; NULL means it has never slept.
ALTER TABLE memories ADD COLUMN slept_at TEXT;      -- ISO-8601; NULL = never slept
ALTER TABLE memories ADD COLUMN sleep_run_id TEXT;
CREATE INDEX idx_mem_unslept ON memories (profile_id, created_at) WHERE slept_at IS NULL;

CREATE TABLE sleep_runs (
  id            TEXT PRIMARY KEY,
  profile_id    TEXT NOT NULL REFERENCES profiles (id) ON DELETE CASCADE,
  trigger_name  TEXT NOT NULL CHECK (trigger_name IN ('auto', 'manual')),
  task_id       TEXT,
  started_at    TEXT NOT NULL,                     -- also the slept_at written to memories
  finished_at   TEXT,
  state         TEXT NOT NULL CHECK (state IN ('running', 'succeeded', 'failed', 'cancelled', 'interrupted')),
  limit_applied INTEGER,
  memories_slept INTEGER NOT NULL DEFAULT 0,
  woke_early    INTEGER NOT NULL DEFAULT 0,
  stages        TEXT NOT NULL DEFAULT '[]',        -- JSON array, e.g. ["graph","contradictions","clusters"]
  result        TEXT,                              -- SleepResult JSON
  error         TEXT
);
CREATE INDEX idx_sleep_runs_profile ON sleep_runs (profile_id, started_at DESC);
