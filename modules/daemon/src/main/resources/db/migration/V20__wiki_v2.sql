-- Wiki v2 replaces the lazy projection of V2, V3, V4 and V18. No v1 data is carried over: v1 produced
-- no article worth keeping. Triggers go first because they sit on tables that stay (memories, edges, ...).
DROP TRIGGER IF EXISTS wiki_cluster_structure_insert;
DROP TRIGGER IF EXISTS wiki_cluster_synthesis_insert;
DROP TRIGGER IF EXISTS wiki_page_delete;
DROP TRIGGER IF EXISTS wiki_memory_insert;
DROP TRIGGER IF EXISTS wiki_memory_change;
DROP TRIGGER IF EXISTS wiki_revision_insert;
DROP TRIGGER IF EXISTS wiki_revision_change;
DROP TRIGGER IF EXISTS wiki_edge_insert;
DROP TRIGGER IF EXISTS wiki_edge_delete;
DROP TRIGGER IF EXISTS wiki_forget;
DROP TABLE IF EXISTS wiki_fts;
DROP TABLE IF EXISTS wiki_dependencies;
DROP TABLE IF EXISTS wiki_jobs;
DROP TABLE IF EXISTS wiki_merge_candidates;
DROP TABLE IF EXISTS wiki_versions_new;
DROP TABLE IF EXISTS wiki_versions;
DROP TABLE IF EXISTS wiki_links;
DROP TABLE IF EXISTS wiki_redirects;
DROP TABLE IF EXISTS wiki_memberships;
DROP TABLE IF EXISTS wiki_pages;
DROP TABLE IF EXISTS wiki_changes;
DROP TABLE IF EXISTS wiki_state;
DROP TABLE IF EXISTS wiki_lock;

CREATE TABLE wiki_subjects (
 profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE, id TEXT NOT NULL,
 kind TEXT NOT NULL, title TEXT NOT NULL, aliases TEXT NOT NULL DEFAULT '[]', entity_type TEXT,
 entity_ids TEXT NOT NULL DEFAULT '[]', cluster_ids TEXT NOT NULL DEFAULT '[]', synthesis_ids TEXT NOT NULL DEFAULT '[]',
 support INTEGER NOT NULL, centrality REAL NOT NULL, state TEXT NOT NULL, parent_id TEXT,
 signature TEXT NOT NULL, resolved_at TEXT NOT NULL, PRIMARY KEY(profile_id,id));
CREATE INDEX wiki_subject_state ON wiki_subjects(profile_id,state,centrality);
CREATE TABLE wiki_subject_memories (profile_id TEXT NOT NULL, subject_id TEXT NOT NULL, memory_id TEXT NOT NULL,
 PRIMARY KEY(profile_id,subject_id,memory_id));
CREATE INDEX wiki_subject_memory ON wiki_subject_memories(profile_id,memory_id);
CREATE TABLE wiki_outline (profile_id TEXT PRIMARY KEY REFERENCES profiles(id) ON DELETE CASCADE,
 body TEXT NOT NULL, page_ids TEXT NOT NULL, source TEXT NOT NULL,
 generated_role TEXT, generated_provider TEXT, generated_model TEXT, created_at TEXT NOT NULL);
CREATE TABLE wiki_articles (profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE, id TEXT NOT NULL,
 subject_id TEXT NOT NULL, body TEXT NOT NULL, evidence TEXT NOT NULL, subject_signature TEXT NOT NULL,
 suppressed INTEGER NOT NULL DEFAULT 0, generated_role TEXT, generated_provider TEXT, generated_model TEXT,
 created_at TEXT NOT NULL, PRIMARY KEY(profile_id,id));
CREATE INDEX wiki_article_subject ON wiki_articles(profile_id,subject_id,created_at);
CREATE TABLE wiki_article_citations (profile_id TEXT NOT NULL, article_id TEXT NOT NULL, memory_id TEXT NOT NULL,
 PRIMARY KEY(profile_id,article_id,memory_id));
CREATE INDEX wiki_citation_memory ON wiki_article_citations(profile_id,memory_id);
CREATE VIRTUAL TABLE wiki_fts USING fts5(title, aliases, profile_id UNINDEXED, subject_id UNINDEXED);
CREATE TRIGGER wiki_forget AFTER UPDATE OF forgotten ON memories WHEN new.forgotten=1 AND old.forgotten=0 BEGIN
 UPDATE wiki_articles SET suppressed=1, body='', evidence='[]' WHERE profile_id=new.profile_id AND id IN
  (SELECT article_id FROM wiki_article_citations WHERE profile_id=new.profile_id AND memory_id=new.id);
 DELETE FROM wiki_subject_memories WHERE profile_id=new.profile_id AND memory_id=new.id;
END;
