-- What clients did with delivered memories, only for spaces whose owner switched collection on. No text and nothing that
-- identifies a person, device or session is kept: run is a random id made by the daemon.

-- A row exists exactly while the space collects. Every write checks it, so switching off takes effect at once.
CREATE TABLE usage_collection (
  profile_id TEXT PRIMARY KEY REFERENCES profiles(id) ON DELETE CASCADE,
  started_at TEXT NOT NULL
);

-- A follow-up carries the day of the delivery it belongs to, so both expire together. after_delivery is 0 for an open
-- that no tracked delivery came before. complete, mentions and applies describe a delivery: whether the whole memory
-- arrived, and which follow-ups its client said it reports.
CREATE TABLE usage_events (
  profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
  run TEXT NOT NULL,
  revision_id TEXT NOT NULL,
  signal TEXT NOT NULL CHECK(signal IN ('delivered','opened','mentioned','applied')),
  actor TEXT NOT NULL CHECK(actor IN ('person','agent')),
  memory_id TEXT NOT NULL,
  day TEXT NOT NULL,
  client TEXT NOT NULL,
  complete INTEGER NOT NULL,
  mentions INTEGER NOT NULL,
  applies INTEGER NOT NULL,
  after_delivery INTEGER NOT NULL,
  PRIMARY KEY(profile_id, run, revision_id, signal, actor)
) WITHOUT ROWID;
CREATE INDEX idx_usage_events_day ON usage_events(day);
CREATE INDEX idx_usage_events_memory ON usage_events(memory_id);
