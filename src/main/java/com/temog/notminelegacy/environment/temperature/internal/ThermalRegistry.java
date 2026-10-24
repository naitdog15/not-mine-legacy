package com.temog.notminelegacy.environment.temperature.internal;

import com.mojang.logging.LogUtils;
import com.temog.notminelegacy.environment.temperature.ThermalSource;
import com.temog.notminelegacy.environment.temperature.ThermalSourceContributor;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraftforge.event.AddReloadListenerEvent;
import net.minecraftforge.event.TagsUpdatedEvent;
import net.minecraftforge.server.ServerLifecycleHooks;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;

/**
 * Not API. Holder of the published {@link ThermalSnapshot} and of everything that leads to a build
 * (v2.1 section 6.3):
 * <ul>
 *   <li>the volatile current snapshot and its {@code generation};</li>
 *   <li>the latest parse result from {@link ThermalReloadListener} (reload executor);</li>
 *   <li>the volatile {@code buildPending} (set on a server-data {@code TagsUpdatedEvent}) and
 *       {@code rebuildRequested} (set by {@code ThermalSources.requestRebuild()}) flags;</li>
 *   <li>the code-contributor list and its registration window (open from mod construction until the
 *       first build, then closed for the JVM, including across singleplayer world switches).</li>
 * </ul>
 * Every build runs on the server thread ({@link ThermalTableBuilder}), then publishes with one
 * volatile write and calls {@link ThermalEntityTracker#onSnapshotPublished}.
 *
 * <p>Generations are JVM-monotonic: they keep counting across server sessions, so a value cached
 * against one generation can never match a later session's table. {@link #generation()} answers 0
 * while no snapshot is published.
 *
 * <p>Owner: lane L3.
 */
public final class ThermalRegistry {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** The published table; null before the first build and after server stop. */
    @Nullable
    private static volatile ThermalSnapshot current;

    /** Latest parse from the reload executor. Replaced by every reload; never bound to a registry. */
    private static volatile ThermalParseResult latestParse = ThermalParseResult.EMPTY;

    /** A server-data load completed since the last build. */
    private static volatile boolean buildPending;

    /** {@link #requestRebuild()} was called since the last build. Read once per server tick. */
    private static volatile boolean rebuildRequested;

    /** Last generation handed to a published build (JVM-wide, never reset). Server thread only. */
    private static long lastGeneration;

    /** Contributor registration window. Guarded by {@link #REGISTRATION_LOCK} for writes. */
    private static volatile boolean registrationOpen = true;

    private static final Object REGISTRATION_LOCK = new Object();

    /** Registered contributors, in registration order (the build sorts them). Guarded by {@link #REGISTRATION_LOCK}. */
    private static final List<ThermalSourceContributor> CONTRIBUTORS = new ArrayList<>();

    // Build provenance for GT4 (RECONCILIATION-WF2 R-2). Written on the server thread; volatile so a
    // gametest or command thread reading them sees the latest values.
    @Nullable
    private static volatile BuildTrigger firstTrigger;
    @Nullable
    private static volatile BuildTrigger lastTrigger;
    private static volatile boolean allOnServerThread = true;

    private ThermalRegistry() {}

    // ------------------------------------------------------------------ lookups (any thread; identity probes)

    /** The published snapshot, or null before the first build and after server stop. One volatile read. */
    @Nullable
    public static ThermalSnapshot current() {
        return current;
    }

    /** Generation of the published snapshot; 0 before the first build. */
    public static long generation() {
        ThermalSnapshot s = current;
        return s == null ? 0L : s.generation();
    }

    /** {@code current().staticSource(state)}, or null without a snapshot. */
    @Nullable
    public static ThermalSource forState(BlockState state) {
        ThermalSnapshot s = current;
        return s == null ? null : s.staticSource(state);
    }

    @Nullable
    public static ThermalSource forFluid(Fluid fluid) {
        ThermalSnapshot s = current;
        return s == null ? null : s.forFluid(fluid);
    }

    @Nullable
    public static ThermalSource forEntity(EntityType<?> type) {
        ThermalSnapshot s = current;
        return s == null ? null : s.forEntity(type);
    }

    /** {@code current().isWakeState(state)}, or false without a snapshot. */
    public static boolean isWakeState(BlockState state) {
        ThermalSnapshot s = current;
        return s != null && s.isWakeState(state);
    }

    // ------------------------------------------------------------------ registration and requests

    /**
     * Adds a code contributor while registration is open. A duplicate id, or a call after the first
     * build, WARNs once and is ignored. The caller has already rejected null.
     */
    public static void registerContributor(ThermalSourceContributor contributor) {
        ResourceLocation id = contributor.id();
        synchronized (REGISTRATION_LOCK) {
            if (!registrationOpen) {
                LOGGER.warn("[NML/temperature] Thermal source contributor {} registered after the first table build; ignored. Register from mod construction.", id);
                return;
            }
            if (id == null) {
                LOGGER.warn("[NML/temperature] Thermal source contributor {} has a null id; ignored.", contributor.getClass().getName());
                return;
            }
            if (contributor == FluidTypeFallbackContributor.INSTANCE) {
                LOGGER.warn("[NML/temperature] The internal FluidType fallback contributor is always applied last; explicit registration ignored.");
                return;
            }
            for (ThermalSourceContributor c : CONTRIBUTORS) {
                if (id.equals(c.id())) {
                    LOGGER.warn("[NML/temperature] Duplicate thermal source contributor id {} ({}); ignored.", id, contributor.getClass().getName());
                    return;
                }
            }
            CONTRIBUTORS.add(contributor);
        }
    }

    /** Whether {@link #registerContributor} still accepts contributors. */
    public static boolean isRegistrationOpen() {
        return registrationOpen;
    }

    /** Sets the volatile {@code rebuildRequested}; the build runs on the next server tick START. Any thread. */
    public static void requestRebuild() {
        rebuildRequested = true;
    }

    /** Whether a datapack load has completed since the last build (debug/GT4). */
    public static boolean isBuildPending() {
        return buildPending;
    }

    /** What started a build (GT4; RECONCILIATION-WF2 R-2). */
    public enum BuildTrigger {
        /** {@code ServerAboutToStartEvent} with {@code buildPending} (the initial datapack load). */
        SERVER_ABOUT_TO_START,
        /** A server-thread {@code TagsUpdatedEvent} with cause {@code SERVER_DATA_LOAD} ({@code /reload}). */
        RELOAD,
        /** {@code ServerTickEvent} START with {@code rebuildRequested} ({@code requestRebuild()}). */
        REQUEST
    }

    /**
     * The trigger of the first build of the current server session, or null before it. Reset on
     * {@code ServerStoppedEvent}. GT4 asserts it is {@link BuildTrigger#SERVER_ABOUT_TO_START}.
     */
    @Nullable
    public static BuildTrigger firstBuildTrigger() {
        return firstTrigger;
    }

    /** The trigger of the most recent build of this session, or null before the first. */
    @Nullable
    public static BuildTrigger lastBuildTrigger() {
        return lastTrigger;
    }

    /**
     * Whether every build of this session ran on the server thread (each build checks
     * {@code server.isSameThread()} and clears this flag on a miss, with one WARN). True before the
     * first build. Reset on {@code ServerStoppedEvent}. GT4 asserts it.
     */
    public static boolean allBuildsOnServerThread() {
        return allOnServerThread;
    }

    /** Stores the parse result of the latest reload (called from the reload executor; touches no registry). */
    public static void acceptParse(ThermalParseResult parsed) {
        latestParse = parsed == null ? ThermalParseResult.EMPTY : parsed;
    }

    // ------------------------------------------------------------------ lifecycle delegates (ThermalLifecycleEvents)

    /** {@code AddReloadListenerEvent}: registers one {@link ThermalReloadListener}. */
    public static void onAddReloadListener(AddReloadListenerEvent event) {
        event.addListener(new ThermalReloadListener());
    }

    /**
     * {@code TagsUpdatedEvent}: returns unless the cause is {@code SERVER_DATA_LOAD}; sets
     * {@code buildPending}; builds now only when a current server exists and this is its thread
     * (the {@code /reload} path). The initial load runs inside {@code WorldLoader} before any server
     * thread exists, and is built on {@link #onServerAboutToStart}.
     */
    public static void onTagsUpdated(TagsUpdatedEvent event) {
        if (event.getUpdateCause() != TagsUpdatedEvent.UpdateCause.SERVER_DATA_LOAD) return;
        buildPending = true;
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server != null && server.isSameThread()) {
            build(server, BuildTrigger.RELOAD);
        }
    }

    /**
     * {@code ServerAboutToStartEvent} (server thread, before {@code loadLevel}): closes contributor
     * registration and builds if {@code buildPending}. Runs after
     * {@link TemperatureGate#refreshFromConfig()} and {@link AmbientProviders#onServerAboutToStart}.
     *
     * <p>Also builds when no snapshot is published yet, so every session's first build happens here
     * even if a stale flag reset raced the previous session's stop.
     */
    public static void onServerAboutToStart(MinecraftServer server) {
        closeRegistration();
        if (buildPending || current == null) {
            build(server, BuildTrigger.SERVER_ABOUT_TO_START);
        }
    }

    /** {@code ServerTickEvent} START: builds if {@code rebuildRequested}. One volatile read per tick. */
    public static void onServerTickStart(MinecraftServer server) {
        if (rebuildRequested) {
            build(server, BuildTrigger.REQUEST);
        }
    }

    /** {@code ServerStoppedEvent}: drops the snapshot and the pending flags. Registration stays closed. */
    public static void onServerStopped() {
        current = null;
        buildPending = false;
        rebuildRequested = false;
        firstTrigger = null;
        lastTrigger = null;
        allOnServerThread = true;
    }

    // ------------------------------------------------------------------ build + publish

    private static void closeRegistration() {
        if (!registrationOpen) return;
        synchronized (REGISTRATION_LOCK) {
            registrationOpen = false;
        }
    }

    private static List<ThermalSourceContributor> contributorsCopy() {
        synchronized (REGISTRATION_LOCK) {
            return List.copyOf(CONTRIBUTORS);
        }
    }

    /**
     * Builds and publishes one snapshot. Server thread only: an off-thread call clears
     * {@link #allBuildsOnServerThread()}, WARNs once and defers the build to the next server tick.
     * A failing build logs one ERROR and keeps the previous snapshot.
     */
    private static void build(MinecraftServer server, BuildTrigger trigger) {
        if (!server.isSameThread()) {
            allOnServerThread = false;
            TemperatureGate.warnOnce("registry.offThreadBuild",
                    "Thermal table build requested off the server thread ({}); deferred to the next server tick",
                    Thread.currentThread().getName());
            rebuildRequested = true;
            return;
        }
        closeRegistration();
        buildPending = false;
        rebuildRequested = false;

        long generation = lastGeneration + 1;
        long start = System.nanoTime();
        ThermalSnapshot snapshot;
        try {
            snapshot = ThermalTableBuilder.build(server, latestParse, contributorsCopy(), generation);
        } catch (RuntimeException e) {
            LOGGER.error("[NML/temperature] Thermal table build failed ({}); keeping the previous table", trigger, e);
            return;
        }
        if (snapshot == null) return;

        lastGeneration = generation;
        current = snapshot;
        if (firstTrigger == null) firstTrigger = trigger;
        lastTrigger = trigger;
        if (TemperatureCounters.COUNTERS) TemperatureCounters.builds++;

        LOGGER.info("[NML/temperature] Thermal table built: generation {} ({}), {} states (ranged {}, receivers {}), {} fluids, {} entity types, maxRange {}, {} dimension / {} biome climates, {} ms",
                generation, trigger, snapshot.stateCount(), snapshot.rangedSetSize(), snapshot.receiverSetSize(),
                snapshot.fluidCount(), snapshot.entityCount(), snapshot.maxRange(),
                snapshot.climate().dimensionCount(), snapshot.climate().biomeCount(),
                (System.nanoTime() - start) / 1_000_000L);

        try {
            ThermalEntityTracker.onSnapshotPublished(server, snapshot);
        } catch (RuntimeException e) {
            LOGGER.error("[NML/temperature] Entity tracker refresh failed after build {}", generation, e);
        }
    }
}
