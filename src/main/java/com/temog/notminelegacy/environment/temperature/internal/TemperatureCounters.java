package com.temog.notminelegacy.environment.temperature.internal;

import com.temog.notminelegacy.environment.temperature.gametest.ThermalTestContent;

/**
 * Not API. Dev/measurement counters for the temperature layer.
 *
 * <p>Guarded by {@code -Dnotminelegacy.temperature.counters=true}, <b>or</b> automatically on in
 * NML's own dev/gametest runs ({@link ThermalTestContent#enabled()}: not production and
 * {@code forge.enabledGameTestNamespaces} contains {@code notminelegacy}, which NML's
 * {@code build.gradle} sets for runClient, runServer and runGameTestServer). That lets GT5 and
 * GT15 assert counter values without a {@code build.gradle} edit (RECONCILIATION-WF2 L1-OPEN-1).
 * Callers write {@code if (TemperatureCounters.COUNTERS) TemperatureCounters.queries++;} — the
 * guard is a {@code static final} constant, so the JIT removes the whole statement when it is
 * false and production pays nothing.
 *
 * <p>The counters are plain {@code long}s: every increment site sits behind the server-thread gate
 * ({@link TemperatureGate}), so no atomics are needed. Builds also run on the server thread.
 */
public final class TemperatureCounters {

    /** The JVM system property that turns the counters on outside NML's own dev runs. */
    public static final String PROPERTY = "notminelegacy.temperature.counters";

    public static final boolean COUNTERS = Boolean.getBoolean(PROPERTY) || ThermalTestContent.enabled();

    /** Facade queries that passed the gate (ambient, local, face reads, sample). */
    public static long queries;
    /** Table builds published. */
    public static long builds;
    /** Thermal-entity probes run by the tracker. */
    public static long trackerProbes;
    /** Cell reads done by tracker probes (after the receiver-section pre-reject; GT15 expects 0). */
    public static long probeCellReads;
    /** Contacts written into a ledger. */
    public static long ledgerRecords;
    /**
     * Validation rejections that logged a WARN and skipped an entry: source/climate JSON at parse
     * (lanes L3 and L2, reload executor) and unknown property names/values at build (L3). Every
     * such WARN site increments this once, so GT14 can assert "skipped with one WARN" as a delta
     * (RECONCILIATION-WF2 R-3). The parse increments run on the reload executor; the server
     * thread reads them only after the reload future completed, which orders them.
     */
    public static long validationRejects;

    private TemperatureCounters() {}

    /** Zeroes every counter; called on {@code ServerStoppedEvent} and by tests. */
    public static void reset() {
        queries = 0;
        builds = 0;
        trackerProbes = 0;
        probeCellReads = 0;
        ledgerRecords = 0;
        validationRejects = 0;
    }

    /** One plain-text line for the debug command's {@code stats}. */
    public static String describe() {
        if (!COUNTERS) return "counters off (-D" + PROPERTY + "=true to enable)";
        return "queries=" + queries + " builds=" + builds + " trackerProbes=" + trackerProbes
                + " probeCellReads=" + probeCellReads + " ledgerRecords=" + ledgerRecords
                + " validationRejects=" + validationRejects;
    }
}
