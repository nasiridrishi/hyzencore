package com.hyzensmp.core.util;

import org.bukkit.inventory.ItemStack;

/**
 * ItemStack to bytes and back, for items that have to survive in a database.
 *
 * <p>Paper's byte form is raw NBT and is run through the DataFixerUpper on read, so a stack stored
 * before a Minecraft upgrade still loads after it. That matters here: an auction mailbox claim can
 * sit unread across a version bump. It also sidesteps YAML entirely, which cannot round-trip a
 * display name containing a control character (SnakeYAML re-tags it {@code !!binary} and hands back
 * a byte array instead of a String).
 */
public final class ItemCodec {

    /** Refuses anything larger. A shulker full of written books would otherwise sit on every page. */
    public static final int MAX_BYTES = 64 * 1024;

    private ItemCodec() {
    }

    public static byte[] encode(ItemStack stack) {
        if (stack == null || stack.getType().isAir() || stack.getAmount() <= 0) {
            throw new IllegalArgumentException("Refusing to encode an empty item stack");
        }
        return stack.serializeAsBytes();
    }

    /**
     * Decode, or null if the bytes are unusable. Never throws: callers hold rows written by older
     * servers and by other people, and one bad row must not take down a page or a sweep.
     */
    public static ItemStack decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES) {
            return null;
        }
        ItemStack stack;
        try {
            stack = ItemStack.deserializeBytes(bytes);
        } catch (Throwable malformed) {
            // Crafted NBT can throw errors, not only exceptions.
            return null;
        }
        if (stack == null || stack.getType().isAir() || stack.getAmount() <= 0) {
            return null;
        }
        return stack;
    }
}
