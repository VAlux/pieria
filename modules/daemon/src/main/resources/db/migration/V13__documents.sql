-- Drop-in documents: one row per document and one per part the reader extracted.

CREATE TABLE documents (
  id              TEXT PRIMARY KEY,      -- Hash.hash128(profileId, "doc", identity)
  profile_id      TEXT NOT NULL REFERENCES profiles (id),
  source          TEXT NOT NULL,         -- file | link | text
  format          TEXT,                  -- reader id (pdf, docx, …); null until a link is fetched
  title           TEXT NOT NULL,
  file_name       TEXT,                  -- as dropped; null for links and pasted text
  url             TEXT,                  -- links only
  media_type      TEXT,                  -- of the stored original
  byte_size       INTEGER,
  sha256          TEXT,                  -- of the stored original
  trust           TEXT NOT NULL,         -- own | outside
  session_id      TEXT NOT NULL,         -- "doc:" + id
  document_date   TEXT,                  -- ISO instant used as the messages' createdAt
  status          TEXT NOT NULL,         -- queued | reading | ingesting | ready | failed
  error           TEXT,                  -- short reason when failed
  part_count      INTEGER NOT NULL DEFAULT 0,
  memory_count    INTEGER NOT NULL DEFAULT 0,
  task_id         TEXT,
  added_at        TEXT NOT NULL,
  finished_at     TEXT
);
CREATE INDEX idx_documents_profile ON documents (profile_id, added_at);

CREATE TABLE document_parts (
  document_id TEXT NOT NULL REFERENCES documents (id),
  idx         INTEGER NOT NULL,           -- = message index within the document's session
  locator     TEXT NOT NULL,              -- JSON, §5.1
  label       TEXT NOT NULL,              -- the reader's place label
  text        TEXT NOT NULL,              -- the reader's text, before date normalization
  chars       INTEGER NOT NULL,
  PRIMARY KEY (document_id, idx)
);
