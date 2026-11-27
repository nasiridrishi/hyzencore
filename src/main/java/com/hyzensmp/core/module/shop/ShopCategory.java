package com.hyzensmp.core.module.shop;

import org.bukkit.Material;

import java.util.List;

/** One /shop hub button and the items its page sells. {@code slot} is the hub slot (0-26). */
record ShopCategory(String id, String title, Material icon, int slot, List<ShopItem> items) {
}
