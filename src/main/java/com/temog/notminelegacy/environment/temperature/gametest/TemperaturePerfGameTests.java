package com.temog.notminelegacy.environment.temperature.gametest;

import com.mojang.logging.LogUtils;
import com.temog.notminelegacy.NotMineLegacy;
import com.temog.notminelegacy.environment.EnvironmentSampler;
import com.temog.notminelegacy.environment.temperature.NmlTemperature;
import com.temog.notminelegacy.environment.temperature.TemperatureChannel;
import com.temog.notminelegacy.environment.temperature.ThermalSource;
import com.temog.notminelegacy.environment.temperature.internal.NativeAmbientProvider;
import com.temog.notminelegacy.environment.temperature.internal.TemperatureCounters;
import com.temog.notminelegacy.environment.temperature.internal.ThermalEntityTracker;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;
import org.slf4j.Logger;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;

/**
 * Not API. WF2 lane L7c: the temperature performance harness (v2.1 section 7.3 rows GT2a, GT2b,
 * GT2b+ and GT15). Print only: the tables go to the log with the prefix {@code [NML-PERF]} and the
 * integrator copies them into {@code wf2/gt-output.txt}. The tests assert <b>correctness only</b>
 * (finite values, expected zeros, counter equalities); there is no timing or allocation assertion in
 * WF2.
 *
 * <p>Microbench rules (section 7.3, P14): stable force-loaded chunks, a separate warm-up phase, every
 * result folded into an accumulator that is printed, p50/p95/p99 over batches, and allocated bytes per
 * call from {@code com.sun.management.ThreadMXBean#getThreadAllocatedBytes} deltas (O12).
 *
 * <p>The scenes live in a remote, disposable area of the gametest level (far from every structure
 * another test uses), are built and measured inside one server tick, and are cleared at the end. The
 * class has its own gametest batch, so it never runs in parallel with the correctness tests (they
 * share the plain {@link TemperatureCounters} fields). It uses the template id {@code empty} that lane
 * L7a's {@code NmlGameTestTemplates} registers. Forge only loads {@code @GameTestHolder} classes for
 * enabled namespaces, and each test fails fast with a clear message when the prerequisites (test
 * content, available table) are missing.
 */
@GameTestHolder(NotMineLegacy.MODID)
@PrefixGameTestTemplate(false)
public final class TemperaturePerfGameTests {

    private static final Logger LOG = LogUtils.getLogger();
    private static final String TAG = "[NML-PERF] ";
    private static final String BATCH = "nml_perf";

    // Remote area: block coordinates far from the gametest grid, chunk aligned.
    private static final int REMOTE_X = 160000;
    private static final int REMOTE_Z = 160000;

    private static final int CALLS = 100_000;
    private static final int WARMUP_CALLS = 50_000;
    private static final int BATCH_SIZE = 1_000;
    private static final int POSITIONS = 4096;

    private static final Direction[] FACES = Direction.values();

    private static final int OP_AMBIENT = 0;
    private static final int OP_BIOME_BASE = 1;
    private static final int OP_ENV_SAMPLER = 2;
    private static final int OP_FACE = 3;
    private static final int OP_LOCAL = 4;
    private static final int OP_RANGED2 = 5;
    private static final int OP_BIOME_CANDIDATE = 6;
    private static final String[] OP_NAMES = {
            "ambient", "biomeBase", "EnvSampler.sample", "faceContribution", "local", "localRanged(2)",
            "biomeBase candidate"
    };

    /** Keeps every accumulated result observable so the JIT cannot discard the calls. */
    private static volatile long sink;

    private TemperaturePerfGameTests() {}

    // ================================================================== GT2a

    /** GT2a: ambient and biomeBase microbench, 100k calls over a 64^3 loaded region; clear vs raining. */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = 600)
    public static void gt2a_ambientMicrobench(final GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        List<String> fails = new ArrayList<>();
        List<int[]> forced = new ArrayList<>();
        float oldRain = level.getRainLevel(1.0F);
        try {
            if (prerequisites(level, fails)) {
                int x0 = REMOTE_X;
                int z0 = REMOTE_Z;
                int y0 = level.getSeaLevel() - 32;
                forceLoad(level, x0, z0, 4, 4, forced);

                BlockPos[] pos = randomPositions(1L, x0, y0, z0, 64);
                row("GT2a region 64x64x64 at (" + x0 + ", " + y0 + ", " + z0 + "), " + POSITIONS + " positions, "
                        + CALLS + " calls, batch " + BATCH_SIZE + ", warm-up " + WARMUP_CALLS);
                row(Result.HEADER);

                level.setRainLevel(0.0F);
                Result clear = bench(level, pos, OP_AMBIENT, "clear");
                Result biome = bench(level, pos, OP_BIOME_BASE, "clear");
                Result env = bench(level, pos, OP_ENV_SAMPLER, "clear");
                // diagnostics: the facade inside one chunk column (vanilla's 4-entry chunk cache always
                // hits), and the unwired R-A(b) candidate over the same 64^3 positions
                Result biomeOne = bench(level, oneChunkPositions(3L, x0, y0, z0), OP_BIOME_BASE, "1-chunk");
                Result cand = bench(level, pos, OP_BIOME_CANDIDATE, "clear");
                level.setRainLevel(1.0F);
                Result rain = bench(level, pos, OP_AMBIENT, "raining");
                Result biomeRain = bench(level, pos, OP_BIOME_BASE, "raining");
                level.setRainLevel(0.0F);
                row(clear.line());
                row(biome.line());
                row(env.line());
                row(rain.line());
                row(biomeRain.line());
                row(biomeOne.line());
                row(cand.line());
                row(String.format("biomeBase budget (0.1-0.3 us p50, 0 B/call): facade 64^3 p50 %.1f ns %.3f B/call [%s];"
                                + " facade 1-chunk p50 %.1f ns %.3f B/call; candidate 64^3 p50 %.1f ns %.3f B/call [%s] (report only)",
                        biome.p50, biome.bytesPerCall, budget(biome), biomeOne.p50, biomeOne.bytesPerCall,
                        cand.p50, cand.bytesPerCall, budget(cand)));
                row(String.format("biomeBase / EnvironmentSampler.sample p50 ratio = %.3f  (spec: biomeBase within 10%% of the sampler's biome step)",
                        biome.p50 / env.p50));
                row(String.format("ambient raining / clear p95 ratio = %.3f", rain.p95 / clear.p95));
                row("accumulator sink=" + sink);

                // correctness only
                if (clear.nanCount != 0) fails.add("ambient (clear) returned NaN " + clear.nanCount + "x over a loaded region");
                if (rain.nanCount != 0) fails.add("ambient (raining) returned NaN " + rain.nanCount + "x over a loaded region");
                if (biome.nanCount != 0) fails.add("biomeBase returned NaN " + biome.nanCount + "x");
                for (int i = 0; i < 256; i++) {
                    float b = NmlTemperature.biomeBase(level, pos[i]);
                    float s = EnvironmentSampler.sample(level, pos[i], false, 0).biomeTemperature();
                    if (Float.floatToRawIntBits(b) != Float.floatToRawIntBits(s)) {
                        fails.add("biomeBase != EnvironmentSampler biome temperature at " + pos[i]);
                        break;
                    }
                }
                // the candidate must be bit-equal to the facade: every timed position, every block of
                // the region's bottom and top planes, and the build-height limits of 256 columns
                int checked = 0;
                String mismatch = null;
                for (int i = 0; i < pos.length && mismatch == null; i++, checked++) {
                    mismatch = candidateMismatch(level, pos[i]);
                }
                int[] ys = {y0, y0 + 63, level.getMinBuildHeight(), level.getMaxBuildHeight() - 1};
                for (int k = 0; k < ys.length && mismatch == null; k++) {
                    int step = k < 2 ? 1 : 4;
                    for (int dx = 0; dx < 64 && mismatch == null; dx += step) {
                        for (int dz = 0; dz < 64 && mismatch == null; dz += step, checked++) {
                            mismatch = candidateMismatch(level, new BlockPos(x0 + dx, ys[k], z0 + dz));
                        }
                    }
                }
                row("biomeBase candidate parity: " + (mismatch == null ? "bit-equal at " + checked + " positions" : mismatch));
                if (mismatch != null) fails.add(mismatch);
            }
        } catch (Throwable t) {
            LOG.error(TAG + "GT2a threw", t);
            fails.add("exception: " + t);
        } finally {
            level.setRainLevel(oldRain);
            unforce(level, forced);
        }
        finish(helper, "GT2a", fails);
    }

    // ================================================================== GT2b and GT2b+

    /**
     * GT2b: faceContribution, local and localRanged(2) in plain terrain, in a section of rest-state
     * receivers, and in a source-dense section; allocated bytes per call.
     */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = 600)
    public static void gt2b_localMicrobench(final GameTestHelper helper) {
        runSections(helper, "GT2b", 0, new String[] {"plain", "rest-receivers", "source-dense"});
    }

    /** GT2b+: a water-dense section, an ice/snow-dense section, and a section with more than 256 states. */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = 600)
    public static void gt2bplus_localMicrobench(final GameTestHelper helper) {
        runSections(helper, "GT2b+", 256, new String[] {"water-dense", "ice-snow-dense", "global-palette"});
    }

    private static void runSections(GameTestHelper helper, String name, int zOffset, String[] scenes) {
        ServerLevel level = helper.getLevel();
        List<String> fails = new ArrayList<>();
        List<int[]> forced = new ArrayList<>();
        List<BlockPos> filled = new ArrayList<>();
        try {
            if (prerequisites(level, fails)) {
                int baseX = REMOTE_X + 1024;
                int baseZ = REMOTE_Z + zOffset;
                int sectionY = Math.floorDiv(level.getSeaLevel(), 16) * 16;
                forceLoad(level, baseX, baseZ, scenes.length, 1, forced);

                row(name + " one 16^3 chunk section per scene, probes at section-local 3..12 (r=2 stays inside), "
                        + CALLS + " calls, batch " + BATCH_SIZE + ", warm-up " + WARMUP_CALLS);
                row(Result.HEADER);
                List<Result> results = new ArrayList<>();
                for (int s = 0; s < scenes.length; s++) {
                    int sx = baseX + s * 16;
                    filled.add(new BlockPos(sx, sectionY, baseZ));
                    fillScene(level, scenes[s], sx, sectionY, baseZ);
                    BlockPos[] pos = interiorPositions(2L + s, sx, sectionY, baseZ);
                    checkScene(level, scenes[s], sx, sectionY, baseZ, pos, fails);
                    for (int op : new int[] {OP_FACE, OP_LOCAL, OP_RANGED2}) {
                        Result r = bench(level, pos, op, scenes[s]);
                        results.add(r);
                        if (r.nanCount != 0) fails.add(scenes[s] + " " + OP_NAMES[op] + " returned NaN " + r.nanCount + "x");
                    }
                }
                for (Result r : results) row(r.line());
                row("accumulator sink=" + sink);
                row("target: 0 bytes/call for STATIC paths (plain, rest-receivers, water, ice/snow); source-dense and global-palette are reported");
            }
        } catch (Throwable t) {
            LOG.error(TAG + name + " threw", t);
            fails.add("exception: " + t);
        } finally {
            clearScenes(level, filled);
            unforce(level, forced);
        }
        finish(helper, name, fails);
    }

    /** Fills the 16x16x16 section whose min corner is (x, y, z) for one scene. */
    private static void fillScene(ServerLevel level, String scene, int x, int y, int z) {
        BlockState[] palette;
        switch (scene) {
            case "plain" -> palette = new BlockState[] {
                    Blocks.STONE.defaultBlockState(), Blocks.DIRT.defaultBlockState(), Blocks.GRASS_BLOCK.defaultBlockState(),
                    Blocks.SAND.defaultBlockState(), Blocks.GRAVEL.defaultBlockState(), Blocks.AIR.defaultBlockState()};
            case "rest-receivers" -> palette = new BlockState[] {
                    ThermalTestContent.receiverState(Direction.Axis.X, 0), ThermalTestContent.receiverState(Direction.Axis.Y, 0),
                    ThermalTestContent.receiverState(Direction.Axis.Z, 0)};
            case "source-dense" -> palette = new BlockState[] {
                    Blocks.STONE.defaultBlockState(), Blocks.AIR.defaultBlockState(), Blocks.LAVA.defaultBlockState(),
                    Blocks.FIRE.defaultBlockState(), Blocks.MAGMA_BLOCK.defaultBlockState(), Blocks.DIRT.defaultBlockState()};
            case "water-dense" -> palette = new BlockState[] {
                    Blocks.WATER.defaultBlockState(), Blocks.WATER.defaultBlockState(), Blocks.WATER.defaultBlockState(),
                    Blocks.KELP_PLANT.defaultBlockState(), Blocks.SEAGRASS.defaultBlockState(), Blocks.SAND.defaultBlockState(),
                    Blocks.OAK_SLAB.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true),
                    Blocks.OAK_STAIRS.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true)};
            case "ice-snow-dense" -> palette = new BlockState[] {
                    Blocks.ICE.defaultBlockState(), Blocks.PACKED_ICE.defaultBlockState(), Blocks.BLUE_ICE.defaultBlockState(),
                    Blocks.SNOW_BLOCK.defaultBlockState(), Blocks.SNOW.defaultBlockState(), Blocks.POWDER_SNOW.defaultBlockState(),
                    Blocks.STONE.defaultBlockState()};
            case "global-palette" -> palette = distinctStates(4096);
            default -> throw new IllegalArgumentException(scene);
        }
        boolean dense = scene.equals("source-dense");
        boolean distinct = scene.equals("global-palette");
        SplittableRandom rnd = new SplittableRandom(0x5eedL + scene.hashCode());
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        int n = 0;
        for (int dy = 0; dy < 16; dy++) {
            for (int dz = 0; dz < 16; dz++) {
                for (int dx = 0; dx < 16; dx++) {
                    BlockState st;
                    if (distinct) {
                        st = palette[n % palette.length];
                    } else if (dense) {
                        // about one cell in four is a source (lava, fire or magma); the rest is stone, air or dirt
                        int r = rnd.nextInt(8);
                        st = r < 2 ? palette[2 + rnd.nextInt(3)] : palette[rnd.nextInt(2) == 0 ? 0 : (r < 5 ? 1 : 5)];
                    } else {
                        st = palette[rnd.nextInt(palette.length)];
                    }
                    n++;
                    m.set(x + dx, y + dy, z + dz);
                    // 2 = send to clients, 16 = no neighbour reactions and no shape updates
                    level.setBlock(m, st, 2 | 16);
                }
            }
        }
        if (distinct) {
            // one known lava cell so the section's values can be checked as correct, not just finite
            level.setBlock(new BlockPos(x + 8, y + 8, z + 8), Blocks.LAVA.defaultBlockState(), 2 | 16);
        }
    }

    /** Up to {@code limit} safe-to-place block states (no air, block entity or fluid) in registry order. */
    private static BlockState[] distinctStates(int limit) {
        List<BlockState> out = new ArrayList<>();
        for (BlockState st : Block.BLOCK_STATE_REGISTRY) {
            if (out.size() >= limit) break;
            if (st.isAir() || st.hasBlockEntity() || !st.getFluidState().isEmpty()) continue;
            if (ThermalTestContent.isRegistered() && st.getBlock() == ThermalTestContent.receiverBlock()) continue;
            out.add(st);
        }
        return out.toArray(new BlockState[0]);
    }

    /** Correctness checks of one scene before it is timed. */
    private static void checkScene(ServerLevel level, String scene, int x, int y, int z, BlockPos[] pos, List<String> fails) {
        if (scene.equals("plain") || scene.equals("rest-receivers")) {
            // no source in the section: every read is exactly 0 (rest-state receivers are not in the table)
            for (int i = 0; i < 512; i++) {
                BlockPos p = pos[i];
                float l = NmlTemperature.local(level, p);
                float r = NmlTemperature.localRanged(level, p, 2);
                if (l != 0.0F || r != 0.0F) {
                    fails.add(scene + ": expected local == 0 and localRanged(2) == 0 at " + p + ", got " + l + " / " + r);
                    break;
                }
            }
        } else if (scene.equals("global-palette")) {
            BlockPos above = new BlockPos(x + 8, y + 9, z + 8);
            float face = NmlTemperature.faceContribution(level, above, Direction.DOWN);
            float ranged = NmlTemperature.localRanged(level, above, 2);
            if (!(face > 0.0F)) fails.add("global-palette: faceContribution(DOWN) above the lava cell should be > 0, got " + face);
            if (!(ranged > 0.0F)) fails.add("global-palette: localRanged(2) above the lava cell should be > 0, got " + ranged);
        }
        // E-5: when LOCAL is available the shortcut equals the value; localRanged(0) is exactly local
        for (int i = 0; i < 256; i++) {
            BlockPos p = pos[i];
            Direction f = FACES[i % 6];
            ThermalSource src = NmlTemperature.faceSource(level, p, f);
            float expected = src == null ? 0.0F : src.strength();
            float got = NmlTemperature.faceContribution(level, p, f);
            if (got != expected) {
                fails.add(scene + ": faceContribution != faceSource strength at " + p + " " + f + " (" + got + " vs " + expected + ")");
                break;
            }
            if (NmlTemperature.localRanged(level, p, 0) != NmlTemperature.local(level, p)) {
                fails.add(scene + ": localRanged(0) != local at " + p);
                break;
            }
        }
    }

    private static void clearScenes(ServerLevel level, List<BlockPos> filled) {
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        BlockState air = Blocks.AIR.defaultBlockState();
        for (BlockPos o : filled) {
            for (int dy = 0; dy < 16; dy++) {
                for (int dz = 0; dz < 16; dz++) {
                    for (int dx = 0; dx < 16; dx++) {
                        m.set(o.getX() + dx, o.getY() + dy, o.getZ() + dz);
                        level.setBlock(m, air, 2 | 16);
                    }
                }
            }
        }
    }

    // ================================================================== GT15

    /**
     * GT15: 200 blazes and magma cubes in a force-loaded area, the receiver block registered but none
     * placed nearby. Every probe must be pre-rejected (zero probe cell reads), the per-tick loop visits
     * about N/5 members, and a probe allocates 0 bytes (reported).
     */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = 600)
    public static void gt15_manyEntitiesNoReceivers(final GameTestHelper helper) {
        final ServerLevel level = helper.getLevel();
        final MinecraftServer server = level.getServer();
        final List<String> fails = new ArrayList<>();
        final List<int[]> forced = new ArrayList<>();
        final List<Entity> spawned = new ArrayList<>();
        final Difficulty oldDifficulty = server.getWorldData().getDifficulty();
        final long[] start = new long[3];
        final float[] baselineTick = new float[1];

        if (!prerequisites(level, fails)) {
            finish(helper, "GT15", fails);
            return;
        }
        if (!ThermalEntityTracker.isArmed()) {
            fails.add("the contact tracker is not armed (needs temperature.entityContact.enabled, entity sources in the table, and a registered receiver block)");
            finish(helper, "GT15", fails);
            return;
        }
        final int n = 200;
        try {
            if (oldDifficulty == Difficulty.PEACEFUL) server.setDifficulty(Difficulty.NORMAL, true);
            int x0 = REMOTE_X + 4096;
            int z0 = REMOTE_Z + 4096;
            forceLoad(level, x0, z0, 4, 4, forced);
            baselineTick[0] = server.getAverageTickTime();
            start[0] = TemperatureCounters.trackerProbes;
            start[1] = TemperatureCounters.probeCellReads;
            start[2] = TemperatureCounters.ledgerRecords;
            SplittableRandom rnd = new SplittableRandom(15L);
            int y = level.getSeaLevel() + 4;
            for (int i = 0; i < n; i++) {
                Mob mob = i % 2 == 0 ? EntityType.BLAZE.create(level) : EntityType.MAGMA_CUBE.create(level);
                if (mob == null) {
                    fails.add("could not create mob " + i);
                    continue;
                }
                mob.moveTo(x0 + 2 + rnd.nextInt(60) + 0.5, y + rnd.nextInt(8), z0 + 2 + rnd.nextInt(60) + 0.5, 0.0F, 0.0F);
                mob.setNoAi(true);
                mob.setNoGravity(true);
                mob.setPersistenceRequired();
                if (level.addFreshEntity(mob)) spawned.add(mob);
            }
        } catch (Throwable t) {
            LOG.error(TAG + "GT15 setup threw", t);
            fails.add("setup exception: " + t);
        }
        final int liveTicks = 100;
        helper.runAfterDelay(liveTicks, () -> {
            try {
                if (fails.isEmpty()) measureGt15(level, server, spawned, start, baselineTick[0], liveTicks, fails);
            } catch (Throwable t) {
                LOG.error(TAG + "GT15 threw", t);
                fails.add("exception: " + t);
            } finally {
                for (Entity e : spawned) e.discard();
                server.setDifficulty(oldDifficulty, true);
                unforce(level, forced);
            }
            finish(helper, "GT15", fails);
        });
    }

    private static void measureGt15(ServerLevel level, MinecraftServer server, List<Entity> spawned, long[] start,
                                    float baselineTick, int liveTicks, List<String> fails) {
        int members = ThermalEntityTracker.memberCount(level);
        int alive = 0;
        for (Entity e : spawned) if (!e.isRemoved()) alive++;
        long probes = TemperatureCounters.trackerProbes - start[0];
        long cellReads = TemperatureCounters.probeCellReads - start[1];
        long records = TemperatureCounters.ledgerRecords - start[2];
        float loadedTick = server.getAverageTickTime();
        int interval = ThermalEntityTracker.probeInterval();
        double expected = (double) alive * liveTicks / interval;

        row("GT15 " + spawned.size() + " blazes + magma cubes spawned (NoAI, no gravity), force-loaded 64x64 area, alive=" + alive
                + ", tracker members=" + members + ", probe interval=" + interval + ", live ticks=" + liveTicks);
        row(String.format("live: trackerProbes=%d (about N*ticks/interval = %.0f), probeCellReads=%d, ledgerRecords=%d",
                probes, expected, cellReads, records));
        row(String.format("server average tick time (last 100 ticks): before spawn %.3f ms, with entities %.3f ms, delta %.3f ms"
                + " (includes the %d entities' own vanilla ticking, not only the tracker)", baselineTick, loadedTick,
                loadedTick - baselineTick, alive));

        // manual loop: the same game tick every call, so the same bucket (about N/interval members)
        Result loop = trackerLoopBench(level, 2000);
        row(Result.HEADER);
        row(loop.line());
        row(String.format("tracker loop: %.2f probes per call, %.4f bytes per probe (target 0), %.1f ns per probe, probeCellReads delta %d",
                loop.probesPerCall, loop.bytesPerProbe, loop.nsPerProbe, loop.cellReadsDelta));
        row("accumulator sink=" + sink);

        // correctness only
        if (!TemperatureCounters.COUNTERS) fails.add("counters are off, the GT15 equalities cannot be checked");
        if (cellReads != 0) fails.add("probeCellReads should be 0 (every probe pre-rejected), was " + cellReads);
        if (loop.cellReadsDelta != 0) fails.add("probeCellReads rose during the manual loop: " + loop.cellReadsDelta);
        if (members != alive) fails.add("tracker members " + members + " != alive " + alive + " (entity sources for blaze/magma_cube missing from the table?)");
        if (alive == spawned.size() && alive > 0 && members == alive) {
            if (probes <= 0) {
                fails.add("no probes ran for " + members + " members");
            } else if (probes < expected * 0.5 || probes > expected * 1.5) {
                fails.add("probes " + probes + " not within 50%..150% of N*ticks/interval = " + expected);
            }
        }
    }

    /** Calls the tracker's level-tick loop repeatedly and reports per-probe cost and allocation. */
    private static Result trackerLoopBench(ServerLevel level, int calls) {
        com.sun.management.ThreadMXBean mx = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long tid = Thread.currentThread().getId();
        for (int i = 0; i < 500; i++) ThermalEntityTracker.onLevelTickEnd(level);
        long probes0 = TemperatureCounters.trackerProbes;
        long reads0 = TemperatureCounters.probeCellReads;
        long overheadA = mx.getThreadAllocatedBytes(tid);
        long overheadB = mx.getThreadAllocatedBytes(tid);
        long overhead = overheadB - overheadA;
        double[] perCall = new double[calls / 100];
        long b0 = mx.getThreadAllocatedBytes(tid);
        int bi = 0;
        long t0 = System.nanoTime();
        long tb = t0;
        for (int i = 1; i <= calls; i++) {
            ThermalEntityTracker.onLevelTickEnd(level);
            if (i % 100 == 0) {
                long now = System.nanoTime();
                perCall[bi++] = (now - tb) / 100.0;
                tb = now;
            }
        }
        long total = System.nanoTime() - t0;
        long b1 = mx.getThreadAllocatedBytes(tid);
        long bytes = Math.max(0L, b1 - b0 - overhead);
        long probes = TemperatureCounters.trackerProbes - probes0;
        Result r = Result.of("tracker.onLevelTickEnd", "manual", perCall, calls, bytes, 0, 0L);
        r.probesPerCall = probes / (double) calls;
        r.bytesPerProbe = probes == 0 ? 0.0 : bytes / (double) probes;
        r.nsPerProbe = probes == 0 ? 0.0 : total / (double) probes;
        r.cellReadsDelta = TemperatureCounters.probeCellReads - reads0;
        return r;
    }

    // ================================================================== harness

    /** Result of one bench: nanoseconds per call at p50/p95/p99 over batches, bytes per call, NaN count. */
    private static final class Result {
        static final String HEADER = TAG + String.format("%-24s %-15s %9s %9s %9s %9s %12s %6s",
                "call", "setting", "p50 ns", "p95 ns", "p99 ns", "mean ns", "bytes/call", "NaN");
        final String call;
        final String setting;
        double p50;
        double p95;
        double p99;
        double mean;
        double bytesPerCall;
        int nanCount;
        double probesPerCall;
        double bytesPerProbe;
        double nsPerProbe;
        long cellReadsDelta;

        Result(String call, String setting) {
            this.call = call;
            this.setting = setting;
        }

        static Result of(String call, String setting, double[] batchNs, int calls, long bytes, int nan, long acc) {
            Result r = new Result(call, setting);
            double[] sorted = Arrays.copyOf(batchNs, batchNs.length);
            Arrays.sort(sorted);
            r.p50 = pct(sorted, 0.50);
            r.p95 = pct(sorted, 0.95);
            r.p99 = pct(sorted, 0.99);
            double sum = 0;
            for (double d : batchNs) sum += d;
            r.mean = batchNs.length == 0 ? 0 : sum / batchNs.length;
            r.bytesPerCall = bytes / (double) calls;
            r.nanCount = nan;
            sink ^= acc;
            return r;
        }

        String line() {
            return TAG + String.format("%-24s %-15s %9.1f %9.1f %9.1f %9.1f %12.3f %6d", call, setting, p50, p95, p99, mean, bytesPerCall, nanCount);
        }

        private static double pct(double[] sorted, double p) {
            if (sorted.length == 0) return 0;
            int idx = (int) Math.ceil(p * sorted.length) - 1;
            return sorted[Math.max(0, Math.min(sorted.length - 1, idx))];
        }
    }

    /** One warmed, batched, allocation-measured microbench of a single facade call. */
    private static Result bench(ServerLevel level, BlockPos[] pos, int op, String setting) {
        com.sun.management.ThreadMXBean mx = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long tid = Thread.currentThread().getId();
        long acc = 0;
        int nan = 0;
        int mask = pos.length - 1;

        // warm-up (separate from the measured phase; its result still goes into the accumulator)
        for (int i = 0; i < WARMUP_CALLS; i++) {
            acc = acc * 31 + Float.floatToRawIntBits(call(level, pos[i & mask], op, i));
        }

        long overheadA = mx.getThreadAllocatedBytes(tid);
        long overheadB = mx.getThreadAllocatedBytes(tid);
        long overhead = overheadB - overheadA;

        double[] perCall = new double[CALLS / BATCH_SIZE];
        int bi = 0;
        long b0 = mx.getThreadAllocatedBytes(tid);
        long tb = System.nanoTime();
        for (int i = 1; i <= CALLS; i++) {
            float v = call(level, pos[i & mask], op, i);
            acc = acc * 31 + Float.floatToRawIntBits(v);
            if (v != v) nan++;
            if (i % BATCH_SIZE == 0) {
                long now = System.nanoTime();
                perCall[bi++] = (now - tb) / (double) BATCH_SIZE;
                tb = now;
            }
        }
        long b1 = mx.getThreadAllocatedBytes(tid);
        return Result.of(OP_NAMES[op], setting, perCall, CALLS, Math.max(0L, b1 - b0 - overhead), nan, acc);
    }

    /** The measured call, selected without a lambda so the harness itself allocates nothing. */
    private static float call(ServerLevel level, BlockPos p, int op, int i) {
        switch (op) {
            case OP_AMBIENT:
                return NmlTemperature.ambient(level, p);
            case OP_BIOME_BASE:
                return NmlTemperature.biomeBase(level, p);
            case OP_ENV_SAMPLER:
                return EnvironmentSampler.sample(level, p, false, 0).biomeTemperature();
            case OP_FACE:
                return NmlTemperature.faceContribution(level, p, FACES[i % 6]);
            case OP_LOCAL:
                return NmlTemperature.local(level, p);
            case OP_BIOME_CANDIDATE:
                return NativeAmbientProvider.biomeBaseCandidate(level, p);
            default:
                return NmlTemperature.localRanged(level, p, 2);
        }
    }

    /** Null when the unwired candidate equals the facade's biomeBase bit for bit at {@code p}, else a message. */
    private static String candidateMismatch(ServerLevel level, BlockPos p) {
        float a = NmlTemperature.biomeBase(level, p);
        float b = NativeAmbientProvider.biomeBaseCandidate(level, p);
        return Float.floatToRawIntBits(a) == Float.floatToRawIntBits(b) ? null
                : "biomeBase candidate != facade biomeBase at " + p + " (" + b + " vs " + a + ")";
    }

    private static String budget(Result r) {
        return r.p50 >= 100.0 && r.p50 <= 300.0 && r.bytesPerCall == 0.0 ? "PASS"
                : r.p50 < 100.0 && r.bytesPerCall == 0.0 ? "PASS (below band)" : "FAIL";
    }

    /**
     * Positions inside one chunk column, at chunk-local x and z 2..13 so the fuzzed 8-corner lookup
     * never leaves the column (every {@code getChunk} hits vanilla's 4-entry cache).
     */
    private static BlockPos[] oneChunkPositions(long seed, int x0, int y0, int z0) {
        SplittableRandom rnd = new SplittableRandom(seed);
        BlockPos[] out = new BlockPos[POSITIONS];
        for (int i = 0; i < out.length; i++) {
            out[i] = new BlockPos(x0 + 2 + rnd.nextInt(12), y0 + rnd.nextInt(64), z0 + 2 + rnd.nextInt(12));
        }
        return out;
    }

    private static BlockPos[] randomPositions(long seed, int x0, int y0, int z0, int size) {
        SplittableRandom rnd = new SplittableRandom(seed);
        BlockPos[] out = new BlockPos[POSITIONS];
        for (int i = 0; i < out.length; i++) {
            out[i] = new BlockPos(x0 + rnd.nextInt(size), y0 + rnd.nextInt(size), z0 + rnd.nextInt(size));
        }
        return out;
    }

    /** Positions at section-local 3..12 (1000 distinct cells, cycled to 4096). */
    private static BlockPos[] interiorPositions(long seed, int x, int y, int z) {
        SplittableRandom rnd = new SplittableRandom(seed);
        BlockPos[] out = new BlockPos[POSITIONS];
        for (int i = 0; i < out.length; i++) {
            out[i] = new BlockPos(x + 3 + rnd.nextInt(10), y + 3 + rnd.nextInt(10), z + 3 + rnd.nextInt(10));
        }
        return out;
    }

    private static void forceLoad(ServerLevel level, int x, int z, int chunksX, int chunksZ, List<int[]> forced) {
        int cx0 = x >> 4;
        int cz0 = z >> 4;
        for (int dx = 0; dx < chunksX; dx++) {
            for (int dz = 0; dz < chunksZ; dz++) {
                level.setChunkForced(cx0 + dx, cz0 + dz, true);
                forced.add(new int[] {cx0 + dx, cz0 + dz});
                level.getChunk(cx0 + dx, cz0 + dz); // loads (and generates) synchronously
            }
        }
    }

    private static void unforce(ServerLevel level, List<int[]> forced) {
        for (int[] c : forced) level.setChunkForced(c[0], c[1], false);
    }

    /** Shared preconditions: test content registered, LOCAL channel available. */
    private static boolean prerequisites(ServerLevel level, List<String> fails) {
        if (!ThermalTestContent.isRegistered()) {
            fails.add("ThermalTestContent is not registered (lane L7b); the receiver block is needed");
            return false;
        }
        if (!NmlTemperature.isAvailable(level, TemperatureChannel.LOCAL)) {
            fails.add("LOCAL channel is not available (temperature disabled or no table built)");
            return false;
        }
        return true;
    }

    private static void row(String s) {
        LOG.info(s.startsWith(TAG) ? s : TAG + s);
    }

    private static void finish(GameTestHelper helper, String name, List<String> fails) {
        if (fails.isEmpty()) {
            LOG.info(TAG + name + " ok");
            helper.succeed();
        } else {
            for (String f : fails) LOG.error(TAG + name + " FAILED check: " + f);
            helper.fail(name + ": " + String.join("; ", fails));
        }
    }
}
