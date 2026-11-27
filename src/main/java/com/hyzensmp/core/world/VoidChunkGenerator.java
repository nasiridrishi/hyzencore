package com.hyzensmp.core.world;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.generator.BiomeProvider;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.WorldInfo;
import org.jspecify.annotations.NonNull;

import java.util.Random;

/**
 * Empty world generator, for hub and event worlds whose only content is a pasted build.
 *
 * <p>{@link ChunkGenerator} is already void by default, so only the two members that default to
 * null need supplying. The fixed spawn is required: without it the server searches for a safe
 * surface, and there is none.
 */
public final class VoidChunkGenerator extends ChunkGenerator {

    private final BiomeProvider biomeProvider;
    private final int spawnY;

    public VoidChunkGenerator(Biome biome, int spawnY) {
        this.biomeProvider = new VoidBiomeProvider(biome);
        this.spawnY = spawnY;
    }

    @Override
    public BiomeProvider getDefaultBiomeProvider(@NonNull WorldInfo worldInfo) {
        return biomeProvider;
    }

    @Override
    public Location getFixedSpawnLocation(@NonNull World world, @NonNull Random random) {
        return new Location(world, 0.5, spawnY, 0.5);
    }
}
