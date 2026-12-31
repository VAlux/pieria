-- A person's statement that a memory matters to any work under a folder. Unlike a dependency it compares nothing: a folder
-- has no content that could change. It belongs to one assertion revision, so a correction ends it.
CREATE TABLE folder_links (
  id TEXT PRIMARY KEY,
  profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
  revision_id TEXT NOT NULL REFERENCES assertion_revisions(id),
  repository TEXT NOT NULL,
  path TEXT NOT NULL,
  recorded_from TEXT NOT NULL,
  recorded_to TEXT,
  from_sequence INTEGER NOT NULL,
  to_sequence INTEGER
);
CREATE INDEX idx_folder_link_path ON folder_links(profile_id, path);
CREATE INDEX idx_folder_link_revision ON folder_links(revision_id);
CREATE UNIQUE INDEX idx_folder_link_current ON folder_links(revision_id, repository, path) WHERE to_sequence IS NULL;
