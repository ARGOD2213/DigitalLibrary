-- Checkout idempotency.
-- The client may send an Idempotency-Key header with POST /api/payments/checkout
-- (one new key per purchase attempt). A retry or double click with the same key
-- returns the first payment instead of creating a second order.
-- The key is unique per user; rows without a key (older rows, clients that send
-- none) are not restricted.
ALTER TABLE payments ADD COLUMN IF NOT EXISTS idempotency_key VARCHAR(100);

CREATE UNIQUE INDEX IF NOT EXISTS uk_payments_user_idempotency_key
    ON payments (user_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
