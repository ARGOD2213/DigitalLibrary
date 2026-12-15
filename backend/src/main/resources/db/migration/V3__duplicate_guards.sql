-- V3: database-level duplicate protection.
--
-- The services already check "does this exist?" before inserting, but two requests
-- that arrive at the same moment can both pass that check. These constraints make the
-- database reject the second insert; GlobalExceptionHandler turns that into 409 Conflict.

-- 1. One review per user per book (LibraryEngagementServiceImpl.addReview updates it instead).
--    Remove any duplicates first, keeping the newest review of each pair.
DELETE FROM reviews older
USING reviews newer
WHERE older.user_id = newer.user_id
  AND older.book_id = newer.book_id
  AND older.id < newer.id;

ALTER TABLE reviews ADD CONSTRAINT uk_user_book_review UNIQUE (user_id, book_id);

-- 2. At most one ACTIVE subscription per user (SubscriptionServiceImpl.subscribeUser
--    cancels the old one first). A partial unique index only covers rows WHERE
--    status = 'ACTIVE', so a user can still have many CANCELLED / EXPIRED rows.
UPDATE user_subscriptions older
SET status = 'CANCELLED', updated_at = CURRENT_TIMESTAMP
WHERE older.status = 'ACTIVE'
  AND EXISTS (SELECT 1 FROM user_subscriptions newer
              WHERE newer.user_id = older.user_id
                AND newer.status = 'ACTIVE'
                AND newer.id > older.id);

CREATE UNIQUE INDEX IF NOT EXISTS uk_one_active_subscription_per_user
    ON user_subscriptions (user_id) WHERE status = 'ACTIVE';

-- 3. Lookup indexes for the two hot queries that had none.
CREATE INDEX IF NOT EXISTS idx_reviews_book ON reviews (book_id);              -- GET /api/books/{id}/reviews
CREATE INDEX IF NOT EXISTS idx_otps_target_type ON otps (target, type);       -- OTP verify / rate check
