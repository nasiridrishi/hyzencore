package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.util.ItemCodec;
import org.bukkit.inventory.ItemStack;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;

/**
 * One row of {@code auction_claims}: an item or a sum of money waiting to be collected.
 *
 * <p>Unlike {@link Listing}, a claim whose bytes fail to decode is still returned, flagged
 * {@link #damaged()}. A claim is the player's property, so it has to stay visible and reportable
 * rather than being quietly skipped the way an unreadable browse row is.
 */
public record Claim(long id, UUID owner, ItemStack item, BigDecimal money, String itemType,
                    int amount, Reason reason, Long listingId, Instant createdAt, Instant readyAt,
                    boolean retained) {

    public enum Reason { SALE_PROCEEDS, PURCHASE, EXPIRED, CANCELLED, REFUND, REDELIVERY, ADMIN, ORDER }

    public boolean isMoney() {
        return money != null;
    }

    /** Whether the delay has passed. The database decides for real; this only shapes the display. */
    public boolean ready() {
        return readyAt == null || !readyAt.isAfter(Instant.now());
    }

    /** An item claim whose bytes could not be decoded. Never handed out, never silently deleted. */
    public boolean damaged() {
        return money == null && item == null && !retained;
    }

    static Claim from(ResultSet row) throws SQLException {
        BigDecimal money = row.getBigDecimal("amount");
        byte[] bytes = money == null ? row.getBytes("item") : null;
        ItemStack item = bytes == null ? null : ItemCodec.decode(bytes);
        Long listingId = row.getObject("listing_id") == null ? null : row.getLong("listing_id");
        return new Claim(
                row.getLong("id"),
                UUID.fromString(row.getString("owner")),
                item,
                money,
                row.getString("item_type"),
                row.getInt("item_amount"),
                Reason.valueOf(row.getString("reason")),
                listingId,
                row.getTimestamp("created_at").toInstant(),
                row.getTimestamp("ready_at").toInstant(),
                money == null && bytes == null);
    }
}
