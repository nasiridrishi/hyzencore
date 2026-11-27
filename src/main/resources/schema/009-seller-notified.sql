-- #133: a sale pays the seller at once, so the mailbox no longer tells an offline seller what sold.
-- NULL means the seller has not been told yet; the join summary reads and stamps these.
ALTER TABLE auction_listings ADD COLUMN IF NOT EXISTS seller_notified_at TIMESTAMPTZ;

-- Earlier sales were announced through their mailbox payout, so they count as told.
UPDATE auction_listings SET seller_notified_at = sold_at
 WHERE status = 'SOLD' AND seller_notified_at IS NULL;

CREATE INDEX IF NOT EXISTS auction_listings_seller_untold
    ON auction_listings (seller) WHERE status = 'SOLD' AND seller_notified_at IS NULL;
