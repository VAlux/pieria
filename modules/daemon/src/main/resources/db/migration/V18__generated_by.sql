-- Which model wrote each generated asset: the role in its slot, the provider's name and the model.
-- Rows written before this migration keep NULL and report no provenance. A queued job can also ask
-- for one role of its slot (use_role), to regenerate with a chosen member.

-- wiki_versions is rebuilt so its unique key can include the model: the same evidence written by
-- two models is two versions. The forget trigger names wiki_versions, so it is dropped first and
-- recreated unchanged once the rebuilt table has the name again.
DROP TRIGGER wiki_forget;

CREATE TABLE wiki_versions_new (
 profile_id TEXT NOT NULL, id TEXT NOT NULL, page_id TEXT NOT NULL,
 fingerprint TEXT NOT NULL, body TEXT NOT NULL, bundle TEXT NOT NULL,
 suppressed INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL,
 generated_role TEXT, generated_provider TEXT, generated_model TEXT,
 PRIMARY KEY(profile_id,id), UNIQUE(profile_id,page_id,fingerprint,generated_provider,generated_model),
 FOREIGN KEY(profile_id,page_id) REFERENCES wiki_pages(profile_id,id) ON DELETE CASCADE
);
INSERT INTO wiki_versions_new(profile_id,id,page_id,fingerprint,body,bundle,suppressed,created_at)
  SELECT profile_id,id,page_id,fingerprint,body,bundle,suppressed,created_at FROM wiki_versions;
DROP TABLE wiki_versions;
ALTER TABLE wiki_versions_new RENAME TO wiki_versions;

CREATE TRIGGER wiki_forget AFTER UPDATE OF forgotten ON memories WHEN new.forgotten=1 AND old.forgotten=0 BEGIN
 INSERT INTO wiki_changes(profile_id,memory_id,kind) VALUES(new.profile_id,new.id,'forget');
 UPDATE wiki_pages SET suppressed=1, title='', signature='' WHERE profile_id=new.profile_id AND anchor NOT LIKE 'directory:%' AND id IN (
  SELECT page_id FROM wiki_memberships WHERE profile_id=new.profile_id AND memory_id=new.id
  UNION SELECT owner_id FROM wiki_dependencies WHERE profile_id=new.profile_id AND owner_kind='page' AND memory_id=new.id);
 DELETE FROM wiki_fts WHERE profile_id=new.profile_id AND page_id IN (SELECT id FROM wiki_pages WHERE profile_id=new.profile_id AND suppressed=1);
 UPDATE wiki_versions SET suppressed=1,body='',bundle='{}' WHERE profile_id=new.profile_id AND id IN (
  SELECT owner_id FROM wiki_dependencies WHERE profile_id=new.profile_id AND owner_kind='version' AND memory_id=new.id);
 UPDATE wiki_jobs SET status='cancelled',bundle='{}',fence=fence+1,error_code='source_forgotten' WHERE profile_id=new.profile_id AND id IN (
  SELECT owner_id FROM wiki_dependencies WHERE profile_id=new.profile_id AND owner_kind='job' AND memory_id=new.id);
END;

ALTER TABLE wiki_jobs ADD COLUMN use_role TEXT;

ALTER TABLE cluster_syntheses ADD COLUMN generated_role TEXT;
ALTER TABLE cluster_syntheses ADD COLUMN generated_provider TEXT;
ALTER TABLE cluster_syntheses ADD COLUMN generated_model TEXT;

ALTER TABLE cluster_work_items ADD COLUMN use_role TEXT;

-- The existing model column already holds the model that served the assessment.
ALTER TABLE memory_assessments ADD COLUMN generated_role TEXT;
ALTER TABLE memory_assessments ADD COLUMN generated_provider TEXT;
