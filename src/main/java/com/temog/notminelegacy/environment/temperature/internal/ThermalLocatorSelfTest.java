package com.temog.notminelegacy.environment.temperature.internal;

import com.mojang.logging.LogUtils;
import com.temog.notminelegacy.NotMineLegacy;
import com.temog.notminelegacy.api.thermal.CandidateResult;
import com.temog.notminelegacy.api.thermal.ThermalCandidateLocator;
import com.temog.notminelegacy.api.thermal.ThermalLocators;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

/**
 * Not API. Dev self-test of the candidate-locator path, inert unless the environment variable
 * {@code NML_SELFTEST} names a mode. Once the thermal table is built it runs the mode on the server
 * thread, prints one {@code NML-LOCATOR-RESULT} line and stops the server. Never active in a normal
 * install. Modes: {@code locator-equal}, {@code locator-fallback}, {@code locator-api}.
 *
 * <p>Equality is checked on {@link LocalField#diagnose}: the same frame as {@code sample} plus the
 * dominant source cells, compared as whole records, so heat, cold, dominant sources (identity) and
 * their cells must all match the walk bit for bit.
 */
@Mod.EventBusSubscriber(modid = NotMineLegacy.MODID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ThermalLocatorSelfTest {

    private static final Logger LOG = LogUtils.getLogger();
    private static final String MODE = System.getenv("NML_SELFTEST");
    private static final Object TOKEN = "nml-selftest";

    private static int ticks;
    private static boolean done;

    private ThermalLocatorSelfTest() {}

    @SubscribeEvent
    public static void onTick(TickEvent.ServerTickEvent event) {
        if (MODE == null || MODE.isBlank() || done || event.phase != TickEvent.Phase.END) return;
        ticks++;
        MinecraftServer server = event.getServer();
        if (ThermalRegistry.current() == null || ticks < 20) {
            if (ticks > 2400) finish(server, "FAIL no thermal snapshot after 2400 ticks");
            return;
        }
        done = true;
        String result;
        try {
            result = switch (MODE.trim()) {
                case "locator-equal" -> equal(server.overworld());
                case "locator-fallback" -> fallback(server.overworld());
                case "locator-api" -> api();
                case "locator-mutant" -> mutant(server.overworld());
                default -> "FAIL unknown mode";
            };
        } catch (Throwable t) {
            LOG.error("[NML] locator self-test crashed", t);
            result = "FAIL exception " + t;
        } finally {
            ThermalLocators.unregister(TOKEN);
        }
        finish(server, result);
    }

    private static void finish(MinecraftServer server, String result) {
        done = true;
        LOG.warn("NML-LOCATOR-RESULT {} {}", MODE, result);
        server.halt(false);
    }

    // ------------------------------------------------------------------ stub locators

    private enum Kind { EXACT, SHUFFLED, UNAVAILABLE, STALE_AHEAD, STALE_BEHIND, THROW, NULL, DROP }

    private static final class Stub implements ThermalCandidateLocator {
        final Kind kind;
        final SplittableRandom rnd;
        long calls;
        long given;

        Stub(Kind kind, long seed) {
            this.kind = kind;
            this.rnd = new SplittableRandom(seed);
        }

        @Override
        public CandidateResult locate(ServerLevel level, BoundingBox box, long gen) {
            calls++;
            switch (kind) {
                case UNAVAILABLE: return CandidateResult.UNAVAILABLE;
                case NULL: return null;
                case THROW: throw new IllegalStateException("stub locator fault");
                default: break;
            }
            long[] found = collect(level, box);
            if (kind == Kind.SHUFFLED) found = disturb(found, box);
            if (kind == Kind.DROP && found.length > 0) { // mutant: a locator that forgets one real source
                long[] fewer = new long[found.length - 1];
                int skip = rnd.nextInt(found.length);
                for (int i = 0, k = 0; i < found.length; i++) if (i != skip) fewer[k++] = found[i];
                found = fewer;
            }
            given += found.length;
            return switch (kind) {
                case STALE_AHEAD -> CandidateResult.of(gen + 1, found);
                case STALE_BEHIND -> CandidateResult.of(gen - 1, found);
                default -> CandidateResult.of(gen, found);
            };
        }

        /** Every wake or ranged state in a loaded chunk of the box, in walk order. */
        private static long[] collect(ServerLevel level, BoundingBox box) {
            ThermalSnapshot snap = ThermalRegistry.current();
            List<Long> out = new ArrayList<>();
            for (int x = box.minX(); x <= box.maxX(); x++) {
                for (int z = box.minZ(); z <= box.maxZ(); z++) {
                    LevelChunk chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
                    if (chunk == null) continue;
                    for (int y = box.minY(); y <= box.maxY(); y++) {
                        BlockState st = chunk.getBlockState(new BlockPos(x, y, z));
                        if (snap.isWakeState(st) || snap.isRangedState(st)) out.add(BlockPos.asLong(x, y, z));
                    }
                }
            }
            long[] a = new long[out.size()];
            for (int i = 0; i < a.length; i++) a[i] = out.get(i);
            return a;
        }

        /** Shuffles and pads with duplicates, non-sources, positions outside the box, in unloaded chunks and outside the world. */
        private long[] disturb(long[] in, BoundingBox box) {
            List<Long> l = new ArrayList<>();
            for (long p : in) {
                l.add(p);
                if (rnd.nextInt(5) == 0) l.add(p); // duplicate
            }
            int noise = 3 + rnd.nextInt(30);
            for (int i = 0; i < noise; i++) {
                int x = box.minX() + rnd.nextInt(box.getXSpan());
                int y = box.minY() + rnd.nextInt(box.getYSpan());
                int z = box.minZ() + rnd.nextInt(box.getZSpan());
                switch (rnd.nextInt(5)) {
                    case 0 -> { } // arbitrary cell inside the box (usually not a source)
                    case 1 -> x = box.maxX() + 1 + rnd.nextInt(3);
                    case 2 -> z = box.minZ() - 1 - rnd.nextInt(3);
                    case 3 -> y = 400 + rnd.nextInt(100); // outside the world
                    default -> { x = (x & 15) + (1 << 20); z = (z & 15) + (1 << 20); } // a chunk that is not loaded
                }
                l.add(BlockPos.asLong(x, y, z));
            }
            // own cell and faces are in the box and may be candidates; NML must drop them
            l.add(BlockPos.asLong((box.minX() + box.maxX()) / 2, (box.minY() + box.maxY()) / 2, (box.minZ() + box.maxZ()) / 2));
            long[] a = new long[l.size()];
            for (int i = 0; i < a.length; i++) a[i] = l.get(i);
            for (int i = a.length - 1; i > 0; i--) {
                int j = rnd.nextInt(i + 1);
                long t = a[i];
                a[i] = a[j];
                a[j] = t;
            }
            return a;
        }
    }

    // ------------------------------------------------------------------ scene

    private record Sample(BlockPos pos, int radius) {}

    private static final class Scene {
        final List<Sample> samples = new ArrayList<>();
        int placed;
    }

    private static void put(ServerLevel level, int x, int y, int z, BlockState st, Scene scene) {
        level.setBlock(new BlockPos(x, y, z), st, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        scene.placed++;
    }

    private static BlockState randomSource(SplittableRandom rnd) {
        return switch (rnd.nextInt(14)) {
            case 0 -> Blocks.CAMPFIRE.defaultBlockState().setValue(BlockStateProperties.LIT, true);
            case 1 -> Blocks.CAMPFIRE.defaultBlockState().setValue(BlockStateProperties.LIT, false);
            case 2 -> Blocks.SOUL_CAMPFIRE.defaultBlockState().setValue(BlockStateProperties.LIT, true);
            case 3 -> Blocks.FIRE.defaultBlockState();
            case 4, 5 -> Blocks.LAVA.defaultBlockState();
            case 6 -> Blocks.LAVA.defaultBlockState().setValue(LiquidBlock.LEVEL, 1 + rnd.nextInt(7));
            case 7 -> Blocks.LAVA.defaultBlockState().setValue(LiquidBlock.LEVEL, 8);
            case 8 -> Blocks.ICE.defaultBlockState();
            case 9 -> Blocks.MAGMA_BLOCK.defaultBlockState();
            case 10 -> Blocks.SNOW_BLOCK.defaultBlockState();
            case 11 -> Blocks.PACKED_ICE.defaultBlockState();
            case 12 -> Blocks.BLUE_ICE.defaultBlockState();
            default -> Blocks.WATER.defaultBlockState();
        };
    }

    /** A 4x4 chunk area at chunk (cx0, cz0): dense random sources, equal-distance rings, build-height edges. */
    private static Scene buildScene(ServerLevel level, int seed, int cx0, int cz0) {
        for (int dx = 0; dx < 4; dx++) {
            for (int dz = 0; dz < 4; dz++) {
                level.setChunkForced(cx0 + dx, cz0 + dz, true);
                level.getChunk(cx0 + dx, cz0 + dz);
            }
        }
        final Scene scene = new Scene();
        final SplittableRandom rnd = new SplittableRandom(seed * 7919L);
        final double[] density = {0.002, 0.005, 0.012, 0.025, 0.05, 0.01, 0.01};
        final double p = density[(seed - 1) % density.length];
        final int x0 = cx0 << 4;
        final int z0 = cz0 << 4;
        final int minY = level.getMinBuildHeight();
        final int maxY = level.getMaxBuildHeight() - 1;
        // dense band across the section borders at y -16, 0 and 16
        for (int x = x0; x < x0 + 64; x++) {
            for (int z = z0; z < z0 + 64; z++) {
                for (int y = -14; y <= 20; y++) {
                    if (rnd.nextDouble() < p) put(level, x, y, z, randomSource(rnd), scene);
                }
                // world edges
                for (int y : new int[] {minY, minY + 1, maxY - 1, maxY}) {
                    if (rnd.nextDouble() < p * 2) put(level, x, y, z, randomSource(rnd), scene);
                }
            }
        }
        // equal-distance rings of lava (range 2) and ice around spots, some on chunk and section borders
        for (int k = 0; k < 24; k++) {
            int cx = x0 + 2 + rnd.nextInt(60);
            int cz = z0 + 2 + rnd.nextInt(60);
            int cy = switch (k % 4) { case 0 -> -1; case 1 -> 15; case 2 -> minY + 2; default -> -16 + rnd.nextInt(34); };
            if (k % 3 == 0) { cx = x0 + 16 * (1 + rnd.nextInt(3)) - 1 + rnd.nextInt(2); }
            BlockState ring = k % 5 == 0 ? Blocks.ICE.defaultBlockState() : Blocks.LAVA.defaultBlockState();
            for (int[] o : new int[][] {{2, 0, 0}, {-2, 0, 0}, {0, 0, 2}, {0, 0, -2}, {0, 2, 0}, {0, -2, 0}, {2, 2, 2}, {-2, -2, -2}}) {
                put(level, cx + o[0], cy + o[1], cz + o[2], ring, scene);
            }
            scene.samples.add(new Sample(new BlockPos(cx, cy, cz), 2 + rnd.nextInt(3)));
        }
        // sample positions: anywhere, near chunk borders, at world edges, beyond the loaded area (east/south)
        for (int i = 0; i < 260; i++) {
            int x = x0 + rnd.nextInt(64);
            int z = z0 + rnd.nextInt(64);
            if (i % 3 == 0) { x = x0 + 16 * rnd.nextInt(4) + (rnd.nextInt(2) == 0 ? 0 : 15); }
            if (i % 5 == 0) { z = z0 + 16 * rnd.nextInt(4) + (rnd.nextInt(2) == 0 ? 0 : 15); }
            if (i % 11 == 0) { x = x0 + 64 + rnd.nextInt(3); } // chunk beyond the area: not loaded
            int y = -14 + rnd.nextInt(35);
            if (i % 7 == 0) y = new int[] {minY, minY + 1, minY + 2, maxY, maxY - 1, maxY - 2, -17, -16, -1, 0, 15, 16}[rnd.nextInt(12)];
            scene.samples.add(new Sample(new BlockPos(x, y, z), rnd.nextInt(5)));
        }
        return scene;
    }

    private static List<TemperatureDiagnostics> run(ServerLevel level, Scene scene) {
        List<TemperatureDiagnostics> out = new ArrayList<>(scene.samples.size() * 5);
        for (Sample s : scene.samples) {
            for (int r = 0; r <= 4; r++) {
                out.add(LocalField.diagnose(level, s.pos(), r));
            }
        }
        return out;
    }

    /** Number of scans in a run that reach the ranged part (effective radius at least 1). */
    private static long rangedScans(Scene scene, ThermalSnapshot snap) {
        long n = 0;
        for (Sample ignored : scene.samples) {
            for (int r = 0; r <= 4; r++) {
                if (Math.min(r, snap.maxRange()) >= 1) n++;
            }
        }
        return n;
    }

    /** Index of the first difference between two result lists, or -1. */
    private static int firstDiff(List<TemperatureDiagnostics> a, List<TemperatureDiagnostics> b) {
        if (a.size() != b.size()) return 0;
        for (int i = 0; i < a.size(); i++) {
            if (!java.util.Objects.equals(a.get(i), b.get(i))) return i;
        }
        return -1;
    }

    private static int nonZero(List<TemperatureDiagnostics> l) {
        int n = 0;
        for (TemperatureDiagnostics d : l) {
            if (d != null && d.radius() >= 2 && (d.localHeat() != 0.0F || d.localCold() != 0.0F)) n++;
        }
        return n;
    }

    // ------------------------------------------------------------------ modes

    private static String equal(ServerLevel level) {
        ThermalSnapshot snap = ThermalRegistry.current();
        if (!TemperatureGate.pass(level)) return "FAIL gate closed";
        if (snap.maxRange() < 2) return "FAIL precondition maxRange " + snap.maxRange();
        StringBuilder detail = new StringBuilder();
        long totalCalls = 0;
        long compared = 0;
        int totalNonZero = 0;
        for (int seed = 1; seed <= 5; seed++) {
            Scene scene = buildScene(level, seed, 40 + 6 * (seed - 1), 40);
            LocatorHook.resetCounters();
            List<TemperatureDiagnostics> base = run(level, scene);
            if (LocatorHook.hits != 0) return "FAIL seed " + seed + " baseline used the locator path";
            int nz = nonZero(base);
            totalNonZero += nz;
            long expected = rangedScans(scene, snap);
            for (Kind kind : new Kind[] {Kind.EXACT, Kind.SHUFFLED}) {
                Stub stub = new Stub(kind, seed * 31L + kind.ordinal());
                if (!ThermalLocators.register(TOKEN, ThermalLocators.API_REVISION, stub)) return "FAIL register";
                LocatorHook.resetCounters();
                List<TemperatureDiagnostics> got = run(level, scene);
                ThermalLocators.unregister(TOKEN);
                int diff = firstDiff(base, got);
                if (diff >= 0) {
                    return "FAIL seed " + seed + " " + kind + " mismatch at " + diff + " (sample "
                            + scene.samples.get(diff / 5).pos() + " r " + diff % 5 + "): walk=" + base.get(diff) + " locator=" + got.get(diff);
                }
                if (LocatorHook.hits != expected || stub.calls != expected) {
                    return "FAIL seed " + seed + " " + kind + " locator path used " + LocatorHook.hits + "/" + stub.calls + " times, expected " + expected;
                }
                if (LocatorHook.unavailable + LocatorHook.stale + LocatorHook.faults != 0) return "FAIL unexpected fallback";
                totalCalls += stub.calls;
                compared += got.size();
                detail.append(" s").append(seed).append(kind == Kind.EXACT ? "e" : "s").append(":cand=").append(stub.given);
            }
            detail.append(" s").append(seed).append(":placed=").append(scene.placed).append(",nonzero=").append(nz);
        }
        if (totalNonZero < 200) return "FAIL scenes too weak: only " + totalNonZero + " ranged results are non-zero";
        return "PASS seeds=5 compared=" + compared + " locatorScans=" + totalCalls + " nonzero=" + totalNonZero
                + " maxRange=" + snap.maxRange() + detail;
    }

    private static String fallback(ServerLevel level) {
        ThermalSnapshot snap = ThermalRegistry.current();
        if (!TemperatureGate.pass(level)) return "FAIL gate closed";
        Scene scene = buildScene(level, 6, 40, 40);
        List<TemperatureDiagnostics> base = run(level, scene);
        long expected = rangedScans(scene, snap);
        StringBuilder detail = new StringBuilder();
        for (Kind kind : new Kind[] {Kind.UNAVAILABLE, Kind.NULL, Kind.STALE_AHEAD, Kind.STALE_BEHIND, Kind.THROW}) {
            Stub stub = new Stub(kind, 99L);
            if (!ThermalLocators.register(TOKEN, ThermalLocators.API_REVISION, stub)) return "FAIL register " + kind;
            LocatorHook.resetCounters();
            List<TemperatureDiagnostics> got = run(level, scene);
            int diff = firstDiff(base, got);
            if (diff >= 0) return "FAIL " + kind + " differs from the walk at " + diff;
            if (LocatorHook.hits != 0) return "FAIL " + kind + " counted a hit";
            switch (kind) {
                case UNAVAILABLE, NULL -> {
                    if (LocatorHook.unavailable != expected || stub.calls != expected) return "FAIL " + kind + " unavailable=" + LocatorHook.unavailable + " calls=" + stub.calls + " expected " + expected;
                }
                case STALE_AHEAD, STALE_BEHIND -> {
                    if (LocatorHook.stale != expected || stub.calls != expected) return "FAIL " + kind + " stale=" + LocatorHook.stale + " calls=" + stub.calls + " expected " + expected;
                }
                default -> {
                    // THROW: consulted once, then latched off
                    if (LocatorHook.faults != 1 || stub.calls != 1) return "FAIL THROW faults=" + LocatorHook.faults + " calls=" + stub.calls;
                    // re-registering clears the latch: consulted (and faulting) once more
                    Stub again = new Stub(Kind.THROW, 100L);
                    if (!ThermalLocators.register(TOKEN, ThermalLocators.API_REVISION, again)) return "FAIL re-register";
                    run(level, scene);
                    if (again.calls != 1) return "FAIL latch not cleared by re-register: calls=" + again.calls;
                }
            }
            ThermalLocators.unregister(TOKEN);
            detail.append(' ').append(kind).append("=ok");
        }
        // after unregistering, the walk is untouched and the locator path is not consulted at all
        LocatorHook.resetCounters();
        int diff = firstDiff(base, run(level, scene));
        if (diff >= 0 || LocatorHook.hits + LocatorHook.unavailable + LocatorHook.stale + LocatorHook.faults != 0) return "FAIL after unregister";
        return "PASS rangedScans=" + expected + detail;
    }

    /** Negative control: a locator that drops one source per call must be caught by the same comparison. */
    private static String mutant(ServerLevel level) {
        if (!TemperatureGate.pass(level)) return "FAIL gate closed";
        Scene scene = buildScene(level, 4, 40, 40);
        List<TemperatureDiagnostics> base = run(level, scene);
        Stub stub = new Stub(Kind.DROP, 5L);
        if (!ThermalLocators.register(TOKEN, ThermalLocators.API_REVISION, stub)) return "FAIL register";
        List<TemperatureDiagnostics> got = run(level, scene);
        int diffs = 0;
        for (int i = 0; i < base.size(); i++) if (!java.util.Objects.equals(base.get(i), got.get(i))) diffs++;
        if (diffs == 0) return "FAIL the comparison cannot see a dropped source";
        return "PASS mutantCaught differing=" + diffs + "/" + base.size();
    }

    private static String api() {
        Object other = "other-owner";
        ThermalCandidateLocator noop = (l, b, g) -> CandidateResult.UNAVAILABLE;
        if (ThermalLocators.isRegistered()) return "FAIL registered at start";
        if (ThermalLocators.register(TOKEN, ThermalLocators.API_REVISION + 1, noop)) return "FAIL wrong revision accepted";
        if (ThermalLocators.isRegistered()) return "FAIL wrong revision left a registration";
        try {
            ThermalLocators.register(TOKEN, ThermalLocators.API_REVISION, null);
            return "FAIL null locator accepted";
        } catch (NullPointerException expected) {
            // ok
        }
        try {
            ThermalLocators.register(null, ThermalLocators.API_REVISION, noop);
            return "FAIL null token accepted";
        } catch (NullPointerException expected) {
            // ok
        }
        if (!ThermalLocators.register(TOKEN, ThermalLocators.API_REVISION, noop)) return "FAIL register";
        if (!ThermalLocators.isRegistered()) return "FAIL not registered";
        if (ThermalLocators.register(other, ThermalLocators.API_REVISION, noop)) return "FAIL second owner accepted";
        if (!ThermalLocators.register(TOKEN, ThermalLocators.API_REVISION, noop)) return "FAIL same-owner replace rejected";
        if (ThermalLocators.unregister(other)) return "FAIL foreign unregister";
        if (!ThermalLocators.isRegistered()) return "FAIL foreign unregister removed it";
        if (!ThermalLocators.unregister(TOKEN)) return "FAIL unregister";
        if (ThermalLocators.isRegistered() || ThermalLocators.unregister(TOKEN)) return "FAIL still registered";
        if (!ThermalLocators.register(other, ThermalLocators.API_REVISION, noop)) return "FAIL slot not free after unregister";
        ThermalLocators.unregister(other);
        // CandidateResult is immutable and copies its input
        long[] src = {BlockPos.asLong(1, 2, 3), BlockPos.asLong(-4, 5, 6)};
        CandidateResult r = CandidateResult.of(7L, src);
        src[0] = 0L;
        if (!r.isAvailable() || r.generation() != 7L || r.size() != 2 || r.positionAt(0) != BlockPos.asLong(1, 2, 3)) return "FAIL CandidateResult copy";
        if (CandidateResult.UNAVAILABLE.isAvailable() || CandidateResult.UNAVAILABLE.size() != 0) return "FAIL UNAVAILABLE";
        return "PASS revision=" + ThermalLocators.API_REVISION;
    }
}
