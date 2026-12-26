-- Unresolved contradictions: a person's link between two assertion revisions that disagree. The pair is kept sorted
-- so a link reported in either direction is the same row, and each action adds a version instead of editing one.
CREATE TABLE disputes (
  id TEXT PRIMARY KEY,
  profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
  left_revision_id TEXT NOT NULL REFERENCES assertion_revisions(id),
  right_revision_id TEXT NOT NULL REFERENCES assertion_revisions(id),
  opened_sequence INTEGER NOT NULL,
  UNIQUE(profile_id, left_revision_id, right_revision_id),
  CHECK(left_revision_id < right_revision_id)
);
CREATE INDEX idx_dispute_profile ON disputes(profile_id, opened_sequence);

CREATE TABLE dispute_versions (
  id TEXT PRIMARY KEY,
  dispute_id TEXT NOT NULL REFERENCES disputes(id) ON DELETE CASCADE,
  action TEXT NOT NULL CHECK(action IN ('open','explain','reopen')),
  author TEXT NOT NULL,
  reason TEXT NOT NULL,
  explanation TEXT,
  recorded_from TEXT NOT NULL,
  recorded_to TEXT,
  from_sequence INTEGER NOT NULL,
  to_sequence INTEGER
);
CREATE INDEX idx_dispute_version ON dispute_versions(dispute_id, from_sequence);
CREATE UNIQUE INDEX idx_dispute_current ON dispute_versions(dispute_id) WHERE to_sequence IS NULL;

-- The dispute versions a stored text was written from. They have no foreign key to dispute_versions on purpose: a row
-- naming a version that is gone is what keeps the text hidden after a side was forgotten.
CREATE TABLE wiki_article_disputes (
  profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
  article_id TEXT NOT NULL,
  version_id TEXT NOT NULL,
  PRIMARY KEY(profile_id, article_id, version_id)
);
CREATE TABLE cluster_synthesis_disputes (
  synthesis_id TEXT NOT NULL REFERENCES cluster_syntheses(id) ON DELETE CASCADE,
  version_id TEXT NOT NULL,
  PRIMARY KEY(synthesis_id, version_id)
);
