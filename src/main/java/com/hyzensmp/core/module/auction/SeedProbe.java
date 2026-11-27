package com.hyzensmp.core.module.auction;

import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import net.kyori.adventure.text.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * TEMPORARY. Fills the auction house with listings that carry real serialised items, so the grid
 * actually draws and paging has something to page through. Delete with {@code com.hyzensmp.core.dev}.
 */
public final class SeedProbe {

    /** Not a real player, so the rows are unambiguous to clear afterwards. */
    public static final UUID SEED_SELLER = UUID.fromString("00000000-0000-4000-8000-00000000e5ed");

    private static final Material[] TYPES = {
            Material.DIAMOND, Material.NETHERITE_INGOT, Material.ELYTRA, Material.OAK_LOG,
            Material.IRON_INGOT, Material.GOLD_INGOT, Material.EMERALD, Material.REDSTONE,
            Material.ANCIENT_DEBRIS, Material.TOTEM_OF_UNDYING, Material.SHULKER_BOX,
            Material.ENCHANTED_GOLDEN_APPLE };

    private SeedProbe() {
    }

    public static void run(AuctionModule module, int count, Consumer<String> log) {
        if (module == null || !module.available()) {
            log.accept("   skip   auction module inactive");
            return;
        }
        AuctionSettings settings = module.settings();
        Instant expires = Instant.now().plus(settings.listingDuration());
        int made = 0;
        for (int i = 0; i < count; i++) {
            Material material = TYPES[i % TYPES.length];
            int amount = 1 + (i * 7) % Math.max(1, material.getMaxStackSize());
            ItemStack stack = new ItemStack(material, amount);
            if (i % 5 == 0) {
                ItemMeta meta = stack.getItemMeta();
                meta.displayName(Component.text("Seeded #" + i));
                stack.setItemMeta(meta);
            }
            BigDecimal price = new BigDecimal(2 + (i * 137) % 50_000).setScale(2);
            Long id = module.repository().insert(SEED_SELLER, "SeedShop", stack, price,
                    settings.payoutFor(price), expires, Integer.MAX_VALUE, Integer.MAX_VALUE).join();
            if (id != null) {
                made++;
            }
        }
        log.accept("seeded " + made + " listing(s) under " + SEED_SELLER);
    }

    public static void clear(AuctionModule module, Consumer<String> log) {
        if (module == null || !module.available()) {
            return;
        }
        int cancelled = 0;
        for (Listing listing : module.repository().bySeller(SEED_SELLER, 10_000).join()) {
            if (Boolean.TRUE.equals(module.repository().cancel(listing.id(), SEED_SELLER).join())) {
                cancelled++;
            }
        }
        log.accept("cancelled " + cancelled + " seeded listing(s); their claims remain under "
                + SEED_SELLER + " and are harmless.");
    }
}
