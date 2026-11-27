package com.hyzensmp.core.module.shop;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.economy.EconomyService;
import com.hyzensmp.core.storage.Database;
import org.bukkit.Material;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Pays for a sale and writes it to {@code hyzen_sell_log} in one transaction, so money never appears unlogged. */
final class SellLedger {

    enum Source { GUI, HAND, SELLALL, SHOP }

    record Line(Material material, int quantity, BigDecimal unitPrice) {
        BigDecimal total() {
            return unitPrice.multiply(BigDecimal.valueOf(quantity));
        }
    }

    record Sale(long id, Source source, Instant soldAt, List<Line> lines) {
        BigDecimal total() {
            return SellLedger.total(lines);
        }

        int count() {
            return lines.stream().mapToInt(Line::quantity).sum();
        }
    }

    private static final int TIMEOUT_SECONDS = 3;

    private final HyzenCore plugin;
    private final Database database;
    private final EconomyService economy;

    SellLedger(HyzenCore plugin, Database database, EconomyService economy) {
        this.plugin = plugin;
        this.database = database;
        this.economy = economy;
    }

    boolean logged() {
        return database != null && economy.transactional();
    }

    static BigDecimal total(List<Line> lines) {
        BigDecimal total = BigDecimal.ZERO;
        for (Line line : lines) {
            total = total.add(line.total());
        }
        return total.setScale(EconomyService.SCALE);
    }

    /** Blocks the calling thread for one round trip, the same as the deposit it replaces. Items must already be taken. */
    EconomyService.Result pay(UUID player, List<Line> lines, Source source) {
        BigDecimal total = total(lines);
        if (!logged()) {
            return economy.deposit(player, total);
        }
        try {
            EconomyService.Result result = database.blocking(connection -> {
                EconomyService.Result credited = economy.credit(connection, player, total);
                if (credited != EconomyService.Result.OK) {
                    throw new SQLException("credit refused: " + credited);
                }
                insert(connection, player, lines, source);
                return credited;
            });
            economy.refresh(player);
            return result;
        } catch (SQLException failed) {
            plugin.getLogger().severe("Sale of " + total.toPlainString() + " to " + player
                    + " was not paid, items returned: " + failed.getMessage());
            return EconomyService.Result.UNAVAILABLE;
        }
    }

    private static void insert(Connection connection, UUID player, List<Line> lines, Source source) throws SQLException {
        long saleId;
        try (PreparedStatement next = connection.prepareStatement("SELECT nextval('hyzen_sell_sale_id')")) {
            next.setQueryTimeout(TIMEOUT_SECONDS);
            try (ResultSet rows = next.executeQuery()) {
                rows.next();
                saleId = rows.getLong(1);
            }
        }
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO hyzen_sell_log (sale_id, uuid, material, quantity, unit_price, total, source) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            insert.setQueryTimeout(TIMEOUT_SECONDS);
            for (Line line : lines) {
                insert.setLong(1, saleId);
                insert.setObject(2, player);
                insert.setString(3, line.material().getKey().toString());
                insert.setInt(4, line.quantity());
                insert.setBigDecimal(5, line.unitPrice());
                insert.setBigDecimal(6, line.total());
                insert.setString(7, source.name());
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    /** Newest first. */
    CompletableFuture<List<Sale>> history(UUID player, int limit) {
        return database.read(connection -> {
            Map<Long, Sale> sales = new LinkedHashMap<>();
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT sale_id, source, sold_at, material, quantity, unit_price FROM hyzen_sell_log "
                            + "WHERE uuid = ? AND sale_id IN (SELECT DISTINCT sale_id FROM hyzen_sell_log "
                            + "WHERE uuid = ? ORDER BY sale_id DESC LIMIT ?) ORDER BY sale_id DESC, total DESC")) {
                select.setObject(1, player);
                select.setObject(2, player);
                select.setInt(3, limit);
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        long id = rows.getLong("sale_id");
                        Material material = Material.matchMaterial(rows.getString("material"));
                        Sale sale = sales.computeIfAbsent(id, key -> new Sale(key, source(rows), soldAt(rows), new ArrayList<>()));
                        sale.lines().add(new Line(material == null ? Material.PAPER : material,
                                rows.getInt("quantity"), rows.getBigDecimal("unit_price")));
                    }
                }
            }
            return new ArrayList<>(sales.values());
        });
    }

    private static Source source(ResultSet rows) {
        try {
            return Source.valueOf(rows.getString("source"));
        } catch (SQLException | IllegalArgumentException unknown) {
            return Source.GUI;
        }
    }

    private static Instant soldAt(ResultSet rows) {
        try {
            return rows.getTimestamp("sold_at").toInstant();
        } catch (SQLException unreadable) {
            return Instant.EPOCH;
        }
    }
}
