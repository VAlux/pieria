-- A re-assess can ask for one role of the small slot. The role is stamped on the rows it queues, so it
-- survives a restart and never reaches rows queued for other reasons. NULL: the slot chooses.
ALTER TABLE assessment_queue ADD COLUMN use_role TEXT;
