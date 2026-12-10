CREATE TABLE embedding_index (
  id INTEGER PRIMARY KEY CHECK (id = 1),
  model_identity TEXT NOT NULL,
  vec_identity TEXT
);
