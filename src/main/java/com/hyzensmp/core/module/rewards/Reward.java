package com.hyzensmp.core.module.rewards;

import com.hyzensmp.core.module.economy.EconomyService;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

record Reward(BigDecimal money, Map<Material, Integer> items) {

    static final Reward NONE = new Reward(BigDecimal.ZERO.setScale(EconomyService.SCALE), Map.of());

    boolean paysMoney() {
        return money.signum() > 0;
    }

    /** Split into stacks no bigger than each item's own maximum, so a fit check counts real slots. */
    List<ItemStack> stacks() {
        List<ItemStack> out = new ArrayList<>();
        items.forEach((material, amount) -> {
            int left = amount;
            while (left > 0) {
                int size = Math.min(left, material.getMaxStackSize());
                out.add(new ItemStack(material, size));
                left -= size;
            }
        });
        return out;
    }

    String describe(EconomyService economy) {
        StringJoiner out = new StringJoiner(", ");
        if (paysMoney()) {
            out.add(economy.format(money));
        }
        items.forEach((material, amount) -> out.add(amount + "x " + material.name().toLowerCase().replace('_', ' ')));
        return out.length() == 0 ? "nothing" : out.toString();
    }

    String audit() {
        StringJoiner out = new StringJoiner(",");
        items.forEach((material, amount) -> out.add(material.getKey() + "*" + amount));
        return out.toString();
    }
}
