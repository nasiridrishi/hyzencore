package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.HyzenCore;
import com.hyzensmp.core.module.staff.StaffModule;
import com.hyzensmp.core.util.DiscordWebhook;
import com.hyzensmp.core.util.Messages;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Announces new listings in game and to Discord. Material only, never the custom name: that is player-written text. */
final class ListingAnnouncer {

    /** Discord allows about 30 posts a minute per webhook; staying well under it avoids 429s. */
    private static final long DISCORD_MIN_GAP_MILLIS = 2_500L;

    private final HyzenCore plugin;
    private final AuctionModule module;
    private final boolean enabled;
    private final long sellerCooldownMillis;
    private final BigDecimal minPrice;
    private final DiscordWebhook webhook;
    private final Map<UUID, Long> lastBySeller = new ConcurrentHashMap<>();

    ListingAnnouncer(HyzenCore plugin, AuctionModule module, ConfigurationSection section) {
        this.plugin = plugin;
        this.module = module;
        this.enabled = section != null && section.getBoolean("enabled", true);
        this.sellerCooldownMillis = Math.max(0L, section == null ? 60L : section.getLong("seller-cooldown-seconds", 60L)) * 1000L;
        this.minPrice = BigDecimal.valueOf(section == null ? 0.0 : section.getDouble("min-price", 0.0));
        this.webhook = enabled ? DiscordWebhook.of(plugin, section == null ? "" : section.getString("discord-webhook", ""),
                "auction.announce.discord-webhook", "Auction", DISCORD_MIN_GAP_MILLIS) : null;
        if (enabled) {
            plugin.getLogger().info("Auction listing announcements on" + (webhook == null ? " (no Discord webhook)." : ", with Discord."));
        }
    }

    /** Called on the seller's thread once the listing exists. */
    void listed(Player seller, long id, ItemStack item, BigDecimal price) {
        if (!enabled || price.compareTo(minPrice) < 0) {
            return;
        }
        long now = System.currentTimeMillis();
        Long last = lastBySeller.get(seller.getUniqueId());
        if (last != null && now - last < sellerCooldownMillis) {
            return;
        }
        lastBySeller.put(seller.getUniqueId(), now);

        String itemName = AuctionMenu.pretty(item.getType().getKey().toString());
        String priceText = module.economy().format(price);
        Component line = plugin.messages().render("ah-announce",
                        Messages.placeholder("seller", seller.getName()),
                        Messages.placeholder("count", String.valueOf(item.getAmount())),
                        Messages.placeholder("item", itemName),
                        Messages.placeholder("price", priceText))
                .clickEvent(ClickEvent.runCommand("/ah buy " + id))
                .hoverEvent(HoverEvent.showText(plugin.messages().render("ah-announce-hover")));
        for (Player online : plugin.getServer().getOnlinePlayers()) {
            if (!online.equals(seller) && online.canSee(seller)) {
                online.sendMessage(line);
            }
        }
        // A vanished seller would otherwise be announced as online to the whole Discord.
        boolean vanished = plugin.modules().get("staff") instanceof StaffModule staff && staff.isVanished(seller.getUniqueId());
        if (webhook != null && !vanished) {
            webhook.post(seller.getName() + " listed " + item.getAmount() + "x " + itemName + " for " + priceText);
        }
    }
}
