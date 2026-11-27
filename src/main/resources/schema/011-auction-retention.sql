ALTER TABLE auction_listings ALTER COLUMN item DROP NOT NULL;
ALTER TABLE auction_listings ADD CONSTRAINT auction_listings_item_kept CHECK (item IS NOT NULL OR status <> 'ACTIVE');

ALTER TABLE auction_claims DROP CONSTRAINT IF EXISTS auction_claims_item;
ALTER TABLE auction_claims DROP CONSTRAINT IF EXISTS auction_claims_meta;
ALTER TABLE auction_claims ADD CONSTRAINT auction_claims_item CHECK ((kind = 'ITEM') = (item_type IS NOT NULL));
ALTER TABLE auction_claims ADD CONSTRAINT auction_claims_meta CHECK ((item_type IS NULL) = (item_amount IS NULL)
                                                                AND (item_type IS NULL) = (data_version IS NULL)
                                                                AND (item IS NULL OR item_type IS NOT NULL));
-- A reserved-but-undelivered claim is redelivered from these bytes, so only a delivered one may lose them.
ALTER TABLE auction_claims ADD CONSTRAINT auction_claims_item_kept CHECK (kind <> 'ITEM' OR item IS NOT NULL OR delivered_at IS NOT NULL);

CREATE INDEX IF NOT EXISTS auction_listings_retention
    ON auction_listings ((coalesce(sold_at, cancelled_at, expired_at))) WHERE status <> 'ACTIVE' AND item IS NOT NULL;
CREATE INDEX IF NOT EXISTS auction_claims_retention
    ON auction_claims (delivered_at) WHERE item IS NOT NULL AND delivered_at IS NOT NULL;
