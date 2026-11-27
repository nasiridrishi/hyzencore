package com.hyzensmp.core.module.auction;

import com.hyzensmp.core.util.ItemCodec;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.block.Container;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.BundleMeta;
import org.bukkit.inventory.meta.ItemMeta;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Whether an item may be listed at all. The only gate between a player's hand and the database, so
 * every reason a listing must be refused belongs here rather than spread across the sell paths.
 */
final class ItemGuard {

    /** How deep to walk nested containers. Vanilla cannot nest shulkers; crafted NBT can. */
    private static final int MAX_DEPTH = 3;

    /** Why a listing was refused: a message key and the item or word to name in it. */
    record Refusal(String messageKey, String detail) { }

    /**
     * NFKD folds fullwidth and accented forms but never crosses scripts, so Cyrillic and Greek
     * lookalikes need naming. Past these it is an arms race not worth fighting at this player count.
     */
    private static final Map<Character, Character> HOMOGLYPHS = Map.ofEntries(
            Map.entry('\u0430', 'a'), Map.entry('\u0435', 'e'), Map.entry('\u043e', 'o'),
            Map.entry('\u0440', 'p'), Map.entry('\u0441', 'c'), Map.entry('\u0445', 'x'),
            Map.entry('\u0455', 's'), Map.entry('\u0456', 'i'), Map.entry('\u0443', 'y'),
            Map.entry('\u03b1', 'a'), Map.entry('\u03bf', 'o'), Map.entry('\u03c1', 'p'),
            Map.entry('\u03bd', 'v'), Map.entry('\u0501', 'd'), Map.entry('\u04bb', 'h'));

    private ItemGuard() {
    }

    /** Null when the item may be listed. */
    static Refusal check(ItemStack stack, Set<Material> blockedItems, Set<String> blockedNames) {
        if (stack == null || stack.getType().isAir() || stack.getAmount() <= 0) {
            return new Refusal("ah-sell-empty-hand", "");
        }
        Material blocked = findBlocked(stack, blockedItems, 0);
        if (blocked != null) {
            return new Refusal("ah-sell-blocked-item", AuctionMenu.pretty(blocked.getKey().toString()));
        }
        String word = blockedWord(stack, blockedNames);
        if (word != null) {
            return new Refusal("ah-sell-blocked-name", word);
        }
        // Encoding above the decode ceiling would insert a row nothing can ever read back, which
        // destroys the item: the sweep mails a claim that AuctionModule refuses as damaged.
        if (ItemCodec.encode(stack).length > ItemCodec.MAX_BYTES) {
            return new Refusal("ah-sell-too-big", "");
        }
        return null;
    }

    /**
     * The first blocked material in the stack or anything it carries. A top-level check alone would
     * pass bedrock hidden inside a shulker box or a bundle, which is the hole AH3 left for here.
     */
    private static Material findBlocked(ItemStack stack, Set<Material> blocked, int depth) {
        if (stack == null || stack.getType().isAir()) {
            return null;
        }
        if (blocked.contains(stack.getType())) {
            return stack.getType();
        }
        if (depth >= MAX_DEPTH || !stack.hasItemMeta()) {
            return null;
        }
        for (ItemStack nested : contents(stack.getItemMeta())) {
            Material found = findBlocked(nested, blocked, depth + 1);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static ItemStack[] contents(ItemMeta meta) {
        if (meta instanceof BlockStateMeta block && block.hasBlockState()
                && block.getBlockState() instanceof Container container) {
            return container.getInventory().getContents();
        }
        if (meta instanceof BundleMeta bundle) {
            return bundle.getItems().toArray(new ItemStack[0]);
        }
        return new ItemStack[0];
    }

    private static String blockedWord(ItemStack stack, Set<String> blockedNames) {
        if (blockedNames.isEmpty()) {
            return null;
        }
        String name = displayName(stack);
        if (name == null) {
            return null;
        }
        String haystack = normalise(name);
        for (String word : blockedNames) {
            String needle = normalise(word);
            if (!needle.isEmpty() && haystack.contains(needle)) {
                return word;
            }
        }
        return null;
    }

    /**
     * Both sides are folded the same way so decorated and spaced evasions collapse onto the plain
     * word: NFKD, drop combining marks and anything that is not a letter or digit, then squash
     * repeats. Catches fullwidth, diacritics, s p a c i n g, s-l-u-r and sllluuur.
     */
    static String normalise(String raw) {
        String folded = Normalizer.normalize(raw, Normalizer.Form.NFKD).toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder(folded.length());
        int previous = -1;
        for (int i = 0; i < folded.length(); i++) {
            char current = HOMOGLYPHS.getOrDefault(folded.charAt(i), folded.charAt(i));
            if (Character.getType(current) == Character.NON_SPACING_MARK
                    || !Character.isLetterOrDigit(current)) {
                continue;
            }
            if (current != previous) {
                out.append(current);
                previous = current;
            }
        }
        return out.toString();
    }

    private static String displayName(ItemStack stack) {
        if (!stack.hasItemMeta() || !stack.getItemMeta().hasDisplayName()) {
            return null;
        }
        return PlainTextComponentSerializer.plainText().serialize(stack.getItemMeta().displayName());
    }
}
