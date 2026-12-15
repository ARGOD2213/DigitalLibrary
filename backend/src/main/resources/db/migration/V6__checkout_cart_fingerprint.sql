-- Server-side double-submit protection for checkouts sent WITHOUT an Idempotency-Key.
-- cart_fingerprint = SHA-256 (hex) of the sorted book ids + payment gateway.
-- PaymentServiceImpl locks the buyer's users row (SELECT ... FOR UPDATE), then looks for
-- a non-failed payment of this user with the same fingerprint created in the last
-- app.checkout.duplicate-window-seconds (60 s); if one exists it is returned instead of
-- creating a second order. The index makes that lookup cheap.
ALTER TABLE payments ADD COLUMN IF NOT EXISTS cart_fingerprint VARCHAR(64);

CREATE INDEX IF NOT EXISTS idx_payments_user_cart_fingerprint
    ON payments (user_id, cart_fingerprint, created_at);
