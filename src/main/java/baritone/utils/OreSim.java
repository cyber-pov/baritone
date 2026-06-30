/*
 * This file is part of Baritone.
 *
 * Baritone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Baritone is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Baritone.  If not, see <https://www.gnu.org/licenses/>.
 */

package baritone.utils;

import baritone.api.utils.BlockOptionalMetaLookup;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import net.minecraft.world.level.levelgen.feature.configurations.OreConfiguration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import static baritone.api.utils.BlockOptionalMeta.ServerLevelStub;

/**
 * ORESIM: predicts overworld ore locations from a world seed by reproducing vanilla ore feature placement,
 * so that the mine process can path towards ores in unloaded chunks ("seed x-ray").
 * <p>
 * Only the ore vein <i>center</i> (the origin passed to {@link OreFeature}) is reproduced; the vein shape, the
 * stone/deepslate target test and the air-exposure discard are not simulated. The actual ore blocks are picked up by
 * Baritone's normal scan once the predicted chunk loads, so predictions act as exploration targets that self-correct.
 *
 * @author Baritone v2.0 fork
 */
public final class OreSim {

    private static volatile OreSim instance;

    /** A single predicted ore vein center plus the ore blocks it could produce (stone/deepslate variants). */
    public static final class Prediction {
        public final BlockPos pos;
        public final Set<Block> blocks;

        Prediction(BlockPos pos, Set<Block> blocks) {
            this.pos = pos;
            this.blocks = blocks;
        }
    }

    /** A vanilla ore feature with its global decoration coordinates (step, index) and its result blocks. */
    private static final class OreEntry {
        final int step;
        final int index;
        final PlacedFeature feature;
        final Set<Block> blocks;

        OreEntry(int step, int index, PlacedFeature feature, Set<Block> blocks) {
            this.step = step;
            this.index = index;
            this.feature = feature;
            this.blocks = blocks;
        }
    }

    private final NoiseBasedChunkGenerator generator;
    private final WorldGenLevel simLevel;
    private final List<OreEntry> oreFeatures;
    private final int minY;

    // cache of per-chunk predictions, invalidated when the seed changes
    private final ConcurrentHashMap<Long, List<Prediction>> cache = new ConcurrentHashMap<>();
    private volatile long cachedSeed;

    public static OreSim instance() {
        OreSim local = instance;
        if (local == null) {
            synchronized (OreSim.class) {
                local = instance;
                if (local == null) {
                    local = new OreSim();
                    instance = local;
                }
            }
        }
        return local;
    }

    private OreSim() {
        RegistryAccess ra = ServerLevelStub.fastCreate().registryAccess();

        Registry<MultiNoiseBiomeSourceParameterList> presetReg = ra.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST);
        Holder<MultiNoiseBiomeSourceParameterList> presetHolder = presetReg.wrapAsHolder(presetReg.getValueOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD));
        MultiNoiseBiomeSource biomeSource = MultiNoiseBiomeSource.createFromPreset(presetHolder);
        Registry<NoiseGeneratorSettings> noiseReg = ra.lookupOrThrow(Registries.NOISE_SETTINGS);
        Holder<NoiseGeneratorSettings> settings = noiseReg.wrapAsHolder(noiseReg.getValueOrThrow(NoiseGeneratorSettings.OVERWORLD));
        this.generator = new NoiseBasedChunkGenerator(biomeSource, settings);
        this.minY = this.generator.getMinY();

        Registry<Biome> biomeReg = ra.lookupOrThrow(Registries.BIOME);
        Holder<Biome> plains = biomeReg.wrapAsHolder(biomeReg.getValueOrThrow(Biomes.PLAINS));
        this.simLevel = makeSimLevel(plains);

        // Reproduce vanilla's global, biome-merged feature ordering so the (step, index) seeds match the server.
        List<FeatureSorter.StepFeatureData> perStep = FeatureSorter.buildFeaturesPerStep(
                List.copyOf(biomeSource.possibleBiomes()),
                biome -> biome.value().getGenerationSettings().features(),
                true
        );
        List<OreEntry> ores = new ArrayList<>();
        for (int step = 0; step < perStep.size(); step++) {
            List<PlacedFeature> feats = perStep.get(step).features();
            for (int index = 0; index < feats.size(); index++) {
                PlacedFeature pf = feats.get(index);
                ConfiguredFeature<?, ?> cf = pf.feature().value();
                if (cf.feature() instanceof OreFeature && cf.config() instanceof OreConfiguration oc) {
                    Set<Block> blocks = new HashSet<>();
                    for (OreConfiguration.TargetBlockState target : oc.targetStates) {
                        blocks.add(target.state.getBlock());
                    }
                    ores.add(new OreEntry(step, index, pf, blocks));
                }
            }
        }
        this.oreFeatures = ores;
    }

    /**
     * Predicts ore vein centers matching {@code filter} for the given seed in the chunks within {@code chunkRadius}
     * chunks of the chunk at ({@code centerChunkX}, {@code centerChunkZ}).
     */
    public List<BlockPos> predict(long seed, int centerChunkX, int centerChunkZ, int chunkRadius, BlockOptionalMetaLookup filter) {
        if (seed != cachedSeed) {
            cache.clear();
            cachedSeed = seed;
        }
        List<BlockPos> out = new ArrayList<>();
        for (int cx = centerChunkX - chunkRadius; cx <= centerChunkX + chunkRadius; cx++) {
            for (int cz = centerChunkZ - chunkRadius; cz <= centerChunkZ + chunkRadius; cz++) {
                for (Prediction p : chunk(seed, cx, cz)) {
                    if (matches(filter, p.blocks)) {
                        out.add(p.pos);
                    }
                }
            }
        }
        return out;
    }

    private static boolean matches(BlockOptionalMetaLookup filter, Set<Block> blocks) {
        for (Block b : blocks) {
            if (filter.has(b)) {
                return true;
            }
        }
        return false;
    }

    private List<Prediction> chunk(long seed, int cx, int cz) {
        return cache.computeIfAbsent(BlockPos.asLong(cx, 0, cz), key -> simulateChunk(seed, cx, cz));
    }

    private List<Prediction> simulateChunk(long seed, int cx, int cz) {
        List<Prediction> result = new ArrayList<>();
        WorldgenRandom rand = new WorldgenRandom(new LegacyRandomSource(0L));
        long popSeed = rand.setDecorationSeed(seed, cx << 4, cz << 4);
        BlockPos origin = new BlockPos(cx << 4, minY, cz << 4);
        for (OreEntry ore : oreFeatures) {
            rand.setFeatureSeed(popSeed, ore.index, ore.step);
            PlacementContext ctx = new PlacementContext(simLevel, generator, Optional.of(ore.feature));
            Stream<BlockPos> stream = Stream.of(origin);
            for (PlacementModifier modifier : ore.feature.placement()) {
                final PlacementModifier m = modifier;
                stream = stream.flatMap(bp -> m.getPositions(ctx, rand, bp));
            }
            stream.forEach(pos -> result.add(new Prediction(pos.immutable(), ore.blocks)));
        }
        return result;
    }

    /**
     * Builds the stub level reached by ore placement modifiers ({@code getMinY}/{@code getHeight}/{@code getMaxY}
     * for height ranges, {@code getBiome} for the biome filter).
     * <p>
     * Implemented as a concrete {@link ServerLevelStub} subclass with real {@code @Override} methods rather than a
     * {@link java.lang.reflect.Proxy} dispatching on {@code method.getName()}. The proxy approach only worked in dev
     * (mojmap runtime): on a real server the game runs under intermediary mappings, so {@code method.getName()}
     * returns obfuscated names (e.g. {@code getMinY} is {@code method_31607}) and never matched the mojmap string
     * literals, throwing {@code UnsupportedOperationException} on the first placement call. Real overrides are
     * remapped by the remapper and dispatch via the vtable, so they work in both environments.
     */
    private WorldGenLevel makeSimLevel(Holder<Biome> biome) {
        OreSimLevel lv = OreSimLevel.create();
        lv.simMinY = this.minY;
        lv.simHeight = this.generator.getGenDepth();
        lv.simBiome = biome;
        return lv;
    }

    /**
     * Concrete stub level for ore placement. Allocated via {@code Unsafe} (no constructor runs), so every field is
     * default-initialized; only the handful of methods that placement modifiers actually reach are overridden, and
     * the rest are inherited from {@link ServerLevelStub} (notably {@code registryAccess}, plus {@code getLevel}
     * which {@link net.minecraft.server.level.ServerLevel} already implements as {@code return this} without touching
     * any field). Reaching an un-overridden method that uses a null field will NPE; the overridden set is the same
     * one the previous proxy answered, i.e. the empirically reached methods.
     */
    public static final class OreSimLevel extends ServerLevelStub {

        private int simMinY;
        private int simHeight;
        private Holder<Biome> simBiome;

        // Never invoked (Unsafe#allocateInstance bypasses constructors); present only so the class compiles, since
        // ServerLevelStub has no no-arg constructor to chain to implicitly.
        private OreSimLevel() {
            super(null, null, null, null, null, null, false, 0L, null, false, null);
        }

        static OreSimLevel create() {
            try {
                return (OreSimLevel) ServerLevelStub.getUnsafe().allocateInstance(OreSimLevel.class);
            } catch (InstantiationException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public int getMinY() {
            return simMinY;
        }

        @Override
        public int getHeight() {
            return simHeight;
        }

        @Override
        public int getMaxY() {
            return simMinY + simHeight - 1;
        }

        @Override
        public Holder<Biome> getBiome(BlockPos pos) {
            return simBiome;
        }
    }
}
