-- Outside content in clusters and the wiki: a per-source switch, the view of switched-on sources, and provenance.

ALTER TABLE harvest_sources ADD COLUMN synthesis INTEGER NOT NULL DEFAULT 0;
ALTER TABLE documents ADD COLUMN synthesis INTEGER NOT NULL DEFAULT 1;

-- The sources whose memories may feed clusters and the wiki. An own document is always eligible, so only outside ones are listed.
CREATE VIEW synthesis_sources AS
  SELECT profile_id, id AS source_id FROM harvest_sources WHERE synthesis = 1
  UNION ALL
  SELECT profile_id, 'doc-' || substr(id, 1, 16) FROM documents WHERE trust = 'outside' AND synthesis = 1;

-- A synthesis memory (cluster) and how many of its inputs were the person's own.
CREATE TABLE derived_memories (
  memory_id  TEXT PRIMARY KEY REFERENCES memories (id),
  profile_id TEXT NOT NULL,
  own_inputs INTEGER NOT NULL
);

-- The outside sources a synthesis memory rests on.
CREATE TABLE memory_sources (
  profile_id TEXT NOT NULL,
  memory_id  TEXT NOT NULL REFERENCES memories (id),
  source_id  TEXT NOT NULL,
  PRIMARY KEY (memory_id, source_id)
);
CREATE INDEX idx_memory_sources_source ON memory_sources (profile_id, source_id);
