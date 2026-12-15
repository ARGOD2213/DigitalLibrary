-- V2: refresh-token families and hashed storage.
--
-- * token now stores the SHA-256 hex digest of the opaque refresh token, never the
--   token itself, so a database leak does not hand out live sessions.
-- * family_id groups every token issued by rotation from one login. Replaying an
--   already-rotated token revokes the whole family (reuse detection).
-- * revoked_reason records why a token stopped being valid (ROTATED, LOGOUT,
--   LOGOUT_ALL, REUSE_DETECTED, EXPIRED); only ROTATED tokens trigger reuse handling.
--
-- Existing rows hold plaintext tokens and no family, so they are dropped: users
-- simply log in again after this migration.
DELETE FROM refresh_tokens;

ALTER TABLE refresh_tokens ADD COLUMN family_id VARCHAR(64) NOT NULL;
ALTER TABLE refresh_tokens ADD COLUMN revoked_reason VARCHAR(30);
ALTER TABLE refresh_tokens ADD COLUMN revoked_at TIMESTAMP;

CREATE INDEX IF NOT EXISTS idx_refresh_tokens_family ON refresh_tokens (family_id);
CREATE INDEX IF NOT EXISTS idx_refresh_tokens_user ON refresh_tokens (user_id);
