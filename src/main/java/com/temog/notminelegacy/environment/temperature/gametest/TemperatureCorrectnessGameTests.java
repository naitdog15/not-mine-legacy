package com.temog.notminelegacy.environment.temperature.gametest;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.temog.notminelegacy.NotMineLegacy;
import com.temog.notminelegacy.environment.EnvironmentSampler;
import com.temog.notminelegacy.environment.temperature.NmlTemperature;
import com.temog.notminelegacy.environment.temperature.TemperatureChannel;
import com.temog.notminelegacy.environment.temperature.ThermalSource;
import com.temog.notminelegacy.environment.temperature.internal.ClimateTables;
import com.temog.notminelegacy.environment.temperature.internal.FluidTypeFallbackContributor;
import com.temog.notminelegacy.environment.temperature.internal.LocalField;
import com.temog.notminelegacy.environment.temperature.internal.TemperatureCounters;
import com.temog.notminelegacy.environment.temperature.internal.TemperatureDiagnostics;
import com.temog.notminelegacy.environment.temperature.internal.ThermalParseResult;
import com.temog.notminelegacy.environment.temperature.internal.ThermalRegistry;
import com.temog.notminelegacy.environment.temperature.internal.ThermalReloadListener;
import com.temog.notminelegacy.environment.temperature.internal.ThermalSnapshot;
import com.temog.notminelegacy.environment.temperature.internal.ThermalTableBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.Fluids;
import net.minecraftforge.event.TagsUpdatedEvent;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Not API. NML temperature correctness gametests (lane L7a): GT3, GT4, GT7, GT8, GT9t, GT10, GT11,
 * GT11b, GT12, GT12b (own, ranged, face, as corrected by errata E-3), GT14. The ids and pass
 * criteria are ARCHITECTURE v2.1 section 7.3 plus RECONCILIATION-WF2 section 3.
 *
 * <p>Inert unless gametests are enabled for {@code notminelegacy}: Forge only collects holder
 * classes for enabled namespaces, and the shared {@code notminelegacy:empty} template is only
 * registered then ({@link NmlGameTestTemplates}). Every test uses that 1x1x1 template as an anchor;
 * the arena around it is open world, so each test clears its own box first.
 *
 * <p>Dependencies: these tests need the L2 (ambient), L3 (table), L4 (local field) and L7b
 * (test content) bodies to pass. A missing precondition fails with a message that names it.
 */
@GameTestHolder(NotMineLegacy.MODID)
@PrefixGameTestTemplate(false)
public final class TemperatureCorrectnessGameTests {

    private static final String BATCH = "nml_temp_correctness";
    private static final String BATCH_RELOAD = "nml_temp_reload";
    private static final float EPS = 1.0e-4F;

    private TemperatureCorrectnessGameTests() {}

    // ======================================================================================================
    // infrastructure
    // ======================================================================================================

    /** Collects failures so one run reports every broken assertion. */
    private static final class Check {
        final List<String> failures = new ArrayList<>();

        void that(boolean ok, String message) {
            if (!ok) failures.add(message);
        }

        void eq(float actual, float expected, String what) {
            boolean ok = Float.isNaN(actual) || Float.isNaN(expected)
                    ? Float.isNaN(actual) && Float.isNaN(expected)
                    : Math.abs(actual - expected) <= EPS;
            if (!ok) failures.add(what + ": expected " + expected + " but was " + actual);
        }

        void zero(float actual, String what) {
            eq(actual, 0.0F, what);
        }
    }

    private static void run(GameTestHelper helper, String name, Consumer<Check> body) {
        Check c = new Check();
        try {
            body.accept(c);
        } catch (Throwable t) {
            c.failures.add("threw " + t);
        }
        if (c.failures.isEmpty()) {
            helper.succeed();
        } else {
            helper.fail(name + ": " + String.join("; ", c.failures));
        }
    }

    private static BlockPos abs(GameTestHelper h, int x, int y, int z) {
        return h.absolutePos(new BlockPos(x, y, z));
    }

    /** Sets air over a box (relative coordinates), without neighbour updates. */
    private static void clear(GameTestHelper h, int x0, int y0, int z0, int x1, int y1, int z1) {
        ServerLevel level = h.getLevel();
        for (BlockPos p : BlockPos.betweenClosed(abs(h, x0, y0, z0), abs(h, x1, y1, z1))) {
            level.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
        }
    }

    private static void clearArena(GameTestHelper h) {
        clear(h, -5, 1, -5, 5, 18, 5);
    }

    /**
     * A cell high in the test's own column. GameTestServer reuses the run directory's existing world
     * ({@code run/world}, normal terrain in NML's dev run), so the test origin at y -60 is usually deep
     * underground. Sky-dependent checks (exposure, diurnal, weather, depth) build their cells up here,
     * where nothing generated sits above them.
     */
    private static BlockPos sky(GameTestHelper h, int x, int y, int z) {
        BlockPos column = h.absolutePos(new BlockPos(x, 0, z));
        return new BlockPos(column.getX(), h.getLevel().getMaxBuildHeight() - 40 + y, column.getZ());
    }

    /** True when nothing motion-blocking sits at or above {@code p} in its column. */
    private static boolean openAbove(ServerLevel level, BlockPos p) {
        return level.getHeight(Heightmap.Types.MOTION_BLOCKING, p.getX(), p.getZ()) <= p.getY();
    }

    private static void put(ServerLevel level, BlockPos pos, BlockState state) {
        level.setBlock(pos, state, Block.UPDATE_CLIENTS);
    }

    private static void air(ServerLevel level, BlockPos pos) {
        level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
    }

    /** The published snapshot, or a failure line when the table is not built yet. */
    private static ThermalSnapshot snapshot(Check c) {
        ThermalSnapshot s = ThermalRegistry.current();
        c.that(s != null, "precondition: no thermal snapshot is published (lane L3 body missing?)");
        return s;
    }

    private static void requireTestContent(Check c) {
        c.that(ThermalTestContent.isRegistered(),
                "precondition: ThermalTestContent is not registered (lane L7b body missing, or NML gametests not enabled)");
    }

    /** Polls once per tick until {@code cond} holds, then runs {@code next}; fails on timeout or a throw. */
    private static void waitFor(GameTestHelper h, BooleanSupplier cond, int ticksLeft, String what, Runnable next) {
        if (cond.getAsBoolean()) {
            try {
                next.run();
            } catch (Throwable t) {
                h.fail("threw " + t);
            }
            return;
        }
        if (ticksLeft <= 0) {
            h.fail("timed out waiting for " + what);
            return;
        }
        h.runAfterDelay(1, () -> waitFor(h, cond, ticksLeft - 1, what, next));
    }

    /** Runs a vanilla {@code fillbiome} over a box of absolute positions. */
    private static boolean fillBiome(ServerLevel level, BlockPos a, BlockPos b, String biomeId) {
        MinecraftServer server = level.getServer();
        CommandSourceStack source = server.createCommandSourceStack().withLevel(level).withSuppressedOutput();
        String cmd = "fillbiome " + a.getX() + " " + a.getY() + " " + a.getZ() + " "
                + b.getX() + " " + b.getY() + " " + b.getZ() + " " + biomeId;
        return server.getCommands().performPrefixedCommand(source, cmd) > 0;
    }

    private static boolean noiseBiomeIs(ServerLevel level, BlockPos pos, ResourceKey<net.minecraft.world.level.biome.Biome> key) {
        return level.getNoiseBiome(pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2).is(key);
    }

    /** Vanilla weather and clock, restored by {@link #restoreWorld}. */
    private record WorldState(long dayTime, boolean raining, boolean thundering) {}

    private static WorldState saveWorld(ServerLevel level) {
        return new WorldState(level.getDayTime(), level.isRaining(), level.isThundering());
    }

    private static void restoreWorld(ServerLevel level, WorldState s) {
        level.setDayTime(s.dayTime());
        level.setWeatherParameters(s.raining() ? 0 : 6000, s.raining() ? 6000 : 0, s.raining(), s.thundering());
        level.setRainLevel(s.raining() ? 1.0F : 0.0F);
        level.setThunderLevel(s.thundering() ? 1.0F : 0.0F);
    }

    private static void setClear(ServerLevel level) {
        level.setWeatherParameters(6000, 0, false, false);
        level.setRainLevel(0.0F);
        level.setThunderLevel(0.0F);
    }

    private static void setStorm(ServerLevel level) {
        level.setWeatherParameters(0, 6000, true, true);
        level.setRainLevel(1.0F);
        level.setThunderLevel(1.0F);
    }

    // ======================================================================================================
    // GT3 source correctness
    // ======================================================================================================

    /** GT3 (band function): tested directly, no test fluid registered. */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = 100)
    public static void gt3_kelvin_band(final GameTestHelper helper) {
        run(helper, "GT3 band", c -> {
            // kelvin, expected strength (0 = none)
            int[] kelvin = {0, 273, 274, 499, 500, 999, 1000, 300};
            float[] strength = {-0.5F, -0.5F, 0.0F, 0.0F, 1.0F, 1.0F, 2.5F, 0.0F};
            for (int i = 0; i < kelvin.length; i++) {
                ThermalSource s = FluidTypeFallbackContributor.band(kelvin[i]);
                String what = "band(" + kelvin[i] + " K)";
                if (strength[i] == 0.0F) {
                    c.that(s == null, what + " should be none but was " + s);
                } else if (s == null) {
                    c.that(false, what + " should be " + strength[i] + " but was none");
                } else {
                    c.eq(s.strength(), strength[i], what + " strength");
                    c.that(s.range() == 0, what + " should be contact-only (range 0) but range was " + s.range());
                }
            }
            c.that(FluidTypeFallbackContributor.band(1000) == FluidTypeFallbackContributor.band(1300),
                    "band() should return one shared instance per band");
        });
    }

    /** One GT3 world cell: a state, its expected strength (0 = none) and range. */
    private record Cell(String name, BlockState state, float strength, int range) {}

    /** GT3 (world cells): table values and the facade's own-cell read for every case in the brief. */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = 200)
    public static void gt3_world_cells(final GameTestHelper helper) {
        run(helper, "GT3 cells", c -> {
            ThermalSnapshot snap = snapshot(c);
            if (snap == null) return;
            ServerLevel level = helper.getLevel();
            clearArena(helper);
            BlockPos cell = abs(helper, 0, 8, 0);
            c.that(NmlTemperature.isAvailable(level, TemperatureChannel.LOCAL), "LOCAL channel should be available");

            List<Cell> cells = new ArrayList<>();
            cells.add(new Cell("fire", Blocks.FIRE.defaultBlockState(), 2.5F, 1));
            cells.add(new Cell("soul fire", Blocks.SOUL_FIRE.defaultBlockState(), 2.5F, 1));
            cells.add(new Cell("magma", Blocks.MAGMA_BLOCK.defaultBlockState(), 1.5F, 0));
            cells.add(new Cell("lit campfire", Blocks.CAMPFIRE.defaultBlockState().setValue(BlockStateProperties.LIT, true), 1.5F, 1));
            cells.add(new Cell("lit soul campfire", Blocks.SOUL_CAMPFIRE.defaultBlockState().setValue(BlockStateProperties.LIT, true), 1.2F, 1));
            cells.add(new Cell("unlit campfire", Blocks.CAMPFIRE.defaultBlockState().setValue(BlockStateProperties.LIT, false), 0.0F, 0));
            cells.add(new Cell("unlit soul campfire", Blocks.SOUL_CAMPFIRE.defaultBlockState().setValue(BlockStateProperties.LIT, false), 0.0F, 0));
            cells.add(new Cell("ice", Blocks.ICE.defaultBlockState(), -0.8F, 0));
            cells.add(new Cell("packed ice", Blocks.PACKED_ICE.defaultBlockState(), -1.2F, 0));
            cells.add(new Cell("blue ice", Blocks.BLUE_ICE.defaultBlockState(), -1.6F, 0));
            cells.add(new Cell("snow block", Blocks.SNOW_BLOCK.defaultBlockState(), -0.5F, 0));
            cells.add(new Cell("powder snow", Blocks.POWDER_SNOW.defaultBlockState(), -0.5F, 0));
            cells.add(new Cell("water still", Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 0), -0.4F, 0));
            cells.add(new Cell("water flowing 3", Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 3), -0.4F, 0));
            cells.add(new Cell("water falling", Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 8), -0.4F, 0));
            cells.add(new Cell("air", Blocks.AIR.defaultBlockState(), 0.0F, 0));

            for (Cell k : cells) {
                air(level, cell);
                // BaseFireBlock.onPlace removes fire that cannot survive, so fire needs its base below
                // (neither base block is a thermal source, so the own-cell read is unaffected).
                if (k.state().is(Blocks.FIRE)) {
                    put(level, cell.below(), Blocks.NETHERRACK.defaultBlockState());
                } else if (k.state().is(Blocks.SOUL_FIRE)) {
                    put(level, cell.below(), Blocks.SOUL_SOIL.defaultBlockState());
                } else {
                    air(level, cell.below());
                }
                put(level, cell, k.state());
                c.that(level.getBlockState(cell).is(k.state().getBlock()), k.name() + ": precondition: the state did not stay placed");
                ThermalSource s = ThermalRegistry.forState(k.state());
                if (k.strength() == 0.0F) {
                    c.that(s == null, k.name() + ": table should hold no source but held " + s);
                } else if (s == null) {
                    c.that(false, k.name() + ": table holds no source, expected " + k.strength());
                } else {
                    c.eq(s.strength(), k.strength(), k.name() + " table strength");
                    c.that(s.range() == k.range(), k.name() + ": range expected " + k.range() + " but was " + s.range());
                }
                c.eq(NmlTemperature.local(level, cell), k.strength(), k.name() + " own-cell local()");
            }

            air(level, cell.below());

            // lava: every level 0..15 (0 = source, 1..7 flowing, 8..15 falling)
            float previousFlowing = Float.MAX_VALUE;
            float still = Float.NaN;
            for (int lvl = 0; lvl <= 15; lvl++) {
                BlockState lava = Blocks.LAVA.defaultBlockState().setValue(LiquidBlock.LEVEL, lvl);
                air(level, cell);
                put(level, cell, lava);
                ThermalSource s = ThermalRegistry.forState(lava);
                if (s == null) {
                    c.that(false, "lava level " + lvl + ": table holds no source");
                    continue;
                }
                float v = s.strength();
                c.that(v > 0.0F && v <= 3.0F + EPS, "lava level " + lvl + ": strength should be in (0, 3.0] but was " + v);
                c.that(s.range() == 2, "lava level " + lvl + ": range expected 2 but was " + s.range());
                c.eq(NmlTemperature.local(level, cell), v, "lava level " + lvl + " own-cell local()");
                if (lvl == 0) {
                    still = v;
                    c.eq(v, 3.0F, "still lava strength");
                } else if (lvl <= 7) {
                    c.that(v <= previousFlowing + EPS, "flowing lava should not strengthen as the level rises (level " + lvl + ": " + v + " after " + previousFlowing + ")");
                    previousFlowing = v;
                } else {
                    c.that(v <= still + EPS, "falling lava level " + lvl + " exceeds still lava");
                }
            }
            air(level, cell);

            // fluid maps
            c.that(snap.forFluid(Fluids.LAVA) != null && snap.forFluid(Fluids.FLOWING_LAVA) != null, "lava and flowing lava should both have a fluid entry");
            ThermalSource waterSrc = snap.forFluid(Fluids.WATER);
            c.that(waterSrc != null && Math.abs(waterSrc.strength() + 0.4F) <= EPS, "water fluid entry expected -0.4 but was " + waterSrc);
            ThermalSource flowingWater = snap.forFluid(Fluids.FLOWING_WATER);
            c.that(flowingWater != null && Math.abs(flowingWater.strength() + 0.4F) <= EPS, "flowing water fluid entry expected -0.4 but was " + flowingWater);

            // waterlogged: a lit campfire that is also waterlogged (magma is not waterloggable). The block
            // entry wins, so the cell counts once: +1.5, not 1.5 + -0.4.
            BlockState wet = Blocks.CAMPFIRE.defaultBlockState()
                    .setValue(BlockStateProperties.LIT, true)
                    .setValue(BlockStateProperties.WATERLOGGED, true);
            c.that(!wet.getFluidState().isEmpty(), "precondition: the waterlogged campfire state should carry a water fluid");
            put(level, cell, wet);
            ThermalSource wetSrc = ThermalRegistry.forState(wet);
            c.that(wetSrc != null && Math.abs(wetSrc.strength() - 1.5F) <= EPS, "waterlogged lit campfire should resolve to the block entry (+1.5) but was " + wetSrc);
            c.eq(NmlTemperature.local(level, cell), 1.5F, "waterlogged lit campfire counted once, own-cell local()");
            air(level, cell);

            // the empty fluid gives none
            c.that(ThermalRegistry.forFluid(Fluids.EMPTY) == null, "the empty fluid should have no source");
            c.that(ThermalRegistry.forState(Blocks.AIR.defaultBlockState()) == null, "air should have no source");
        });
    }

    // ======================================================================================================
    // GT4 reload semantics
    // ======================================================================================================

    /** GT4 (reload x2): {@code generation} rises by exactly 2; builds ran on the server thread. */
    @GameTest(template = "empty", batch = BATCH_RELOAD, timeoutTicks = 1800)
    public static void gt4_reload_twice(final GameTestHelper helper) {
        if (ThermalRegistry.current() == null) {
            helper.fail("GT4 reload: precondition: no thermal snapshot is published (lane L3 body missing?)");
            return;
        }
        MinecraftServer server = helper.getLevel().getServer();
        long g0 = ThermalRegistry.generation();
        CompletableFuture<Void> first = server.reloadResources(server.getPackRepository().getSelectedIds());
        waitFor(helper, first::isDone, 800, "first reload", () -> {
            // A reload clears the structure template cache, including the in-memory empty template.
            NmlGameTestTemplates.install(server);
            if (first.isCompletedExceptionally()) {
                helper.fail("first reload completed exceptionally");
                return;
            }
            CompletableFuture<Void> second = server.reloadResources(server.getPackRepository().getSelectedIds());
            waitFor(helper, second::isDone, 800, "second reload", () -> {
                NmlGameTestTemplates.install(server);
                run(helper, "GT4 reload", c -> {
                    c.that(!second.isCompletedExceptionally(), "second reload completed exceptionally");
                    c.that(ThermalRegistry.generation() == g0 + 2,
                            "generation should rise by exactly 2 over two reloads (was " + g0 + ", now " + ThermalRegistry.generation() + ")");
                    c.that(ThermalRegistry.lastBuildTrigger() == ThermalRegistry.BuildTrigger.RELOAD,
                            "last build trigger should be RELOAD but was " + ThermalRegistry.lastBuildTrigger());
                    c.that(ThermalRegistry.allBuildsOnServerThread(), "every build should have run on the server thread");
                    c.that(ThermalRegistry.current() != null, "a snapshot should be published after the reloads");
                });
            });
        });
    }

    /**
     * GT4 (rest): the first build of the session came from ServerAboutToStart; a client-cause tags
     * event leaves the generation unchanged; a strength-0 entry removes lava (both variants), checked
     * on an unpublished build.
     */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = 200)
    public static void gt4_removal_client_cause_and_triggers(final GameTestHelper helper) {
        run(helper, "GT4 rest", c -> {
            ThermalSnapshot live = snapshot(c);
            if (live == null) return;
            ServerLevel level = helper.getLevel();
            MinecraftServer server = level.getServer();

            c.that(ThermalRegistry.firstBuildTrigger() == ThermalRegistry.BuildTrigger.SERVER_ABOUT_TO_START,
                    "first build trigger should be SERVER_ABOUT_TO_START but was " + ThermalRegistry.firstBuildTrigger());
            c.that(ThermalRegistry.allBuildsOnServerThread(), "every build should have run on the server thread");

            // client-cause event: fromClientPacket = true
            long gen = ThermalRegistry.generation();
            boolean pending = ThermalRegistry.isBuildPending();
            ThermalRegistry.onTagsUpdated(new TagsUpdatedEvent(server.registryAccess(), true, false));
            c.that(ThermalRegistry.generation() == gen,
                    "a client-cause TagsUpdatedEvent must not build (generation " + gen + " -> " + ThermalRegistry.generation() + ")");
            c.that(ThermalRegistry.isBuildPending() == pending, "a client-cause TagsUpdatedEvent must not touch buildPending");
            c.that(ThermalRegistry.current() == live, "a client-cause TagsUpdatedEvent must not replace the snapshot");

            // strength-0 removal, built but never published
            Map<ResourceLocation, JsonElement> base = Map.of(
                    new ResourceLocation(NotMineLegacy.MODID, "sources/fluids/gt4_lava_base"),
                    sourceJson("minecraft:lava", 3.0F, 2, 0, null));
            Map<ResourceLocation, JsonElement> removed = Map.of(
                    new ResourceLocation(NotMineLegacy.MODID, "sources/fluids/gt4_lava_base"),
                    sourceJson("minecraft:lava", 3.0F, 2, 0, null),
                    new ResourceLocation(NotMineLegacy.MODID, "sources/fluids/gt4_lava_remove"),
                    sourceJson("minecraft:lava", 0.0F, 0, 5, null));
            ThermalSnapshot withLava = ThermalTableBuilder.build(server, ThermalReloadListener.parse(base), List.of(), 900_001L);
            ThermalSnapshot withoutLava = ThermalTableBuilder.build(server, ThermalReloadListener.parse(removed), List.of(), 900_002L);
            c.that(withLava != null && withoutLava != null, "ThermalTableBuilder.build returned null");
            if (withLava != null && withoutLava != null) {
                c.that(withLava.forFluid(Fluids.LAVA) != null && withLava.forFluid(Fluids.FLOWING_LAVA) != null,
                        "control build should give both lava variants a source");
                c.that(withoutLava.forFluid(Fluids.LAVA) == null, "strength 0 should remove still lava");
                c.that(withoutLava.forFluid(Fluids.FLOWING_LAVA) == null, "strength 0 should remove flowing lava");
                for (int lvl : new int[] {0, 4, 8}) {
                    BlockState lava = Blocks.LAVA.defaultBlockState().setValue(LiquidBlock.LEVEL, lvl);
                    c.that(withoutLava.staticSource(lava) == null, "strength 0 should remove lava block state level " + lvl);
                }
            }
            c.that(ThermalRegistry.current() == live, "test builds must not publish");
            c.that(ThermalRegistry.generation() == gen, "test builds must not change the generation");
        });
    }

    // ======================================================================================================
    // GT7 precipitation gate
    // ======================================================================================================

    /** GT7: a desert column (no precipitation) reads the clear-weather ambient while raining and thundering. */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = 200)
    public static void gt7_desert_ignores_weather(final GameTestHelper helper) {
        run(helper, "GT7", c -> {
            if (snapshot(c) == null) return;
            ServerLevel level = helper.getLevel();
            BlockPos desert = sky(helper, -8, 4, 0);
            BlockPos plains = sky(helper, 8, 4, 0);
            c.that(openAbove(level, desert) && openAbove(level, plains), "precondition: the sky columns are not open");
            c.that(fillBiome(level, desert.offset(-6, -8, -6), desert.offset(6, 8, 6), "minecraft:desert"), "fillbiome desert failed");
            c.that(fillBiome(level, plains.offset(-6, -8, -6), plains.offset(6, 8, 6), "minecraft:plains"), "fillbiome plains failed");
            c.that(noiseBiomeIs(level, desert, Biomes.DESERT), "precondition: the desert column is not desert");
            c.that(noiseBiomeIs(level, plains, Biomes.PLAINS), "precondition: the control column is not plains");
            if (!c.failures.isEmpty()) return;

            WorldState saved = saveWorld(level);
            try {
                level.setDayTime(6000L);
                setClear(level);
                float desertClear = NmlTemperature.ambient(level, desert);
                float plainsClear = NmlTemperature.ambient(level, plains);
                setStorm(level);
                c.that(level.isRaining() && level.isThundering(), "precondition: the storm did not take hold");
                float desertStorm = NmlTemperature.ambient(level, desert);
                float plainsStorm = NmlTemperature.ambient(level, plains);

                c.that(!Float.isNaN(desertClear) && !Float.isNaN(plainsClear), "ambient should be available in both columns");
                c.that(Float.floatToRawIntBits(desertClear) == Float.floatToRawIntBits(desertStorm),
                        "desert ambient must equal its clear-weather value while raining and thundering (clear " + desertClear + ", storm " + desertStorm + ")");
                c.that(plainsStorm < plainsClear - EPS,
                        "control: plains ambient should drop in the storm (clear " + plainsClear + ", storm " + plainsStorm + "); otherwise the weather term is not engaged");
            } finally {
                restoreWorld(level, saved);
            }
        });
    }

    // ======================================================================================================
    // GT8 biomeBase parity
    // ======================================================================================================

    /** GT8: {@code biomeBase} is bit-equal to {@code EnvironmentSampler}'s biome temperature. */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = 400)
    public static void gt8_biome_base_parity(final GameTestHelper helper) {
        run(helper, "GT8", c -> {
            ServerLevel level = helper.getLevel();
            BlockPos o = abs(helper, 0, 4, 0);
            // a patchwork so borders exist: desert | snowy plains | plains along x
            fillBiome(level, o.offset(-16, -8, -8), o.offset(-5, 24, 8), "minecraft:desert");
            fillBiome(level, o.offset(-4, -8, -8), o.offset(3, 24, 8), "minecraft:snowy_plains");
            fillBiome(level, o.offset(4, -8, -8), o.offset(15, 24, 8), "minecraft:plains");

            int minY = level.getMinBuildHeight();
            int maxY = level.getMaxBuildHeight();
            int[] ys = {minY, minY + 1, o.getY() - 1, o.getY(), o.getY() + 1, maxY - 2, maxY - 1};
            int[] xs = {-17, -16, -13, -9, -6, -5, -4, -1, 0, 3, 4, 7, 11, 15, 16};
            int[] zs = {-8, -5, -4, -1, 0, 3, 4, 8};
            int checked = 0;
            int mismatches = 0;
            String first = null;
            for (int x : xs) {
                for (int z : zs) {
                    for (int y : ys) {
                        BlockPos p = new BlockPos(o.getX() + x, y, o.getZ() + z);
                        int r = compareBase(level, p);
                        if (r >= 0) checked++;
                        if (r == 1) {
                            mismatches++;
                            if (first == null) first = p.toString();
                        }
                    }
                }
            }
            int targeted = checked;
            c.that(targeted > 200, "targeted pass checked only " + targeted + " positions (chunks not loaded?)");

            RandomSource random = RandomSource.create(0x4E4D4C54L);
            for (int i = 0; i < 10_000; i++) {
                BlockPos p = new BlockPos(o.getX() - 24 + random.nextInt(48),
                        minY + random.nextInt(maxY - minY),
                        o.getZ() - 24 + random.nextInt(48));
                int r = compareBase(level, p);
                if (r >= 0) checked++;
                if (r == 1) {
                    mismatches++;
                    if (first == null) first = p.toString();
                }
            }
            c.that(checked - targeted > 1000, "random pass checked only " + (checked - targeted) + " of 10000 positions (chunks not loaded?)");
            c.that(mismatches == 0, mismatches + " of " + checked + " positions are not bit-equal (first at " + first + ")");
        });
    }

    /** -1 when the column is not loaded (skipped), 0 when equal, 1 when different. */
    private static int compareBase(ServerLevel level, BlockPos p) {
        if (!level.hasChunkAt(p)) return -1;
        float a = NmlTemperature.biomeBase(level, p);
        float b = EnvironmentSampler.sample(level, p, false, 0).biomeTemperature();
        return Float.floatToRawIntBits(a) == Float.floatToRawIntBits(b) ? 0 : 1;
    }

    // ======================================================================================================
    // GT9t off-thread
    // ======================================================================================================

    /**
     * GT9t (R-4, errata E-8): a plain worker thread queries a server level and gets NaN. The
     * integrator checks that G3's {@code latest.log} holds exactly one "off the server thread" WARN.
     */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = 200)
    public static void gt9t_worker_thread_gets_nan(final GameTestHelper helper) {
        run(helper, "GT9t", c -> {
            if (snapshot(c) == null) return;
            ServerLevel level = helper.getLevel();
            BlockPos pos = abs(helper, 0, 4, 0);
            c.that(NmlTemperature.isAvailable(level, TemperatureChannel.AMBIENT), "precondition: the server thread should see AMBIENT available");
            float[] out = {0.0F, 0.0F, 0.0F, 0.0F};
            boolean[] sampleNull = {false};
            Thread worker = new Thread(() -> {
                out[0] = NmlTemperature.ambient(level, pos);
                out[1] = NmlTemperature.local(level, pos);
                out[2] = NmlTemperature.effective(level, pos);
                out[3] = NmlTemperature.faceContribution(level, pos, Direction.UP);
                sampleNull[0] = NmlTemperature.sample(level, pos, 0) == null;
            }, "nml-gt9t-worker");
            worker.start();
            try {
                worker.join(10_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                c.that(false, "interrupted while joining the worker");
                return;
            }
            c.that(!worker.isAlive(), "worker did not finish");
            c.that(Float.isNaN(out[0]), "worker ambient should be NaN but was " + out[0]);
            c.that(Float.isNaN(out[1]), "worker local should be NaN but was " + out[1]);
            c.that(Float.isNaN(out[2]), "worker effective should be NaN but was " + out[2]);
            c.that(Float.isNaN(out[3]), "worker faceContribution should be NaN but was " + out[3]);
            c.that(sampleNull[0], "worker sample should be null");
        });
    }

    // ======================================================================================================
    // GT10 chunk safety
    // ======================================================================================================

    /** GT10: no query next to an unloaded chunk loads one; ambient is finite above build height. */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = 200)
    public static void gt10_chunk_safety(final GameTestHelper helper) {
        run(helper, "GT10", c -> {
            if (snapshot(c) == null) return;
            ServerLevel level = helper.getLevel();
            ServerChunkCache cache = level.getChunkSource();

            // find a loaded chunk with an unloaded horizontal neighbour
            ChunkPos base = new ChunkPos(helper.absolutePos(BlockPos.ZERO));
            int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
            BlockPos edge = null;
            int[] towards = null;
            search:
            for (int radius = 0; radius <= 16; radius++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    for (int dz = -radius; dz <= radius; dz++) {
                        if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) continue;
                        int cx = base.x + dx;
                        int cz = base.z + dz;
                        if (cache.getChunkNow(cx, cz) == null) continue;
                        for (int[] d : dirs) {
                            if (cache.getChunkNow(cx + d[0], cz + d[1]) != null) continue;
                            ChunkPos cp = new ChunkPos(cx, cz);
                            int x = d[0] > 0 ? cp.getMaxBlockX() : d[0] < 0 ? cp.getMinBlockX() : cp.getMinBlockX() + 8;
                            int z = d[1] > 0 ? cp.getMaxBlockZ() : d[1] < 0 ? cp.getMinBlockZ() : cp.getMinBlockZ() + 8;
                            edge = new BlockPos(x, helper.absolutePos(BlockPos.ZERO).getY() + 3, z);
                            towards = d;
                            break search;
                        }
                    }
                }
            }
            c.that(edge != null, "no loaded chunk with an unloaded neighbour within 16 chunks of the test; cannot exercise the chunk edge");

            if (edge != null) {
                int before = cache.getLoadedChunksCount();
                for (Direction face : Direction.values()) {
                    c.that(!Float.isNaN(NmlTemperature.faceContribution(level, edge, face)),
                            "faceContribution(" + face + ") at the chunk edge should be available");
                }
                c.that(!Float.isNaN(NmlTemperature.local(level, edge)), "local at the chunk edge should be available");
                c.that(!Float.isNaN(NmlTemperature.localRanged(level, edge, 4)), "localRanged(4) at the chunk edge should be available");
                NmlTemperature.effective(level, edge);
                NmlTemperature.ambient(level, edge);
                NmlTemperature.sample(level, edge, 4);
                int after = cache.getLoadedChunksCount();
                c.that(after == before, "loaded chunk count changed " + before + " -> " + after + " (edge " + edge + " towards " + towards[0] + "," + towards[1] + ")");
                c.that(cache.getChunkNow(base.x, base.z) != null, "the test chunk itself should still be loaded");
            }

            // a column nobody loaded: ambient is unavailable (NaN), nothing loads
            BlockPos far = new BlockPos(1_000_000, 64, 1_000_000);
            int beforeFar = cache.getLoadedChunksCount();
            c.that(Float.isNaN(NmlTemperature.ambient(level, far)), "ambient at an unloaded column should be NaN");
            NmlTemperature.local(level, far);
            NmlTemperature.localRanged(level, far, 4);
            NmlTemperature.faceContribution(level, far, Direction.EAST);
            c.that(cache.getLoadedChunksCount() == beforeFar, "queries at an unloaded column must not load chunks");

            // above build height, inside a loaded column
            BlockPos above = new BlockPos(helper.absolutePos(BlockPos.ZERO).getX(), level.getMaxBuildHeight() + 64, helper.absolutePos(BlockPos.ZERO).getZ());
            float amb = NmlTemperature.ambient(level, above);
            c.that(Float.isFinite(amb), "ambient above build height should be finite but was " + amb);
            float below = NmlTemperature.ambient(level, new BlockPos(above.getX(), level.getMinBuildHeight() - 64, above.getZ()));
            c.that(Float.isFinite(below), "ambient below the world should be finite but was " + below);
        });
    }

    // ======================================================================================================
    // GT11 exposure
    // ======================================================================================================

    /** GT11: a block on open ground has a day/night swing; a covered block does not. */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = 200)
    public static void gt11_exposure_off_by_one(final GameTestHelper helper) {
        run(helper, "GT11", c -> {
            if (snapshot(c) == null) return;
            ServerLevel level = helper.getLevel();
            BlockPos open = sky(helper, -2, 3, 0);
            BlockPos covered = sky(helper, 2, 3, 0);
            c.that(openAbove(level, open.below()) && openAbove(level, covered.below()), "precondition: the sky columns are not open");
            if (!c.failures.isEmpty()) return;
            try {
                put(level, open.below(), Blocks.STONE.defaultBlockState());
                put(level, covered.below(), Blocks.STONE.defaultBlockState());
                put(level, open, Blocks.STONE.defaultBlockState());
                put(level, covered, Blocks.STONE.defaultBlockState());
                put(level, covered.above(), Blocks.STONE.defaultBlockState());

                TemperatureDiagnostics dOpen = LocalField.diagnose(level, open, 0);
                TemperatureDiagnostics dCovered = LocalField.diagnose(level, covered, 0);
                c.that(dOpen != null && dOpen.exposed(), "the block on open ground should be exposed (nothing above it)");
                c.that(dCovered != null && !dCovered.exposed(), "the covered block should not be exposed");

                WorldState saved = saveWorld(level);
                try {
                    setClear(level);
                    level.setDayTime(6000L);
                    float openNoon = NmlTemperature.ambient(level, open);
                    float coveredNoon = NmlTemperature.ambient(level, covered);
                    level.setDayTime(18000L);
                    float openNight = NmlTemperature.ambient(level, open);
                    float coveredNight = NmlTemperature.ambient(level, covered);
                    c.that(Float.isFinite(openNoon) && Float.isFinite(coveredNoon), "ambient should be finite");
                    c.that(Math.abs(openNoon - openNight) > EPS,
                            "open ground should swing between day and night (6000: " + openNoon + ", 18000: " + openNight + ")");
                    c.eq(coveredNight, coveredNoon, "covered block should not swing between day and night");
                } finally {
                    restoreWorld(level, saved);
                }
            } finally {
                for (BlockPos p : new BlockPos[] {open.below(), open, covered.below(), covered, covered.above()}) {
                    air(level, p);
                }
            }
        });
    }

    // ======================================================================================================
    // GT11b diver and unknown dimension
    // ======================================================================================================

    /** GT11b: a diver under open water has depth 0 and is not exposed; an unknown dimension is neutral. */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = 200)
    public static void gt11b_diver_and_unknown_dimension(final GameTestHelper helper) {
        run(helper, "GT11b", c -> {
            ThermalSnapshot snap = snapshot(c);
            if (snap == null) return;
            ServerLevel level = helper.getLevel();
            // stone floor at sky+2, water cells sky+3..13, diver in the bottom cell: 10 water cells above
            BlockPos column = sky(helper, 0, 2, 0);
            c.that(openAbove(level, column), "precondition: the sky column is not open");
            if (!c.failures.isEmpty()) return;
            BlockPos diver = sky(helper, 0, 3, 0);
            BlockPos surface = sky(helper, 0, 13, 0);
            try {
                put(level, column, Blocks.STONE.defaultBlockState());
                for (int y = 3; y <= 13; y++) {
                    put(level, sky(helper, 0, y, 0), Blocks.WATER.defaultBlockState());
                }
                TemperatureDiagnostics dDiver = LocalField.diagnose(level, diver, 0);
                TemperatureDiagnostics dSurface = LocalField.diagnose(level, surface, 0);
                c.that(dDiver != null, "diagnose returned null at the diver");
                c.that(dSurface != null, "diagnose returned null at the surface");
                if (dDiver != null) {
                    c.that(dDiver.depth() == 0, "diver under open water should have depth 0 but was " + dDiver.depth());
                    c.that(!dDiver.exposed(), "diver under open water should not be exposed");
                    c.that(Float.isFinite(NmlTemperature.ambient(level, diver)), "diver ambient should be finite");
                }
                if (dSurface != null) {
                    c.that(dSurface.exposed(), "the top water cell should be exposed");
                }
            } finally {
                for (int y = 2; y <= 14; y++) {
                    air(level, sky(helper, 0, y, 0));
                }
            }

            // unknown dimension: the neutral climate, so ambient = biome climate + biome offset only
            ResourceKey<Level> unknown = ResourceKey.create(Registries.DIMENSION, new ResourceLocation(NotMineLegacy.MODID, "gt11b_unknown"));
            ClimateTables.DimensionClimate neutral = snap.climate().dimension(unknown);
            c.that(neutral == ClimateTables.DimensionClimate.NEUTRAL, "an unknown dimension should answer DimensionClimate.NEUTRAL but answered " + neutral);
            c.eq(neutral.offset(), 0.0F, "neutral offset");
            c.that(!neutral.altitude() && !neutral.weather() && !neutral.underground() && neutral.diurnalAmplitude() == 0.0F,
                    "neutral climate should have no altitude, weather, underground or diurnal term");

            // end to end, for any loaded level whose climate really is neutral (usually none in a vanilla test world)
            for (ServerLevel other : level.getServer().getAllLevels()) {
                if (snap.climate().dimension(other.dimension()) != ClimateTables.DimensionClimate.NEUTRAL) continue;
                BlockPos spawn = other.getSharedSpawnPos();
                if (!other.hasChunkAt(spawn)) continue;
                var biome = other.getNoiseBiome(spawn.getX() >> 2, spawn.getY() >> 2, spawn.getZ() >> 2);
                float expected = biome.value().getModifiedClimateSettings().temperature() + snap.climate().biome(biome.value()).offset();
                c.eq(NmlTemperature.nativeAmbient(other, spawn), expected, "neutral-dimension ambient in " + other.dimension().location());
            }
        });
    }

    // ======================================================================================================
    // GT12 direction semantics
    // ======================================================================================================

    /** GT12: an UP-only source (the gametest lodestone) is read only by the face looking down at it. */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = 200)
    public static void gt12_direction_semantics(final GameTestHelper helper) {
        run(helper, "GT12", c -> {
            if (snapshot(c) == null) return;
            requireTestContent(c);
            if (!c.failures.isEmpty()) return;
            ServerLevel level = helper.getLevel();
            clearArena(helper);
            BlockPos target = abs(helper, 0, 8, 0);
            BlockState lodestone = Blocks.LODESTONE.defaultBlockState();
            c.that(ThermalRegistry.forState(lodestone) != null || ThermalRegistry.isWakeState(lodestone),
                    "precondition: the lodestone contributor produced no table entry (contributor " + ThermalTestContent.LODESTONE_CONTRIBUTOR_ID + ")");

            for (Direction side : Direction.values()) {
                clear(helper, -1, 7, -1, 1, 9, 1);
                BlockPos source = target.relative(side);
                put(level, source, lodestone);
                for (Direction face : Direction.values()) {
                    float v = NmlTemperature.faceContribution(level, target, face);
                    boolean expectNonZero = side == Direction.DOWN && face == Direction.DOWN;
                    String what = "lodestone on the " + side + " side, faceContribution(" + face + ")";
                    if (expectNonZero) {
                        c.that(v != 0.0F && !Float.isNaN(v), what + " should be non-zero but was " + v);
                        ThermalSource src = NmlTemperature.faceSource(level, target, face);
                        c.that(src != null && Math.abs(src.strength() - v) <= EPS, what + ": faceSource should agree (" + src + ")");
                    } else {
                        c.zero(v, what);
                        c.that(NmlTemperature.faceSource(level, target, face) == null, what + ": faceSource should be null");
                    }
                }
                float local = NmlTemperature.local(level, target);
                if (side == Direction.DOWN) {
                    c.that(local != 0.0F, "lodestone below: local() should be non-zero");
                } else {
                    c.zero(local, "lodestone on the " + side + " side: local()");
                }
            }
            clear(helper, -1, 7, -1, 1, 9, 1);
        });
    }

    // ======================================================================================================
    // GT12b null-direction emitter (errata E-3)
    // ======================================================================================================

    /** GT12b-own: an emitter state in the target cell is invisible to {@code local()}. */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = 200)
    public static void gt12b_own(final GameTestHelper helper) {
        run(helper, "GT12b-own", c -> {
            if (snapshot(c) == null) return;
            requireTestContent(c);
            if (!c.failures.isEmpty()) return;
            ServerLevel level = helper.getLevel();
            clearArena(helper);
            BlockPos target = abs(helper, 0, 8, 0);
            put(level, target, ThermalTestContent.receiverState(Direction.Axis.X, 3));
            c.zero(NmlTemperature.local(level, target), "emitter in the target cell: local()");
            c.zero(NmlTemperature.localRanged(level, target, 2), "emitter in the target cell: localRanged(2)");
            for (Direction face : Direction.values()) {
                c.zero(NmlTemperature.faceContribution(level, target, face), "emitter in the target cell: faceContribution(" + face + ")");
            }
            air(level, target);
        });
    }

    /** GT12b-ranged: an emitter at a non-face distance of 2 contributes nothing to {@code localRanged(2)}. */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = 200)
    public static void gt12b_ranged(final GameTestHelper helper) {
        run(helper, "GT12b-ranged", c -> {
            if (snapshot(c) == null) return;
            requireTestContent(c);
            if (!c.failures.isEmpty()) return;
            ServerLevel level = helper.getLevel();
            clearArena(helper);
            BlockPos target = abs(helper, 0, 8, 0);
            for (Direction.Axis axis : Direction.Axis.values()) {
                for (Direction d : Direction.values()) {
                    air(level, target.relative(d, 2));
                }
                // distance 2 on the emitter's own axis, the best case for a leak
                BlockPos emitter = target.relative(Direction.fromAxisAndDirection(axis, Direction.AxisDirection.POSITIVE), 2);
                put(level, emitter, ThermalTestContent.receiverState(axis, 3));
                c.zero(NmlTemperature.localRanged(level, target, 2), "emitter (axis " + axis + ") at distance 2: localRanged(2)");
                c.zero(NmlTemperature.localRanged(level, target, 4), "emitter (axis " + axis + ") at distance 2: localRanged(4)");
                c.zero(NmlTemperature.local(level, target), "emitter (axis " + axis + ") at distance 2: local()");
                air(level, emitter);
            }
        });
    }

    /** GT12b-face: an emitter adjacent on its emitting axis is read in full by every face-aware read. */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = 200)
    public static void gt12b_face(final GameTestHelper helper) {
        run(helper, "GT12b-face", c -> {
            if (snapshot(c) == null) return;
            requireTestContent(c);
            if (!c.failures.isEmpty()) return;
            ServerLevel level = helper.getLevel();
            clearArena(helper);
            BlockPos target = abs(helper, 0, 8, 0);

            // emitting axis X, emitter east of the target: it emits WEST, toward the target
            BlockPos east = target.east();
            put(level, east, ThermalTestContent.receiverState(Direction.Axis.X, 3));
            float v = NmlTemperature.faceContribution(level, target, Direction.EAST);
            c.that(v > 0.0F && !Float.isNaN(v), "emitter east of the target: faceContribution(EAST) should be positive but was " + v);
            ThermalSource src = NmlTemperature.faceSource(level, target, Direction.EAST);
            c.that(src != null && Math.abs(src.strength() - v) <= EPS, "faceSource(EAST) should agree with faceContribution (" + src + ")");
            c.eq(NmlTemperature.local(level, target), v, "emitter on its axis: local()");
            c.eq(NmlTemperature.localRanged(level, target, 2), v, "emitter on its axis: localRanged(2)");
            float ambient = NmlTemperature.ambient(level, target);
            float effective = NmlTemperature.effective(level, target);
            c.that(Float.isFinite(ambient) && Math.abs((effective - ambient) - v) <= EPS,
                    "effective - ambient should equal the face value (" + effective + " - " + ambient + " vs " + v + ")");
            for (Direction face : Direction.values()) {
                if (face == Direction.EAST) continue;
                c.zero(NmlTemperature.faceContribution(level, target, face), "emitter east: faceContribution(" + face + ")");
            }

            // the same cell with the emitter on a different axis does not emit toward the target
            put(level, east, ThermalTestContent.receiverState(Direction.Axis.Y, 3));
            c.zero(NmlTemperature.faceContribution(level, target, Direction.EAST), "Y-axis emitter east of the target: faceContribution(EAST)");
            c.zero(NmlTemperature.local(level, target), "Y-axis emitter east of the target: local()");

            // rest state emits nothing
            put(level, east, ThermalTestContent.receiverState(Direction.Axis.X, 0));
            c.zero(NmlTemperature.faceContribution(level, target, Direction.EAST), "rest-state emitter east of the target: faceContribution(EAST)");
            air(level, east);
        });
    }

    // ======================================================================================================
    // GT14 validation
    // ======================================================================================================

    /** GT14 (parse): each bad source entry and the span-0 ambient file is skipped with one counted reject. */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = 200)
    public static void gt14_parse_rejects(final GameTestHelper helper) {
        run(helper, "GT14 parse", c -> {
            ThermalSnapshot live = snapshot(c);
            if (live == null) return;
            c.that(TemperatureCounters.COUNTERS, "precondition: temperature counters are off, so validationRejects cannot be asserted");
            if (!c.failures.isEmpty()) return;
            long gen = ThermalRegistry.generation();

            ResourceLocation okId = new ResourceLocation(NotMineLegacy.MODID, "sources/blocks/gt14_ok");
            ResourceLocation nanId = new ResourceLocation(NotMineLegacy.MODID, "sources/blocks/gt14_nan");
            ResourceLocation rangeId = new ResourceLocation(NotMineLegacy.MODID, "sources/blocks/gt14_range5");
            ResourceLocation facesId = new ResourceLocation(NotMineLegacy.MODID, "sources/blocks/gt14_no_faces");
            ResourceLocation spanId = new ResourceLocation(NotMineLegacy.MODID, "ambient/dimensions/gt14_span0");
            ResourceLocation dimOkId = new ResourceLocation(NotMineLegacy.MODID, "ambient/dimensions/gt14_ok");
            // SourceEntry.fileId is the id under sources/<kind>/ (ThermalParseResult contract), not the full file id
            ResourceLocation okEntryId = new ResourceLocation(NotMineLegacy.MODID, "gt14_ok");

            // control: a valid entry parses and counts no reject
            long before = TemperatureCounters.validationRejects;
            ThermalParseResult ok = ThermalReloadListener.parse(Map.of(okId, sourceJson("minecraft:magma_block", 1.0F, 1, 0, null)));
            c.that(TemperatureCounters.validationRejects == before, "a valid entry must not count a reject");
            c.that(ok.blocks().size() == 1 && ok.blocks().get(0).fileId().equals(okEntryId),
                    "the valid entry should parse to one block entry " + okEntryId + " but gave " + ok.blocks());

            // NaN strength
            before = TemperatureCounters.validationRejects;
            ThermalParseResult nan = ThermalReloadListener.parse(Map.of(nanId, sourceJson("minecraft:magma_block", Float.NaN, 1, 0, null)));
            c.that(TemperatureCounters.validationRejects == before + 1, "NaN strength should count exactly one reject (delta " + (TemperatureCounters.validationRejects - before) + ")");
            c.that(nan.blocks().isEmpty(), "NaN strength entry should be skipped");

            // range 5
            before = TemperatureCounters.validationRejects;
            ThermalParseResult range = ThermalReloadListener.parse(Map.of(rangeId, sourceJson("minecraft:magma_block", 1.0F, 5, 0, null)));
            c.that(TemperatureCounters.validationRejects == before + 1, "range 5 should count exactly one reject (delta " + (TemperatureCounters.validationRejects - before) + ")");
            c.that(range.blocks().isEmpty(), "range 5 entry should be skipped");

            // empty emit_faces
            JsonObject noFaces = sourceJson("minecraft:magma_block", 1.0F, 1, 0, null);
            noFaces.add("emit_faces", new JsonArray());
            before = TemperatureCounters.validationRejects;
            ThermalParseResult faces = ThermalReloadListener.parse(Map.of(facesId, noFaces));
            c.that(TemperatureCounters.validationRejects == before + 1, "empty emit_faces should count exactly one reject (delta " + (TemperatureCounters.validationRejects - before) + ")");
            c.that(faces.blocks().isEmpty(), "empty emit_faces entry should be skipped");

            // ambient span 0, with a valid dimension file as control
            JsonObject span0 = dimensionJson(0.0F);
            before = TemperatureCounters.validationRejects;
            ThermalParseResult span = ThermalReloadListener.parse(Map.of(spanId, span0));
            c.that(TemperatureCounters.validationRejects == before + 1, "span 0 should count exactly one reject (delta " + (TemperatureCounters.validationRejects - before) + ")");
            c.that(span.dimensions().isEmpty(), "span 0 dimension file should be skipped");
            before = TemperatureCounters.validationRejects;
            ThermalParseResult dimOk = ThermalReloadListener.parse(Map.of(dimOkId, dimensionJson(12.0F)));
            c.that(TemperatureCounters.validationRejects == before, "a valid dimension file must not count a reject");
            c.that(dimOk.dimensions().size() == 1, "the valid dimension file should parse to one entry but gave " + dimOk.dimensions().size());

            // all four bad entries together: exactly four rejects, the good one survives
            before = TemperatureCounters.validationRejects;
            ThermalParseResult all = ThermalReloadListener.parse(Map.of(
                    okId, sourceJson("minecraft:magma_block", 1.0F, 1, 0, null),
                    nanId, sourceJson("minecraft:magma_block", Float.NaN, 1, 0, null),
                    rangeId, sourceJson("minecraft:magma_block", 1.0F, 5, 0, null),
                    facesId, noFaces,
                    spanId, span0));
            c.that(TemperatureCounters.validationRejects == before + 4, "four bad entries should count exactly four rejects (delta " + (TemperatureCounters.validationRejects - before) + ")");
            c.that(all.blocks().size() == 1 && all.blocks().get(0).fileId().equals(okEntryId),
                    "only the valid source entry should survive the mixed parse but gave " + all.blocks());
            c.that(all.dimensions().isEmpty(), "the span 0 dimension should not survive the mixed parse");

            c.that(ThermalRegistry.current() == live, "parsing must not replace the live snapshot");
            c.that(ThermalRegistry.generation() == gen, "parsing must not change the generation");
        });
    }

    /**
     * GT14 (build): an unknown property value is caught at build, counted once, and the unpublished
     * result leaves the live snapshot untouched.
     */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = 200)
    public static void gt14_unknown_property_value(final GameTestHelper helper) {
        run(helper, "GT14 build", c -> {
            ThermalSnapshot live = snapshot(c);
            if (live == null) return;
            c.that(TemperatureCounters.COUNTERS, "precondition: temperature counters are off, so validationRejects cannot be asserted");
            if (!c.failures.isEmpty()) return;
            MinecraftServer server = helper.getLevel().getServer();
            long gen = ThermalRegistry.generation();

            JsonObject props = new JsonObject();
            props.addProperty("lit", "banana");
            ResourceLocation id = new ResourceLocation(NotMineLegacy.MODID, "sources/blocks/gt14_bad_property");
            long beforeParse = TemperatureCounters.validationRejects;
            ThermalParseResult parsed = ThermalReloadListener.parse(Map.of(id, sourceJson("minecraft:campfire", 1.5F, 1, 0, props)));
            c.that(TemperatureCounters.validationRejects == beforeParse, "an unknown property value is not detectable at parse, so parse should count no reject");
            c.that(parsed.blocks().size() == 1, "the entry should survive parsing");

            long before = TemperatureCounters.validationRejects;
            ThermalSnapshot built = ThermalTableBuilder.build(server, parsed, List.of(), 900_003L);
            c.that(TemperatureCounters.validationRejects == before + 1,
                    "an unknown property value should count exactly one reject at build (delta " + (TemperatureCounters.validationRejects - before) + ")");
            if (built != null) {
                BlockState campfire = Blocks.CAMPFIRE.defaultBlockState().setValue(BlockStateProperties.LIT, true);
                ThermalSource applied = built.staticSource(campfire);
                c.that(applied == null || !applied.id().getPath().contains("gt14_bad_property"),
                        "the bad-property entry must not apply to any campfire state");
            }
            c.that(ThermalRegistry.current() == live, "the test build must not be published");
            c.that(ThermalRegistry.generation() == gen, "the test build must not change the generation");
            // the shipped defaults still read the same
            c.that(ThermalRegistry.forState(Blocks.MAGMA_BLOCK.defaultBlockState()) != null, "the live defaults should still resolve magma");
        });
    }

    // ======================================================================================================
    // JSON builders
    // ======================================================================================================

    /** A source file body with all six faces. */
    private static JsonObject sourceJson(String target, float strength, int range, int priority, JsonObject properties) {
        JsonObject o = new JsonObject();
        JsonArray targets = new JsonArray();
        targets.add(target);
        o.add("targets", targets);
        o.addProperty("strength", strength);
        o.addProperty("range", range);
        JsonArray faces = new JsonArray();
        for (Direction d : Direction.values()) {
            faces.add(d.getName());
        }
        o.add("emit_faces", faces);
        o.addProperty("priority", priority);
        if (properties != null) o.add("properties", properties);
        return o;
    }

    /** A complete dimension file body with the given underground span. */
    private static JsonObject dimensionJson(float span) {
        return JsonParser.parseString("""
                {
                  "offset": 0.0,
                  "altitude": { "start": 80, "lapse_per_block": 0.00125 },
                  "diurnal_amplitude": 0.1,
                  "weather": { "rain": -0.15, "snow": -0.25, "thunder": -0.05 },
                  "underground": { "temperature": 0.6, "start": 8, "span": %s }
                }
                """.formatted(span)).getAsJsonObject();
    }
}
