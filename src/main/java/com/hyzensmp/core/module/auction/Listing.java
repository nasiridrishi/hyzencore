package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.util.ItemCodec;
import org.bukkit.inventory.ItemStack;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;

/**
 * One row of {@code auction_listings}.
 *
 * <p>{@code sellerName}, {@code itemType} and {@code amount} are denormalised so a browse page can
 * be rendered, sorted and filtered without decoding a single blob or resolving a UUID against
 * Mojang, and so a row whose bytes are unreadable can still be named in a log line.
 */
public record Listing(long id, UUID seller, String sellerName, ItemStack item, String itemType,
                      int amount, String displayName, BigDecimal price, BigDecimal sellerPayout,
                      Status status, Instant createdAt, Instant expiresAt, UUID buyer) {

    public enum Status { ACTIVE, SOLD, CANCELLED, EXPIRED }

    /** Maps the current row, or null if its item cannot be decoded. Callers skip nulls. */
    static Listing from(ResultSet row) throws SQLException {
        ItemStack item = ItemCodec.decode(row.getBytes("item"));
        if (item == null) {
            return null;
        }
        return new Listing(
                row.getLong("id"),
                UUID.fromString(row.getString("seller")),
                row.getString("seller_name"),
                item,
                row.getString("item_type"),
                row.getInt("item_amount"),
                row.getString("display_name"),
                row.getBigDecimal("price"),
                row.getBigDecimal("seller_payout"),
                Status.valueOf(row.getString("status")),
                instant(row, "created_at"),
                instant(row, "expires_at"),
                uuid(row, "buyer"));
    }

    /** A finished row whose bytes the retention sweep dropped on purpose, so not corrupt. */
    static boolean retained(ResultSet row) throws SQLException {
        return row.getBytes("item") == null && !"ACTIVE".equals(row.getString("status"));
    }

    /** The id of a row that failed to decode, for logging. Returns 0 if even that is unreadable. */
    static long idOf(ResultSet row) {
        try {
            return row.getLong("id");
        } catch (SQLException unreadable) {
            return 0L;
        }
    }

    static Instant instant(ResultSet row, String column) throws SQLException {
        var stamp = row.getTimestamp(column);
        return stamp == null ? null : stamp.toInstant();
    }

    static UUID uuid(ResultSet row, String column) throws SQLException {
        String raw = row.getString(column);
        return raw == null ? null : UUID.fromString(raw);
    }
}
