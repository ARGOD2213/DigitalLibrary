-- Optimistic locking for book edits: every UPDATE through JPA checks and bumps this number.
-- Existing rows start at 0.
ALTER TABLE books ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
