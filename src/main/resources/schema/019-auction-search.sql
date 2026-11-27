-- AH22 (#117): custom name and seller search. Each partial predicate is repeated literally in AuctionRepository.Filter.
CREATE INDEX IF NOT EXISTS auction_listings_named
    ON auction_listings (price, id) WHERE status = 'ACTIVE' AND display_name IS NOT NULL;

CREATE INDEX IF NOT EXISTS auction_listings_seller_name
    ON auction_listings (lower(seller_name), price, id) WHERE status = 'ACTIVE';

UPDATE auction_listings
   SET display_name = NULLIF(btrim(regexp_replace(display_name, chr(167) || '[0-9a-fk-orx]', '', 'gi')), '')
 WHERE status = 'ACTIVE' AND strpos(display_name, chr(167)) > 0;

-- pg_trgm may be missing or not ours to create; trapped so it never stops the plugin enabling.
DO '
BEGIN
    CREATE EXTENSION IF NOT EXISTS pg_trgm;
    CREATE INDEX IF NOT EXISTS auction_listings_name_trgm
        ON auction_listings USING gin (lower(display_name) gin_trgm_ops)
        WHERE status = ''ACTIVE'' AND display_name IS NOT NULL;
EXCEPTION WHEN OTHERS THEN
    RAISE WARNING ''AH22: no trigram index for auction name search (%)'', SQLERRM;
END';

ANALYZE auction_listings;
