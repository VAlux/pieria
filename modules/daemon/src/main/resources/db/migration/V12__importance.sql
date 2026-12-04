-- Importance and urgency for the Now screen. A memory waits in the queue until it has been assessed;
-- an assessment is the model's (or a rule's) judgement; attention holds the person's corrections,
-- which are never written by the model and always win.

CREATE TABLE assessment_queue (
  memory_id   TEXT PRIMARY KEY REFERENCES memories (id),
  enqueued_at TEXT    NOT NULL,
  attempts    INTEGER NOT NULL DEFAULT 0,
  priority    INTEGER NOT NULL            -- 0: stored or revised; 1: backfill or re-assess, drained after
);
CREATE INDEX idx_assessment_queue_order ON assessment_queue (priority, enqueued_at);

CREATE TABLE memory_assessments (
  memory_id        TEXT PRIMARY KEY REFERENCES memories (id),
  profile_id       TEXT NOT NULL REFERENCES profiles (id) ON DELETE CASCADE,
  importance       TEXT NOT NULL CHECK (importance IN ('high','normal','low')),
  anchor_kind      TEXT NOT NULL CHECK (anchor_kind IN ('deadline','scheduled','none')),
  anchor_status    TEXT NOT NULL CHECK (anchor_status IN ('resolved','unresolved','none')),
  anchor_phrase    TEXT,
  anchor_value     TEXT,                    -- ISO date or date-time; a period's first day
  anchor_precision TEXT CHECK (anchor_precision IN ('datetime','day','week','weekend','month','year')),
  reason           TEXT,
  classifier       TEXT NOT NULL,           -- 'local', 'rule', later 'jev'
  model            TEXT,
  priorities_hash  TEXT,                    -- which priorities text this judgement saw
  assessed_at      TEXT NOT NULL
);
CREATE INDEX idx_assess_profile_anchor ON memory_assessments (profile_id, anchor_value);

CREATE TABLE memory_attention (
  memory_id          TEXT PRIMARY KEY REFERENCES memories (id),
  profile_id         TEXT NOT NULL REFERENCES profiles (id) ON DELETE CASCADE,
  importance         TEXT CHECK (importance IN ('high','normal','low')),
  anchor_kind        TEXT CHECK (anchor_kind IN ('deadline','scheduled','none')),
  anchor_value       TEXT,
  anchor_precision   TEXT CHECK (anchor_precision IN ('datetime','day','week','weekend','month','year')),
  pinned             INTEGER NOT NULL DEFAULT 0,
  dismissed_at       TEXT,
  updated_at         TEXT NOT NULL
);
CREATE INDEX idx_attention_profile ON memory_attention (profile_id);
