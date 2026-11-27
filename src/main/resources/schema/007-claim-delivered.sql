ALTER TABLE auction_claims ADD COLUMN IF NOT EXISTS delivered_at TIMESTAMPTZ;

-- Pre-release: every item row already reserved is taken as delivered, or the next sweep re-releases it.
UPDATE auction_claims SET delivered_at = claimed_at
    WHERE kind = 'ITEM' AND claimed_at IS NOT NULL AND delivered_at IS NULL;
