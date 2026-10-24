package com.temog.notminelegacy.environment.temperature.internal;

import com.temog.notminelegacy.environment.temperature.AmbientTemperatureProvider;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Not API. The native ambient model (v2.1 section 3.3), the default provider
 * ({@link TemperatureConfig#NATIVE_PROVIDER_ID}):
 * <pre>
 *   guard   chunk = getChunkNow(x&gt;&gt;4, z&gt;&gt;4) (FULL only), else NaN (no getBiome fallback)
 *   q       = chunk.getNoiseBiome(x&gt;&gt;2, y&gt;&gt;2, z&gt;&gt;2)
 *   skyY    = chunk.getHeight(MOTION_BLOCKING, x, z) + 1    exposed = max(0, skyY - (y + 1)) == 0
 *   solidY  = chunk.getHeight(OCEAN_FLOOR, x, z) + 1        depth   = max(0, solidY - (y + 1))
 *   base    = q.getModifiedClimateSettings().temperature() + biome.offset + dim.offset
 *   alt     = dim.altitude ? -max(0, y - dim.altitudeStart) * dim.lapsePerBlock : 0
 *   day     = exposed &amp;&amp; !fixedTime ? dim.diurnalAmplitude * biome.diurnalScale * sin(2 pi dayTime/24000) : 0
 *   weather = exposed &amp;&amp; dim.weather &amp;&amp; q.hasPrecipitation() &amp;&amp; isRaining
 *               ? rainLevel * (coldEnoughToSnow ? dim.snow : dim.rain) + (thundering ? dim.thunder : 0) : 0
 *   ambient = lerp(base + alt + day + weather, dim.underground..., clamp((depth - start) / span, 0, 1))
 * </pre>
 * Two heightmap reads, no {@code canSeeSky}, no access transformer. Climate parameters come from the
 * current snapshot's {@link ClimateTables}.
 *
 * <p>Owner: lane L2.
 */
public final class NativeAmbientProvider implements AmbientTemperatureProvider {

    public static final NativeAmbientProvider INSTANCE = new NativeAmbientProvider();

    /** Server thread only (the facade gate guarantees it): plain scratch, no allocation. */
    private static boolean lastExposed;
    private static int lastDepth;

    private NativeAmbientProvider() {}

    @Override
    public ResourceLocation id() {
        return TemperatureConfig.NATIVE_PROVIDER_ID;
    }

    /** SPI entry; the facade has already passed the gate, so {@code level} is the server thread's {@code ServerLevel}. */
    @Override
    public float ambient(Level level, BlockPos pos) {
        return compute((ServerLevel) level, pos);
    }

    /** The model. {@code NaN} when the column is absent or there is no snapshot. */
    public static float compute(ServerLevel level, BlockPos pos) {
        return model(level, pos, false);
    }

    /**
     * The model plus this frame's exposure and depth, recorded for {@link #lastExposed()} and
     * {@link #lastDepth()} (plain static fields; server thread only). Used by the shared
     * {@code sample} frame and the debug command, so the heightmaps are read once.
     */
    public static float computeFrame(ServerLevel level, BlockPos pos) {
        return model(level, pos, true);
    }

    /**
     * Exposure and depth only (the two heightmap reads, no climate), recorded for
     * {@link #lastExposed()} and {@link #lastDepth()}. Used by {@code sample} under a non-native
     * provider, so {@code TemperatureSample.exposed} is always NML's heightmap exposure.
     */
    public static void measureColumn(ServerLevel level, BlockPos pos) {
        int x = pos.getX();
        int z = pos.getZ();
        LevelChunk chunk = LocalField.fullChunk(level, x, z);
        if (chunk == null) {
            lastExposed = false;
            lastDepth = 0;
            return;
        }
        int y = pos.getY();
        lastExposed = Math.max(0, height(chunk, Heightmap.Types.MOTION_BLOCKING, x, z) - (y + 1)) == 0;
        lastDepth = Math.max(0, height(chunk, Heightmap.Types.OCEAN_FLOOR, x, z) - (y + 1));
    }

    /**
     * {@code Level#getHeight} semantics (first free y above the heightmap) read straight from the
     * FULL chunk: {@code ChunkAccess#getHeight} answers the top block, so add 1 (Sol S2-1).
     */
    private static int height(LevelChunk chunk, Heightmap.Types type, int x, int z) {
        return chunk.getHeight(type, x & 15, z & 15) + 1;
    }

    /** Exposure from the last {@link #computeFrame} / {@link #measureColumn}; false when the column was absent. */
    public static boolean lastExposed() {
        return lastExposed;
    }

    /** Solid-roof depth from the last {@link #computeFrame} / {@link #measureColumn}; 0 when the column was absent. */
    public static int lastDepth() {
        return lastDepth;
    }

    // ------------------------------------------------------------------ biomeBase candidate (R-A(b))

    /** Level the cached {@link #candidateManager} reads; weak so a closed level is never pinned. */
    private static java.lang.ref.WeakReference<ServerLevel> candidateLevel = new java.lang.ref.WeakReference<>(null);
    private static net.minecraft.world.level.biome.BiomeManager candidateManager;

    /**
     * NOT WIRED (the facade's {@code biomeBase} is frozen to {@code level.getBiome(pos)}, M1). A
     * measured candidate for decision row R-A(b): the same vanilla {@code BiomeManager#getBiome} fuzz
     * with the same zoom seed ({@code withDifferentSource} keeps it), but its noise-biome source reads
     * the FULL chunk via {@code getChunkNow} instead of {@code Level#getNoiseBiome}'s
     * {@code getChunk(BIOMES)}. That vanilla path allocates on every miss of the 4-entry chunk cache
     * ({@code managedBlock(future::isDone)}, {@code new ChunkPos}). For a FULL chunk both paths
     * answer the same {@code Holder} ({@code ImposterProtoChunk#getNoiseBiome} delegates to the
     * wrapped {@code LevelChunk}); any other column falls back to {@code Level#getNoiseBiome} itself,
     * so the value is the vanilla value everywhere. GT2a checks bit-equality against the facade.
     */
    public static float biomeBaseCandidate(ServerLevel level, BlockPos pos) {
        net.minecraft.world.level.biome.BiomeManager m = candidateManager;
        if (candidateLevel.get() != level || m == null) {
            // non-capturing source: the manager pins no level (it holds only the zoom seed)
            m = level.getBiomeManager().withDifferentSource(NativeAmbientProvider::candidateNoiseBiome);
            candidateManager = m;
            candidateLevel = new java.lang.ref.WeakReference<>(level);
        }
        candidateCurrent = level;
        try {
            return m.getBiome(pos).value().getBaseTemperature();
        } finally {
            candidateCurrent = null;
        }
    }

    /** The level of the {@link #biomeBaseCandidate} call in progress; null outside it. */
    private static ServerLevel candidateCurrent;

    private static Holder<Biome> candidateNoiseBiome(int qx, int qy, int qz) {
        ServerLevel lvl = candidateCurrent;
        LevelChunk c = lvl.getChunkSource().getChunkNow(qx >> 2, qz >> 2);
        return c != null ? c.getNoiseBiome(qx, qy, qz) : lvl.getNoiseBiome(qx, qy, qz);
    }

    // ------------------------------------------------------------------ the model

    private static float model(ServerLevel level, BlockPos pos, boolean record) {
        LevelChunk chunk = LocalField.fullChunk(level, pos.getX(), pos.getZ());
        if (chunk == null) {
            if (record) {
                lastExposed = false;
                lastDepth = 0;
            }
            return Float.NaN;
        }
        ThermalSnapshot snap = ThermalRegistry.current();
        if (snap == null) {
            if (record) {
                lastExposed = false;
                lastDepth = 0;
            }
            return Float.NaN;
        }
        ClimateTables climate = snap.climate();

        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();

        // Same answer as Level#getNoiseBiome for a present chunk, without its BIOMES-status getChunk.
        Holder<Biome> holder = chunk.getNoiseBiome(x >> 2, y >> 2, z >> 2);
        Biome biome = holder.value();

        boolean exposed = Math.max(0, height(chunk, Heightmap.Types.MOTION_BLOCKING, x, z) - (y + 1)) == 0;
        int depth = Math.max(0, height(chunk, Heightmap.Types.OCEAN_FLOOR, x, z) - (y + 1));
        if (record) {
            lastExposed = exposed;
            lastDepth = depth;
        }

        ClimateTables.DimensionClimate dim = climate.dimension(level.dimension());
        ClimateTables.BiomeClimate bc = climate.biome(biome);

        float base = biome.getModifiedClimateSettings().temperature() + bc.offset() + dim.offset();

        float alt = 0.0F;
        if (dim.altitude()) {
            alt = -Math.max(0.0F, y - dim.altitudeStart()) * dim.lapsePerBlock();
        }

        float day = 0.0F;
        if (exposed && !level.dimensionType().hasFixedTime()) {
            float phase = (float) (level.getDayTime() % 24000L) / 24000.0F;
            day = dim.diurnalAmplitude() * bc.diurnalScale() * Mth.sin(phase * (Mth.PI * 2.0F));
        }

        float weather = 0.0F;
        if (exposed && dim.weather() && biome.hasPrecipitation() && level.isRaining()) {
            weather = level.getRainLevel(1.0F) * (biome.coldEnoughToSnow(pos) ? dim.snow() : dim.rain());
            if (level.isThundering()) {
                weather += dim.thunder();
            }
        }

        float surface = base + alt + day + weather;
        if (!dim.underground()) {
            return surface;
        }
        float t = Mth.clamp((depth - dim.undergroundStart()) / dim.undergroundSpan(), 0.0F, 1.0F);
        return Mth.lerp(t, surface, dim.undergroundTemperature());
    }
}
