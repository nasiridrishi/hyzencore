-- Collectable once ready_at passes; now() by default, so existing rows stay instantly claimable.
ALTER TABLE auction_claims ADD COLUMN IF NOT EXISTS ready_at TIMESTAMPTZ NOT NULL DEFAULT now();
