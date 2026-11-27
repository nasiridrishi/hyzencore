package com.hyzensmp.core.module.shop;

import org.bukkit.Material;

import java.math.BigDecimal;

/**
 * One entry in the server shop: a material with an optional buy price (cost to buy one) and an
 * optional sell price (paid per one sold). A null price disables that side, so an item can be
 * buy-only, sell-only, or both. Prices are per single item, normalized to scale 2 by config parsing.
 * {@code amount} is how many one left-click buys.
 */
public record ShopItem(Material material, BigDecimal buyPrice, BigDecimal sellPrice, int amount) {

    public boolean canBuy() {
        return buyPrice != null;
    }

    public boolean canSell() {
        return sellPrice != null;
    }
}
