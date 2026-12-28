-- What a claim rests on. A person links one assertion revision to something the daemon can observe, and a change of that
-- thing asks for a review. Nothing here changes a memory. Freshness itself is not stored: it is the comparison of the
-- accepted fingerprint with the last observation, made when it is read.

-- Which checkout a file was indexed from. NULL only for rows written before this column, which are read once more.
ALTER TABLE code_files ADD COLUMN repository TEXT;
ALTER TABLE code_symbols ADD COLUMN body_hash TEXT;
-- When the stored content was last confirmed to be the current one, which indexed_at and last_seen_run do not say.
ALTER TABLE code_files ADD COLUMN checked_at TEXT;
ALTER TABLE harvest_items ADD COLUMN checked_at TEXT;

-- One observable thing per profile. container and item locate it by kind:
--   code_file      checkout, path              code_symbol    checkout, path, detail = symbol identity as JSON
--   harvest_item   source id, external id      document_part  document id, reader's locator as JSON
--   assertion      assertion id, ''
CREATE TABLE dependency_targets (
  id TEXT PRIMARY KEY,
  profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
  kind TEXT NOT NULL CHECK(kind IN ('code_file','code_symbol','harvest_item','document_part','assertion')),
  container TEXT NOT NULL,
  item TEXT NOT NULL,
  detail TEXT NOT NULL DEFAULT ''
);
CREATE INDEX idx_dependency_target_place ON dependency_targets(container, item);

-- What was last seen of a target. A new row only when that changed; seeing the same again moves checked_at. Assertions
-- have none, because their revisions are already versioned.
CREATE TABLE dependency_observations (
  id TEXT PRIMARY KEY,
  target_id TEXT NOT NULL REFERENCES dependency_targets(id) ON DELETE CASCADE,
  status TEXT NOT NULL CHECK(status IN ('present','moved','not_found','ambiguous','missing','unreadable')),
  fingerprint TEXT,
  moved_to TEXT,
  checked_at TEXT NOT NULL,
  recorded_from TEXT NOT NULL,
  recorded_to TEXT,
  from_sequence INTEGER NOT NULL,
  to_sequence INTEGER
);
CREATE INDEX idx_dependency_observation ON dependency_observations(target_id, from_sequence);
CREATE UNIQUE INDEX idx_dependency_observed ON dependency_observations(target_id) WHERE to_sequence IS NULL;

CREATE TABLE dependencies (
  id TEXT PRIMARY KEY,
  profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
  revision_id TEXT NOT NULL REFERENCES assertion_revisions(id),
  opened_sequence INTEGER NOT NULL
);
CREATE INDEX idx_dependency_profile ON dependencies(profile_id, opened_sequence);
CREATE INDEX idx_dependency_revision ON dependencies(revision_id);

CREATE TABLE dependency_versions (
  id TEXT PRIMARY KEY,
  dependency_id TEXT NOT NULL REFERENCES dependencies(id) ON DELETE CASCADE,
  action TEXT NOT NULL CHECK(action IN ('attach','confirm','relink','detach')),
  target_id TEXT NOT NULL REFERENCES dependency_targets(id),
  accepted TEXT NOT NULL,
  author TEXT NOT NULL,
  recorded_from TEXT NOT NULL,
  recorded_to TEXT,
  from_sequence INTEGER NOT NULL,
  to_sequence INTEGER
);
CREATE INDEX idx_dependency_version ON dependency_versions(dependency_id, from_sequence);
CREATE INDEX idx_dependency_version_target ON dependency_versions(target_id);
CREATE UNIQUE INDEX idx_dependency_current ON dependency_versions(dependency_id) WHERE to_sequence IS NULL;
