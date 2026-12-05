CREATE TABLE assertion_group_moves (
  assertion_id TEXT NOT NULL REFERENCES memory_assertions(id) ON DELETE CASCADE,
  sequence INTEGER NOT NULL REFERENCES temporal_transactions(sequence),
  previous_group TEXT NOT NULL,
  PRIMARY KEY (assertion_id, sequence)
);
