package com.temog.notminelegacy.environment.temperature.gametest;

import com.mojang.logging.LogUtils;
import com.temog.notminelegacy.NotMineLegacy;
import com.temog.notminelegacy.environment.temperature.internal.ContactLedger;
import com.temog.notminelegacy.environment.temperature.internal.TemperatureCounters;
import com.temog.notminelegacy.environment.temperature.internal.TemperatureGate;
import com.temog.notminelegacy.environment.temperature.internal.ThermalEntityTracker;
import com.temog.notminelegacy.environment.temperature.internal.ThermalRegistry;
import com.temog.notminelegacy.environment.temperature.internal.ThermalSnapshot;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestAssertException;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;
import net.minecraftforge.network.NetworkRegistry;
import org.slf4j.Logger;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Not API. WF3 measurements that WF2 did not take (WF2-PLAN section 8, ARCH v2.1 sections 7.1-7.3).
 * Print only, prefix {@code [NML-WF3]}; the asserts are correctness asserts (counters, set sizes,
 * generations, channel list), never timing.
 * <ul>
 *   <li>{@code nml_wf3}: GT1-lite idle (enabled vs disabled server tick time with an empty tracker,
 *       no receivers placed nearby, no queries), and the network channel check.</li>
 *   <li>{@code nml_wf3_rebuild}: 20 timed table rebuilds in the cohesion environment, plus the
 *       tracker re-scan alone, with the resolved state count and set sizes.</li>
 * </ul>
 * The rebuilds run in their own batch so they never overlap the idle window. Inert unless gametests
 * are enabled for the {@code notminelegacy} namespace (Forge only loads {@code @GameTestHolder}
 * classes for enabled namespaces).
 *
 * <p>The idle test flips the master switch by reflection on {@code TemperatureGate.enabled}
 * (the class exposes no setter; {@code refreshFromConfig} reads the config file) and then re-runs
 * the tracker arming check ({@code ThermalEntityTracker.onSnapshotPublished}) so "disabled" matches a
 * server booted with {@code temperature.enabled = false} (tracker disarmed). The original value is
 * restored in a finally block and by a fail-safe shortly before the timeout.
 */
@GameTestHolder(NotMineLegacy.MODID)
@PrefixGameTestTemplate(false)
public final class TemperatureWf3GameTests {

    private static final Logger LOG = LogUtils.getLogger();
    private static final String TAG = "[NML-WF3] ";
    private static final String BATCH_IDLE = "nml_wf3";
    private static final String BATCH_REBUILD = "nml_wf3_rebuild";

    /** Idle budget from ARCH v2.1 section 7.3 GT1: tick mean and p95 difference below this. */
    private static final double IDLE_BUDGET_MS = 0.05;

    // Idle schedule: settle, then IDLE_BLOCKS blocks in repeated EDDE quads (ABBA, cancels linear drift
    // inside each quad), each block = skip + measure. The GameTestServer ticks unthrottled (no 50 ms
    // sleep), so tick times here are pure work time and the whole schedule takes seconds; the first run
    // (40-tick settle, 8 blocks of 300) showed a strong warm-up drift, hence the long settle and the
    // short, many blocks with a paired per-quad estimate.
    private static final int SETTLE_TICKS = 1000;
    private static final int SKIP_TICKS = 90;
    private static final int MEASURE_TICKS = 100;
    private static final int IDLE_BLOCKS = 24; // multiple of 4; = ORDER.length (a constant, for the annotation)
    private static final boolean[] ORDER = quadOrder(IDLE_BLOCKS);
    private static final int BLOCK_TICKS = SKIP_TICKS + MEASURE_TICKS;
    private static final int IDLE_TOTAL = SETTLE_TICKS + IDLE_BLOCKS * BLOCK_TICKS;
    private static final int IDLE_TIMEOUT = IDLE_TOTAL + 600;

    private static final int REBUILDS = 20;

    private static volatile long sink;

    private TemperatureWf3GameTests() {}

    // ================================================================== (a) GT1-lite idle

    /** State of one idle run; touched only on the server thread from the per-tick callback. */
    private static final class Idle {
        final MinecraftServer server;
        final Field enabledField;
        final boolean original;
        final long startTick;
        final long[][] samples = new long[2][(ORDER.length / 2) * MEASURE_TICKS];
        final int[] sampleCount = new int[2];
        final double[] blockMeanMs = new double[ORDER.length];
        final long[] blockSum = new long[ORDER.length];
        final int[] blockN = new int[ORDER.length];
        final boolean[] flipped = new boolean[ORDER.length];
        // per state: queries, builds, trackerProbes, probeCellReads, ledgerRecords
        final long[][] counterDelta = new long[2][5];
        long[] counterMark;
        int markState = -1;
        long lastRecorded;
        boolean done;
        boolean restored;
        final List<String> fails = new ArrayList<>();

        Idle(MinecraftServer server, Field enabledField, boolean original, long startTick) {
            this.server = server;
            this.enabledField = enabledField;
            this.original = original;
            this.startTick = startTick;
            this.lastRecorded = startTick;
        }
    }

    @GameTest(template = "empty", batch = BATCH_IDLE, timeoutTicks = IDLE_TIMEOUT)
    public static void wf3_gt1lite_idle(final GameTestHelper helper) {
        final ServerLevel level = helper.getLevel();
        final MinecraftServer server = level.getServer();
        final List<String> pre = new ArrayList<>();

        if (ThermalRegistry.current() == null) pre.add("no thermal snapshot published");
        if (!TemperatureCounters.COUNTERS) pre.add("counters are off; the zero-counter check cannot run");
        if (!TemperatureGate.enabled()) pre.add("temperature is disabled at test start; cannot measure the enabled state");
        Field field = null;
        try {
            field = TemperatureGate.class.getDeclaredField("enabled");
            if (!Modifier.isStatic(field.getModifiers())) pre.add("TemperatureGate.enabled is not static");
            field.setAccessible(true);
        } catch (Throwable t) {
            pre.add("cannot reach TemperatureGate.enabled: " + t);
        }
        int members = 0;
        int ledger = 0;
        StringBuilder perLevel = new StringBuilder();
        for (ServerLevel l : server.getAllLevels()) {
            int m = ThermalEntityTracker.memberCount(l);
            int g = ContactLedger.size(l);
            members += m;
            ledger += g;
            perLevel.append(' ').append(l.dimension().location()).append(":members=").append(m).append(",ledger=").append(g);
        }
        row("GT1-lite setup: tracker armed=" + ThermalEntityTracker.isArmed() + ", tracker members total=" + members
                + ", ledger entries total=" + ledger + " |" + perLevel);
        if (members != 0) pre.add("tracker is not empty (" + members + " members); GT1-lite needs an empty tracker");
        if (!pre.isEmpty()) {
            failNow(helper, "GT1-lite", pre);
            return;
        }

        final Idle idle = new Idle(server, field, TemperatureGate.enabled(), server.getTickCount());
        row(String.format("GT1-lite schedule: settle %d ticks, then %d blocks of %d skipped + %d measured ticks, order %s"
                        + " (E = enabled, D = disabled); %d measured ticks per state; budget: mean and p95 difference < %.3f ms",
                SETTLE_TICKS, ORDER.length, SKIP_TICKS, MEASURE_TICKS, orderString(), (ORDER.length / 2) * MEASURE_TICKS, IDLE_BUDGET_MS));

        // fail-safe: restores the switch if the test is somehow still running near its timeout
        helper.runAtTickTime(IDLE_TIMEOUT - 10, () -> restore(idle));

        helper.startSequence()
                .thenWaitUntil(() -> idleTick(idle))
                .thenExecute(() -> {
                    restore(idle);
                    report(idle);
                    if (!idle.fails.isEmpty()) {
                        for (String f : idle.fails) LOG.error(TAG + "GT1-lite FAILED check: " + f);
                        helper.fail("GT1-lite: " + String.join("; ", idle.fails));
                    }
                    LOG.info(TAG + "GT1-lite ok");
                })
                .thenSucceed();
    }

    /** Per-tick callback: records completed ticks, flips the switch at block starts, signals "not yet" until done. */
    private static void idleTick(Idle idle) {
        if (idle.done) return;
        if (idle.restored) {
            // the fail-safe restored the switch before the schedule finished: stop flipping
            idle.done = true;
            idle.fails.add("fail-safe restore ran before the idle schedule finished");
            return;
        }
        try {
            long n = idle.server.getTickCount();
            long[] tickTimes = idle.server.tickTimes;
            // record every tick that has fully completed (tick n is still running)
            for (long k = idle.lastRecorded + 1; k <= n - 1; k++) {
                long rel = k - idle.startTick - SETTLE_TICKS;
                if (rel < 0) continue;
                int b = (int) (rel / BLOCK_TICKS);
                int off = (int) (rel % BLOCK_TICKS);
                if (b >= ORDER.length || off < SKIP_TICKS) continue;
                long ns = tickTimes[(int) (k % tickTimes.length)];
                int s = ORDER[b] ? 1 : 0;
                if (idle.sampleCount[s] < idle.samples[s].length) idle.samples[s][idle.sampleCount[s]++] = ns;
                idle.blockSum[b] += ns;
                idle.blockN[b]++;
            }
            idle.lastRecorded = Math.max(idle.lastRecorded, n - 1);

            long rel = n - idle.startTick - SETTLE_TICKS;
            if (rel >= 0) {
                int b = (int) (rel / BLOCK_TICKS);
                if (b < ORDER.length && !idle.flipped[b]) {
                    idle.flipped[b] = true;
                    closeCounterWindow(idle);
                    setEnabled(idle, ORDER[b]);
                    openCounterWindow(idle, ORDER[b] ? 1 : 0);
                }
            }
            if (n - 1 >= idle.startTick + IDLE_TOTAL) {
                closeCounterWindow(idle);
                idle.done = true;
                restore(idle);
                return;
            }
        } catch (Throwable t) {
            LOG.error(TAG + "GT1-lite tick callback threw", t);
            idle.fails.add("exception: " + t);
            idle.done = true;
            restore(idle);
            return;
        }
        throw new GameTestAssertException("GT1-lite still measuring");
    }

    private static long[] counters() {
        return new long[] {TemperatureCounters.queries, TemperatureCounters.builds, TemperatureCounters.trackerProbes,
                TemperatureCounters.probeCellReads, TemperatureCounters.ledgerRecords};
    }

    private static void openCounterWindow(Idle idle, int state) {
        idle.counterMark = counters();
        idle.markState = state;
    }

    private static void closeCounterWindow(Idle idle) {
        if (idle.markState < 0) return;
        long[] now = counters();
        for (int i = 0; i < now.length; i++) idle.counterDelta[idle.markState][i] += now[i] - idle.counterMark[i];
        idle.markState = -1;
    }

    /** Sets the master switch and re-runs the tracker arming check, as a boot with that config would. */
    private static void setEnabled(Idle idle, boolean on) throws IllegalAccessException {
        idle.enabledField.setBoolean(null, on);
        ThermalEntityTracker.onSnapshotPublished(idle.server, ThermalRegistry.current());
    }

    private static void restore(Idle idle) {
        if (idle.restored) return;
        idle.restored = true;
        try {
            idle.enabledField.setBoolean(null, idle.original);
            ThermalEntityTracker.onSnapshotPublished(idle.server, ThermalRegistry.current());
            row("GT1-lite restored temperature.enabled=" + TemperatureGate.enabled() + ", tracker armed=" + ThermalEntityTracker.isArmed());
        } catch (Throwable t) {
            LOG.error(TAG + "GT1-lite could not restore the switch", t);
            idle.fails.add("restore failed: " + t);
        }
    }

    private static void report(Idle idle) {
        Stats en = Stats.of(idle.samples[1], idle.sampleCount[1]);
        Stats dis = Stats.of(idle.samples[0], idle.sampleCount[0]);
        row(Stats.HEADER);
        row(en.line("enabled"));
        row(dis.line("disabled"));
        double dMean = en.mean - dis.mean;
        double dP95 = en.p95 - dis.p95;
        double dP50 = en.p50 - dis.p50;
        double dTrim = en.trimmedMean - dis.trimmedMean;
        double seDiff = Math.sqrt(en.sem * en.sem + dis.sem * dis.sem);
        row(String.format("GT1-lite difference (enabled - disabled): mean %+.4f ms, p95 %+.4f ms, p50 %+.4f ms, trimmed mean (top 1%% dropped) %+.4f ms;"
                + " standard error of the mean difference %.4f ms", dMean, dP95, dP50, dTrim, seDiff));
        String verdictMean = Math.abs(dMean) < IDLE_BUDGET_MS ? "within" : "OVER";
        String verdictP95 = Math.abs(dP95) < IDLE_BUDGET_MS ? "within" : "OVER";
        String resolution = 2 * seDiff < IDLE_BUDGET_MS ? "resolvable (2*SE < budget)" : "NOT resolvable at this sample size (2*SE >= budget)";
        row(String.format("GT1-lite vs budget %.3f ms: mean difference %s budget, p95 difference %s budget; measurement %s",
                IDLE_BUDGET_MS, verdictMean, verdictP95, resolution));
        StringBuilder blocks = new StringBuilder("GT1-lite per-block mean ms:");
        for (int b = 0; b < ORDER.length; b++) {
            idle.blockMeanMs[b] = idle.blockN[b] == 0 ? Double.NaN : idle.blockSum[b] / (double) idle.blockN[b] / 1.0e6;
            blocks.append(String.format(" %s%d=%.4f(n=%d)", ORDER[b] ? "E" : "D", b, idle.blockMeanMs[b], idle.blockN[b]));
        }
        row(blocks.toString());
        // paired estimate: per EDDE quad, (E_first + E_last)/2 - (D_second + D_third)/2
        int quads = ORDER.length / 4;
        double[] qd = new double[quads];
        double qsum = 0;
        StringBuilder qs = new StringBuilder();
        for (int q = 0; q < quads; q++) {
            int b = q * 4;
            qd[q] = (idle.blockMeanMs[b] + idle.blockMeanMs[b + 3]) / 2.0 - (idle.blockMeanMs[b + 1] + idle.blockMeanMs[b + 2]) / 2.0;
            qsum += qd[q];
            qs.append(String.format(" %+.4f", qd[q]));
        }
        double qmean = qsum / quads;
        double qvar = 0;
        for (double d : qd) qvar += (d - qmean) * (d - qmean);
        double qse = quads > 1 ? Math.sqrt(qvar / (quads - 1)) / Math.sqrt(quads) : Double.NaN;
        double[] qsorted = Arrays.copyOf(qd, quads);
        Arrays.sort(qsorted);
        row(String.format("GT1-lite paired per-quad mean difference (enabled - disabled, drift-cancelled within each EDDE quad): mean %+.4f ms,"
                + " median %+.4f ms, SE %.4f ms over %d quads; quads:%s", qmean, quads % 2 == 1 ? qsorted[quads / 2]
                : (qsorted[quads / 2 - 1] + qsorted[quads / 2]) / 2.0, qse, quads, qs));
        row(String.format("GT1-lite paired estimate vs budget %.3f ms: %s; %s", IDLE_BUDGET_MS,
                Math.abs(qmean) < IDLE_BUDGET_MS ? "within budget" : "OVER budget",
                2 * qse < IDLE_BUDGET_MS ? "resolvable (2*SE < budget)" : "NOT resolvable (2*SE >= budget)"));
        String[] names = {"queries", "builds", "trackerProbes", "probeCellReads", "ledgerRecords"};
        for (int s = 1; s >= 0; s--) {
            StringBuilder c = new StringBuilder("GT1-lite counters over the ").append(s == 1 ? "enabled" : "disabled").append(" blocks:");
            for (int i = 0; i < names.length; i++) c.append(' ').append(names[i]).append('=').append(idle.counterDelta[s][i]);
            row(c.toString());
        }
        int members = 0;
        for (ServerLevel l : idle.server.getAllLevels()) members += ThermalEntityTracker.memberCount(l);
        row("GT1-lite after: tracker members total=" + members + ", tracker armed=" + ThermalEntityTracker.isArmed());

        int perState = (ORDER.length / 2) * MEASURE_TICKS;
        if (en.n != perState || dis.n != perState) {
            idle.fails.add("sample counts " + en.n + " / " + dis.n + " != " + perState);
        }
        for (int s = 0; s < 2; s++) {
            if (idle.counterDelta[s][0] != 0) idle.fails.add((s == 1 ? "enabled" : "disabled") + " queries = " + idle.counterDelta[s][0] + " (expected 0)");
            if (idle.counterDelta[s][2] != 0) idle.fails.add((s == 1 ? "enabled" : "disabled") + " trackerProbes = " + idle.counterDelta[s][2] + " (expected 0)");
            if (idle.counterDelta[s][3] != 0) idle.fails.add((s == 1 ? "enabled" : "disabled") + " probeCellReads = " + idle.counterDelta[s][3] + " (expected 0)");
            if (idle.counterDelta[s][1] != 0) idle.fails.add((s == 1 ? "enabled" : "disabled") + " builds = " + idle.counterDelta[s][1] + " (expected 0)");
        }
        if (members != 0) idle.fails.add("tracker members after idle = " + members + " (expected 0)");
        if (TemperatureGate.enabled() != idle.original) idle.fails.add("switch not restored");
    }

    /** E D D E repeated: {@code blocks / 4} quads. */
    private static boolean[] quadOrder(int blocks) {
        boolean[] o = new boolean[blocks];
        for (int i = 0; i < blocks; i++) {
            int q = i % 4;
            o[i] = q == 0 || q == 3;
        }
        return o;
    }

    private static String orderString() {
        StringBuilder sb = new StringBuilder();
        for (boolean b : ORDER) sb.append(b ? 'E' : 'D');
        return sb.toString();
    }

    /** Tick-time statistics in milliseconds. */
    private static final class Stats {
        static final String HEADER = TAG + String.format("%-9s %5s %9s %9s %9s %9s %9s %9s %9s %9s",
                "state", "n", "mean ms", "trim ms", "p50 ms", "p95 ms", "p99 ms", "max ms", "sd ms", "sem ms");
        int n;
        double mean;
        double trimmedMean;
        double p50;
        double p95;
        double p99;
        double max;
        double sd;
        double sem;

        static Stats of(long[] ns, int count) {
            Stats s = new Stats();
            s.n = count;
            if (count == 0) return s;
            double[] ms = new double[count];
            double sum = 0;
            for (int i = 0; i < count; i++) {
                ms[i] = ns[i] / 1.0e6;
                sum += ms[i];
            }
            s.mean = sum / count;
            double var = 0;
            for (double v : ms) var += (v - s.mean) * (v - s.mean);
            s.sd = count > 1 ? Math.sqrt(var / (count - 1)) : 0;
            s.sem = s.sd / Math.sqrt(count);
            double[] sorted = Arrays.copyOf(ms, count);
            Arrays.sort(sorted);
            s.p50 = pct(sorted, 0.50);
            s.p95 = pct(sorted, 0.95);
            s.p99 = pct(sorted, 0.99);
            s.max = sorted[count - 1];
            int keep = Math.max(1, (int) Math.floor(count * 0.99));
            double tsum = 0;
            for (int i = 0; i < keep; i++) tsum += sorted[i];
            s.trimmedMean = tsum / keep;
            return s;
        }

        String line(String state) {
            return TAG + String.format("%-9s %5d %9.4f %9.4f %9.4f %9.4f %9.4f %9.4f %9.4f %9.4f",
                    state, n, mean, trimmedMean, p50, p95, p99, max, sd, sem);
        }
    }

    private static double pct(double[] sorted, double p) {
        if (sorted.length == 0) return 0;
        int idx = (int) Math.ceil(p * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, idx))];
    }

    // ================================================================== (b) rebuild cost

    @GameTest(template = "empty", batch = BATCH_REBUILD, timeoutTicks = 400)
    public static void wf3_rebuild_cost(final GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        MinecraftServer server = level.getServer();
        List<String> fails = new ArrayList<>();
        try {
            if (!server.isSameThread()) fails.add("test body is not on the server thread");
            if (ThermalRegistry.current() == null) fails.add("no thermal snapshot published");
            if (fails.isEmpty()) measureRebuilds(server, fails);
        } catch (Throwable t) {
            LOG.error(TAG + "rebuild threw", t);
            fails.add("exception: " + t);
        }
        finishNow(helper, "rebuild", fails);
    }

    private static void measureRebuilds(MinecraftServer server, List<String> fails) {
        com.sun.management.ThreadMXBean mx = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long tid = Thread.currentThread().getId();
        int registryStates = Block.BLOCK_STATE_REGISTRY.size();
        int entities = 0;
        for (ServerLevel l : server.getAllLevels()) for (var ignored : l.getAllEntities()) entities++;

        double[] buildMs = new double[REBUILDS];
        long[] buildBytes = new long[REBUILDS];
        long gen0 = ThermalRegistry.generation();
        for (int i = 0; i < REBUILDS; i++) {
            long g = ThermalRegistry.generation();
            ThermalRegistry.requestRebuild();
            long a0 = mx.getThreadAllocatedBytes(tid);
            long t0 = System.nanoTime();
            ThermalRegistry.onServerTickStart(server);
            long t1 = System.nanoTime();
            long a1 = mx.getThreadAllocatedBytes(tid);
            buildMs[i] = (t1 - t0) / 1.0e6;
            buildBytes[i] = a1 - a0;
            if (ThermalRegistry.generation() != g + 1) {
                fails.add("build " + i + ": generation " + g + " -> " + ThermalRegistry.generation() + " (expected +1)");
                break;
            }
            if (ThermalRegistry.lastBuildTrigger() != ThermalRegistry.BuildTrigger.REQUEST) {
                fails.add("build " + i + ": last trigger " + ThermalRegistry.lastBuildTrigger() + " (expected REQUEST)");
            }
        }
        if (!ThermalRegistry.allBuildsOnServerThread()) fails.add("a build ran off the server thread");

        // tracker re-scan alone (re-arm + re-bucket every level's entities), same snapshot
        ThermalSnapshot snap = ThermalRegistry.current();
        double[] rescanMs = new double[REBUILDS];
        for (int i = 0; i < REBUILDS; i++) {
            long t0 = System.nanoTime();
            ThermalEntityTracker.onSnapshotPublished(server, snap);
            rescanMs[i] = (System.nanoTime() - t0) / 1.0e6;
        }

        StringBuilder each = new StringBuilder("rebuild each (ms):");
        for (double d : buildMs) each.append(String.format(" %.2f", d));
        row(String.format("rebuild: %d x (requestRebuild + ThermalRegistry.onServerTickStart on the server thread = table build + publish + tracker re-scan),"
                + " generation %d -> %d, entities loaded across levels=%d", REBUILDS, gen0, ThermalRegistry.generation(), entities));
        row(each.toString());
        row(msLine("rebuild total", buildMs));
        row(msLine("tracker re-scan only", rescanMs));
        double[] mb = new double[REBUILDS];
        for (int i = 0; i < REBUILDS; i++) mb[i] = buildBytes[i] / 1.0e6;
        double[] mbSorted = Arrays.copyOf(mb, mb.length);
        Arrays.sort(mbSorted);
        row(String.format("rebuild allocation per build (server thread, ThreadMXBean): p50 %.2f MB, p95 %.2f MB, min %.2f MB, max %.2f MB"
                + " (upper bound on what one snapshot retains; includes the build's garbage)", pct(mbSorted, 0.5), pct(mbSorted, 0.95), mbSorted[0], mbSorted[mbSorted.length - 1]));

        row(String.format("snapshot: BLOCK_STATE_REGISTRY states=%d, resolved present states (table = wake set)=%d, wake set=%d, ranged set=%d,"
                        + " receiver set=%d, fluids=%d, entity types=%d, maxRange=%d, hasEntitySources=%s, hasContactReceivers=%s",
                registryStates, snap.stateCount(), snap.wakeSetSize(), snap.rangedSetSize(), snap.receiverSetSize(),
                snap.fluidCount(), snap.entityCount(), snap.maxRange(), snap.hasEntitySources(), snap.hasContactReceivers()));
        retainedEstimate(snap);

        if (snap.stateCount() <= 0) fails.add("snapshot has no states");
        if (snap.wakeSetSize() != snap.stateCount()) fails.add("wake set != state count");
        if (snap.rangedSetSize() > snap.stateCount()) fails.add("ranged set larger than the table");
        if (snap.receiverSetSize() <= 0) fails.add("receiver set is empty (test receiver block not registered?)");
        if (snap.stateCount() > registryStates) fails.add("more table states than registry states");
    }

    private static String msLine(String what, double[] ms) {
        double[] s = Arrays.copyOf(ms, ms.length);
        Arrays.sort(s);
        double sum = 0;
        for (double d : ms) sum += d;
        return String.format("%s: n=%d p50 %.3f ms, p95 %.3f ms, min %.3f ms, max %.3f ms, mean %.3f ms",
                what, ms.length, pct(s, 0.5), pct(s, 0.95), s[0], s[s.length - 1], sum / ms.length);
    }

    /**
     * Retained size: there is no accessor, so this prints "unmeasured" plus a lower bound from the
     * backing-array lengths of the snapshot's hash structures (read by reflection; array header
     * 16 B, reference size from the JVM's UseCompressedOops), and the count of distinct value objects.
     */
    private static void retainedEstimate(ThermalSnapshot snap) {
        try {
            int ref = compressedOops() ? 4 : 8;
            long bytes = 0;
            StringBuilder parts = new StringBuilder();
            for (String name : new String[] {"table", "rangedSet", "receiverSet", "fluids", "entities"}) {
                Object coll = readField(snap, name);
                long b = 0;
                for (String arr : new String[] {"key", "value"}) {
                    Object a = readFieldOrNull(coll, arr);
                    if (a instanceof Object[] oa) b += align8(16L + (long) ref * oa.length);
                }
                bytes += b;
                parts.append(' ').append(name).append('=').append(b).append('B');
            }
            Object tableValues = readFieldOrNull(readField(snap, "table"), "value");
            int distinct = -1;
            Map<String, Integer> byClass = new TreeMap<>();
            if (tableValues instanceof Object[] vals) {
                Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
                for (Object v : vals) {
                    if (v != null && seen.add(v)) byClass.merge(v.getClass().getSimpleName(), 1, Integer::sum);
                }
                distinct = seen.size();
            }
            row("snapshot retained heap: UNMEASURED (no retained-size accessor; no heap dump taken)");
            row(String.format("snapshot backing-array lower bound: %d B (%.2f MB), %d-byte refs;%s", bytes, bytes / 1.0e6, ref, parts));
            row("snapshot distinct cell-value objects=" + distinct + " by class " + byClass + " (their own shallow sizes are not included above)");
        } catch (Throwable t) {
            row("snapshot retained heap: UNMEASURED; backing-array estimate failed: " + t);
        }
    }

    private static boolean compressedOops() {
        try {
            com.sun.management.HotSpotDiagnosticMXBean hs = ManagementFactory.getPlatformMXBean(com.sun.management.HotSpotDiagnosticMXBean.class);
            return Boolean.parseBoolean(hs.getVMOption("UseCompressedOops").getValue());
        } catch (Throwable t) {
            return true;
        }
    }

    private static long align8(long b) {
        return (b + 7) & ~7L;
    }

    private static Object readField(Object target, String name) throws ReflectiveOperationException {
        Object v = readFieldOrNull(target, name);
        if (v == null) throw new NoSuchFieldException(name + " on " + target.getClass().getName());
        return v;
    }

    private static Object readFieldOrNull(Object target, String name) throws ReflectiveOperationException {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
                // try the superclass
            }
        }
        return null;
    }

    // ================================================================== (d) network

    /**
     * Stage 1 is server-only: no channel in the {@code notminelegacy} namespace and no channel whose
     * path names temperature or thermal, in Forge's channel registry. The grep-level half of this check
     * (no network API use in the temperature package) is done outside the game and reported with it.
     */
    @GameTest(template = "empty", batch = BATCH_IDLE, timeoutTicks = 100)
    public static void wf3_network_no_new_channels(final GameTestHelper helper) {
        List<String> fails = new ArrayList<>();
        try {
            Set<ResourceLocation> channels = new TreeSet<>();
            for (Field f : NetworkRegistry.class.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) || !Map.class.isAssignableFrom(f.getType())) continue;
                f.setAccessible(true);
                Object m = f.get(null);
                if (!(m instanceof Map<?, ?> map)) continue;
                synchronized (map) {
                    for (Object k : map.keySet()) if (k instanceof ResourceLocation rl) channels.add(rl);
                }
            }
            Map<String, Integer> byNamespace = new TreeMap<>();
            List<String> nml = new ArrayList<>();
            List<String> thermal = new ArrayList<>();
            for (ResourceLocation rl : channels) {
                byNamespace.merge(rl.getNamespace(), 1, Integer::sum);
                if (rl.getNamespace().equals(NotMineLegacy.MODID)) nml.add(rl.toString());
                String p = rl.getPath();
                if (p.contains("temperature") || p.contains("thermal")) thermal.add(rl.toString());
            }
            row("network: Forge channel registry holds " + channels.size() + " channels; per namespace " + byNamespace);
            row("network: notminelegacy-namespace channels=" + nml + "; channels naming temperature/thermal=" + thermal);
            if (channels.isEmpty()) fails.add("could not read any channel from NetworkRegistry (reflection found none)");
            if (!nml.isEmpty()) fails.add("notminelegacy registers channels " + nml + " (Stage 1 expects none)");
            if (!thermal.isEmpty()) fails.add("temperature/thermal channels found: " + thermal);
        } catch (Throwable t) {
            LOG.error(TAG + "network threw", t);
            fails.add("exception: " + t);
        }
        sink ^= fails.size();
        finishNow(helper, "network", fails);
    }

    // ================================================================== harness

    private static void row(String s) {
        LOG.info(s.startsWith(TAG) ? s : TAG + s);
    }

    private static void failNow(GameTestHelper helper, String name, List<String> fails) {
        for (String f : fails) LOG.error(TAG + name + " FAILED check: " + f);
        helper.fail(name + ": " + String.join("; ", fails));
    }

    private static void finishNow(GameTestHelper helper, String name, List<String> fails) {
        if (fails.isEmpty()) {
            LOG.info(TAG + name + " ok");
            helper.succeed();
        } else {
            failNow(helper, name, fails);
        }
    }
}
