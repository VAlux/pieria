-- Candidates are ranked by a prior (support times log of the places a subject occurs in) instead of the
-- old centrality, and the model's curation decisions are kept per subject. A subject keeps its raw resolved
-- name beside the title the wiki shows, which curation may have changed. No rows are carried over: the
-- subjects are resolved again on the next wiki build.
DROP TABLE IF EXISTS wiki_subjects;
CREATE TABLE wiki_subjects (
 profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE, id TEXT NOT NULL,
 kind TEXT NOT NULL, title TEXT NOT NULL, name TEXT NOT NULL, aliases TEXT NOT NULL DEFAULT '[]', entity_type TEXT,
 entity_ids TEXT NOT NULL DEFAULT '[]', cluster_ids TEXT NOT NULL DEFAULT '[]', synthesis_ids TEXT NOT NULL DEFAULT '[]',
 support INTEGER NOT NULL, prior REAL NOT NULL, places INTEGER NOT NULL, share REAL NOT NULL,
 state TEXT NOT NULL, parent_id TEXT,
 signature TEXT NOT NULL, resolved_at TEXT NOT NULL, PRIMARY KEY(profile_id,id));
CREATE INDEX wiki_subject_state ON wiki_subjects(profile_id,state,prior);
DELETE FROM wiki_subject_memories;
DELETE FROM wiki_fts;
CREATE TABLE wiki_curation (
 profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE, subject_id TEXT NOT NULL,
 action TEXT NOT NULL, title TEXT, into_id TEXT, reason TEXT, support INTEGER NOT NULL,
 names_hash TEXT NOT NULL, decided_at TEXT NOT NULL,
 generated_role TEXT, generated_provider TEXT, generated_model TEXT,
 PRIMARY KEY(profile_id,subject_id));
