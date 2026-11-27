-- AH11's history reads a seller's own sales; the log records a sale under the buyer, so they come from here.
CREATE INDEX IF NOT EXISTS auction_listings_seller_sold
    ON auction_listings (seller, sold_at DESC) WHERE status = 'SOLD';
