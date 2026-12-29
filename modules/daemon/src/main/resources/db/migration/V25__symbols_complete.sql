-- 0 when part of the file could not be parsed: a symbol it lost may still be there.
ALTER TABLE code_files ADD COLUMN symbols_complete INTEGER NOT NULL DEFAULT 1;
