package com.hyzensmp.core.module.crates;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.configuration.ConfigurationSection;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Logger;

/** What a key can give, from {@code modules.crates}. Immutable, rebuilt when the config is reloaded. */
final class Catalogue {

    enum Kind { TAG, TRAIL }

    record Tier(String id, String label, String color, int weight) { }

    record Cosmetic(String id, Kind kind, Tier tier, String name, Component tag, Particle particle, int count, Material icon) {

        String title() {
            return tier.color() + name;
        }
    }

    private final Map<String, Tier> tiers;
    private final Map<String, Cosmetic> cosmetics;
    private final Map<Tier, List<Cosmetic>> byTier;
    private final int totalWeight;

    private Catalogue(Map<String, Tier> tiers, Map<String, Cosmetic> cosmetics) {
        this.tiers = tiers;
        this.cosmetics = cosmetics;
        Map<Tier, List<Cosmetic>> grouped = new LinkedHashMap<>();
        for (Cosmetic cosmetic : cosmetics.values()) {
            grouped.computeIfAbsent(cosmetic.tier(), t -> new ArrayList<>()).add(cosmetic);
        }
        int weight = 0;
        for (Tier tier : grouped.keySet()) {
            weight += tier.weight();
        }
        this.byTier = grouped;
        this.totalWeight = weight;
    }

    static Catalogue from(ConfigurationSection section, Logger log) {
        MiniMessage mini = MiniMessage.miniMessage();
        Map<String, Tier> tiers = new LinkedHashMap<>();
        ConfigurationSection tierSection = section == null ? null : section.getConfigurationSection("tiers");
        if (tierSection != null) {
            for (String id : tierSection.getKeys(false)) {
                int weight = tierSection.getInt(id + ".weight", 0);
                if (weight > 0) {
                    tiers.put(id, new Tier(id, tierSection.getString(id + ".label", id),
                            tierSection.getString(id + ".color", "<white>"), weight));
                }
            }
        }
        Map<String, Cosmetic> cosmetics = new LinkedHashMap<>();
        for (Kind kind : Kind.values()) {
            String path = kind == Kind.TAG ? "tags" : "trails";
            ConfigurationSection list = section == null ? null : section.getConfigurationSection(path);
            if (list == null) {
                continue;
            }
            for (String key : list.getKeys(false)) {
                ConfigurationSection entry = list.getConfigurationSection(key);
                Tier tier = entry == null ? null : tiers.get(entry.getString("tier", ""));
                if (tier == null) {
                    log.warning("Crates: " + path + "." + key + " has no known tier with a weight; skipped.");
                    continue;
                }
                String id = kind.name().toLowerCase(Locale.ROOT) + ":" + key.toLowerCase(Locale.ROOT);
                String name = entry.getString("name", key);
                Material icon = Material.matchMaterial(entry.getString("icon", kind == Kind.TAG ? "NAME_TAG" : "BLAZE_POWDER"));
                if (icon == null || !icon.isItem()) {
                    icon = kind == Kind.TAG ? Material.NAME_TAG : Material.BLAZE_POWDER;
                }
                if (kind == Kind.TAG) {
                    String tag = entry.getString("tag", "");
                    if (tag.isBlank()) {
                        log.warning("Crates: tags." + key + " has no tag; skipped.");
                        continue;
                    }
                    cosmetics.put(id, new Cosmetic(id, kind, tier, name, mini.deserialize(tag), null, 0, icon));
                } else {
                    Particle particle = particle(entry.getString("particle", ""));
                    if (particle == null) {
                        log.warning("Crates: trails." + key + " needs a particle that takes no extra data; skipped.");
                        continue;
                    }
                    cosmetics.put(id, new Cosmetic(id, kind, tier, name, null, particle,
                            Math.max(1, Math.min(10, entry.getInt("count", 2))), icon));
                }
            }
        }
        return new Catalogue(tiers, Collections.unmodifiableMap(cosmetics));
    }

    private static Particle particle(String name) {
        try {
            Particle particle = Particle.valueOf(name.toUpperCase(Locale.ROOT));
            return particle.getDataType() == Void.class ? particle : null;
        } catch (IllegalArgumentException unknown) {
            return null;
        }
    }

    boolean empty() {
        return cosmetics.isEmpty();
    }

    Cosmetic get(String id) {
        return id == null || id.isEmpty() ? null : cosmetics.get(id);
    }

    Cosmetic get(String id, Kind kind) {
        Cosmetic cosmetic = get(id);
        return cosmetic != null && cosmetic.kind() == kind ? cosmetic : null;
    }

    List<Cosmetic> all() {
        return List.copyOf(cosmetics.values());
    }

    List<Cosmetic> of(Kind kind) {
        List<Cosmetic> out = new ArrayList<>();
        for (Cosmetic cosmetic : cosmetics.values()) {
            if (cosmetic.kind() == kind) {
                out.add(cosmetic);
            }
        }
        return out;
    }

    List<String> ids() {
        return List.copyOf(cosmetics.keySet());
    }

    /** Percent chance of this exact cosmetic per key; tiers with nothing in them do not count. */
    double chance(Cosmetic cosmetic) {
        List<Cosmetic> tier = byTier.get(cosmetic.tier());
        return tier == null || totalWeight == 0 ? 0 : 100.0 * cosmetic.tier().weight() / totalWeight / tier.size();
    }

    Cosmetic roll() {
        if (totalWeight == 0) {
            return null;
        }
        int pick = ThreadLocalRandom.current().nextInt(totalWeight);
        for (Map.Entry<Tier, List<Cosmetic>> tier : byTier.entrySet()) {
            pick -= tier.getKey().weight();
            if (pick < 0) {
                List<Cosmetic> options = tier.getValue();
                return options.get(ThreadLocalRandom.current().nextInt(options.size()));
            }
        }
        return null;
    }

    Cosmetic any() {
        List<Cosmetic> all = all();
        return all.isEmpty() ? null : all.get(ThreadLocalRandom.current().nextInt(all.size()));
    }

    Tier tier(String id) {
        return tiers.get(id);
    }
}
