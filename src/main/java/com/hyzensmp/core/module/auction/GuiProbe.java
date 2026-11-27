package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.auction.AuctionRepository.TypeCount;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * TEMPORARY. Builds every auction menu without opening it, so a pattern character with no ingredient
 * is caught from the console instead of by a player. Delete with {@code com.hyzensmp.core.dev}.
 */
public final class GuiProbe {

    private GuiProbe() {
    }

    public static void run(HyzenCore plugin, AuctionModule module, Consumer<String> log) {
        log.accept("== auction GUI construction ==");
        if (module == null || !module.available()) {
            log.accept("   skip   auction module inactive");
            return;
        }
        Player viewer = Bukkit.getOnlinePlayers().stream().findFirst().orElse(null);
        log.accept("   using viewer: " + (viewer == null ? "none online" : viewer.getName()));

        int bad = 0;
        bad += build(log, "browse grid", () -> new AuctionMenu(plugin, module, viewer).gui());
        bad += build(log, "type filter", () -> new TypeFilterMenu(plugin, module, viewer, null)
                .gui(List.of(new TypeCount("minecraft:diamond", 3))));
        bad += build(log, "search prompt", () -> new SearchPrompt(plugin, module, viewer, null).gui());
        bad += build(log, "sell prompt", () -> new SellPrompt(plugin, module, viewer,
                new ItemStack(Material.DIAMOND, 8)).gui());
        bad += build(log, "buy prompt", () -> new BuyPrompt(plugin, module, viewer, sample()).gui());
        bad += build(log, "mailbox", () -> new MailboxMenu(plugin, module, viewer)
                .gui(List.of(sampleClaim(true), sampleClaim(false))));
        bad += matching(log);
        log.accept(bad == 0 ? "ALL BUILD" : bad + " FAILED TO BUILD");
    }

    /** Search ranking, which is the only real logic in AH8 and is otherwise unreachable without a client. */
    private static int matching(Consumer<String> log) {
        List<TypeCount> types = List.of(
                new TypeCount("minecraft:diamond_sword", 2),
                new TypeCount("minecraft:iron_sword", 9),
                new TypeCount("minecraft:diamond", 5),
                new TypeCount("minecraft:diamond_block", 1),
                new TypeCount("minecraft:oak_log", 4));

        int bad = 0;
        bad += expect(log, "every word must appear", "diamond sword", types, "minecraft:diamond_sword");
        bad += expect(log, "one word matches every type holding it", "sword", types,
                "minecraft:iron_sword", "minecraft:diamond_sword");
        bad += expect(log, "exact name outranks a longer one", "diamond", types,
                "minecraft:diamond", "minecraft:diamond_sword", "minecraft:diamond_block");
        bad += expect(log, "punctuation and case are ignored", "  DIAMOND_Sword ", types,
                "minecraft:diamond_sword");
        bad += expect(log, "nothing listed returns nothing", "elytra", types);
        bad += expect(log, "a query of only punctuation returns nothing", "!!!", types);
        return bad;
    }

    private static int expect(Consumer<String> log, String label, String query,
                              List<TypeCount> types, String... wanted) {
        List<String> got = SearchPrompt.match(query, types).stream().map(TypeCount::itemType).toList();
        if (got.equals(List.of(wanted))) {
            log.accept(String.format("   %-6s search: %s", "ok", label));
            return 0;
        }
        log.accept(String.format("   %-6s search: %s -> %s, wanted %s", "FAIL", label, got,
                List.of(wanted)));
        return 1;
    }

    private static int build(Consumer<String> log, String label, Runnable construct) {
        try {
            construct.run();
            log.accept(String.format("   %-6s %s", "ok", label));
            return 0;
        } catch (Throwable failed) {
            log.accept(String.format("   %-6s %s -> %s", "FAIL", label, failed));
            for (StackTraceElement frame : failed.getStackTrace()) {
                if (frame.getClassName().startsWith("com.hyzensmp")) {
                    log.accept("             at " + frame);
                    break;
                }
            }
            return 1;
        }
    }

    private static Claim sampleClaim(boolean money) {
        return new Claim(1L, UUID.randomUUID(),
                money ? null : new ItemStack(Material.DIAMOND, 8),
                money ? new BigDecimal("500.00") : null,
                money ? null : "minecraft:diamond", money ? 0 : 8,
                money ? Claim.Reason.SALE_PROCEEDS : Claim.Reason.EXPIRED, 1L,
                Instant.now().minusSeconds(600), Instant.now(), false);
    }

    private static Listing sample() {
        return new Listing(1L, UUID.randomUUID(), "seller", new ItemStack(Material.DIAMOND, 8),
                "minecraft:diamond", 8, null, new BigDecimal("500.00"), new BigDecimal("500.00"),
                Listing.Status.ACTIVE, Instant.now(), Instant.now().plusSeconds(3600), null);
    }
}
