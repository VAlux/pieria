-- What changed at an outside source, and which of it a person has to decide on. Only ids, digests and states are kept:
-- text is read from the revision history when somebody looks, so forgetting it needs nothing here.

-- The last completely read version of an item. lifetime is the item's ingest session: an item that was deleted and
-- returns gets a new one. sequence is the temporal transaction the version was complete at.
CREATE TABLE source_items (
  lifetime TEXT PRIMARY KEY,
  profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
  source_id TEXT NOT NULL,
  item TEXT NOT NULL,
  raw INTEGER NOT NULL,
  digest TEXT NOT NULL,
  version INTEGER NOT NULL,
  sequence INTEGER NOT NULL
);
CREATE INDEX idx_source_items_source ON source_items(source_id);

-- Its parts that keep their name between versions: a turn's id, a document part's label.
CREATE TABLE source_fragments (
  lifetime TEXT NOT NULL REFERENCES source_items(lifetime) ON DELETE CASCADE,
  locator TEXT NOT NULL,
  digest TEXT NOT NULL,
  PRIMARY KEY(lifetime, locator)
);

-- One row per change of one part, '' being the whole item. A change against a person's correction names its assertion and
-- stays one row while it is pending. previous and latest are memory ids as JSON.
CREATE TABLE source_changes (
  position INTEGER PRIMARY KEY AUTOINCREMENT,
  id TEXT NOT NULL UNIQUE,
  profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
  source_id TEXT NOT NULL,
  lifetime TEXT NOT NULL,
  item TEXT NOT NULL,
  locator TEXT NOT NULL,
  state TEXT NOT NULL CHECK(state IN ('new','changed','reprocessed','converged','disputed','gone')),
  accepted_digest TEXT,
  digest TEXT,
  previous TEXT NOT NULL,
  latest TEXT NOT NULL,
  recorded_at TEXT NOT NULL,
  updated_at TEXT NOT NULL,
  assertion_id TEXT,
  correction_lifetime TEXT,
  pending INTEGER NOT NULL DEFAULT 0,
  revision INTEGER NOT NULL DEFAULT 0,
  resolution TEXT,
  applied_token TEXT,
  result TEXT
);
CREATE INDEX idx_source_changes_profile ON source_changes(profile_id, pending, position);
CREATE INDEX idx_source_changes_lifetime ON source_changes(lifetime);
CREATE UNIQUE INDEX idx_source_changes_pending ON source_changes(assertion_id) WHERE pending = 1;

-- Every version a pending comparison went through.
CREATE TABLE source_change_steps (
  change_id TEXT NOT NULL REFERENCES source_changes(id) ON DELETE CASCADE,
  step INTEGER NOT NULL,
  before_digest TEXT,
  after_digest TEXT,
  recorded_at TEXT NOT NULL,
  PRIMARY KEY(change_id, step)
);

-- What the person last decided against, per correction. known are all statements of that part at the time, so an
-- edit elsewhere does not ask again; shown are the ones the comparison was about.
CREATE TABLE source_baselines (
  assertion_id TEXT PRIMARY KEY,
  profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
  lifetime TEXT NOT NULL,
  digest TEXT,
  override_revision TEXT NOT NULL,
  known TEXT NOT NULL,
  shown TEXT NOT NULL,
  ends_rivals INTEGER NOT NULL
);

-- All that is left of an item deleted at its source.
CREATE TABLE source_deletions (
  profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
  source_id TEXT NOT NULL,
  day TEXT NOT NULL,
  items INTEGER NOT NULL,
  PRIMARY KEY(profile_id, source_id, day)
);
