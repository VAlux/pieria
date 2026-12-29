-- The checkouts a profile scanned. repository is the id that code_files and dependency_targets carry. It stays when the
-- folder moves: a new folder with the same remote takes over the row of one that is gone. Two folders that both exist
-- stay two repositories. remote is a hash.
CREATE TABLE code_checkouts (
  profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
  repository TEXT NOT NULL,
  root TEXT NOT NULL,
  remote TEXT,
  -- When the last complete scan started. A file checked before that was not read by it.
  scanned_at TEXT,
  PRIMARY KEY(profile_id, repository),
  UNIQUE(profile_id, root)
);

-- Suggested links a person turned down. target_id is a hash; a dismissed target needs no row of its own.
CREATE TABLE dependency_dismissals (
  revision_id TEXT NOT NULL REFERENCES assertion_revisions(id),
  target_id TEXT NOT NULL,
  profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
  PRIMARY KEY(revision_id, target_id)
);
