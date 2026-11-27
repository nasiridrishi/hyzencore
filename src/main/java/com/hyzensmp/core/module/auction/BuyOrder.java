package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.util.ItemCodec;
import org.bukkit.inventory.ItemStack;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;

/** One row of {@code hyzen_buy_orders}. {@code template} is one of the wanted item, for display and matching. */
public record BuyOrder(long id, UUID buyer, String buyerName, String itemType, String matchKey,
                       ItemStack template, BigDecimal unitPrice, int total, int delivered, Status status,
                       Instant createdAt, Instant expiresAt, Instant endedAt, BigDecimal refunded) {

    public enum Status { ACTIVE, FILLED, CANCELLED, EXPIRED }

    static final String COLUMNS = "id, buyer, buyer_name, item_type, match_key, template, unit_price, "
            + "total_amount, amount_delivered, status, created_at, expires_at, ended_at, refunded";

    public int remaining() {
        return total - delivered;
    }

    /** Open to deliveries. The database decides for real; this only shapes the display. */
    public boolean open() {
        return status == Status.ACTIVE && expiresAt.isAfter(Instant.now());
    }

    /** Null when the template cannot be decoded, so one bad row never takes a page down. */
    static BuyOrder from(ResultSet row) throws SQLException {
        ItemStack template = ItemCodec.decode(row.getBytes("template"));
        if (template == null) {
            return null;
        }
        return new BuyOrder(row.getLong("id"), UUID.fromString(row.getString("buyer")),
                row.getString("buyer_name"), row.getString("item_type"), row.getString("match_key"),
                template, row.getBigDecimal("unit_price"), row.getInt("total_amount"),
                row.getInt("amount_delivered"), Status.valueOf(row.getString("status")),
                Listing.instant(row, "created_at"), Listing.instant(row, "expires_at"),
                Listing.instant(row, "ended_at"), row.getBigDecimal("refunded"));
    }
}
