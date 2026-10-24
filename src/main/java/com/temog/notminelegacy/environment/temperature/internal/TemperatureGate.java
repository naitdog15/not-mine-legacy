package com.temog.notminelegacy.environment.temperature.internal;

import com.mojang.logging.LogUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LevelAccessor;
import org.slf4j.Logger;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Not API. The one entry gate every gated facade call starts with, plus the master enabled flag
 * and the per-session warn-once flags.
 *
 * <p>Gate: {@code level instanceof ServerLevel sl && sl.getServer().isSameThread()} and the kill
 * switch on. Because every gated path passes here first, every static mutable helper behind it
 * (provider re-entrancy flag, contact ledgers, entity tracker) is touched only on the server
 * thread, so plain fields are safe.
 *
 * <p>{@code biomeBase} is never gated.
 */
public final class TemperatureGate {

    private static final Logger LOGGER = LogUtils.getLogger();

    /**
     * Master switch, copied from {@code temperature.enabled} by {@link #refreshFromConfig()} on
     * {@code ServerAboutToStartEvent} (config is never read per query). True until then; nothing
     * is available before the first build anyway, because there is no snapshot.
     */
    private static volatile boolean enabled = true;

    /** Dev assertion that no NML query runs from inside a {@code ThermalEmitter} ({@code -Dnotminelegacy.temperature.assertEmitters=true}). */
    public static final boolean ASSERT_EMITTERS = Boolean.getBoolean("notminelegacy.temperature.assertEmitters");

    /** Set by the local-field code around an emitter call when {@link #ASSERT_EMITTERS} is on. Server thread only. */
    public static boolean insideEmitter;

    /** Warn-once keys for this server session. Concurrent because the off-thread warning fires off-thread. */
    private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();

    private static final String OFF_THREAD_KEY = "gate.offThread";

    private TemperatureGate() {}

    /**
     * True when a gated query may run: the switch is on, {@code level} is a {@link ServerLevel},
     * and the caller is on that server's thread. Logs one WARN per session for an off-thread
     * call on a server level. A client level fails silently (that is documented behaviour).
     */
    public static boolean pass(LevelAccessor level) {
        if (!enabled) return false;
        if (!(level instanceof ServerLevel sl)) return false;
        if (sl.getServer().isSameThread()) {
            if (ASSERT_EMITTERS && insideEmitter) {
                throw new IllegalStateException("NML temperature query from inside a ThermalEmitter");
            }
            return true;
        }
        warnOnce(OFF_THREAD_KEY, "NML temperature query from off the server thread ({}); answering unavailable",
                Thread.currentThread().getName());
        return false;
    }

    /**
     * Level-only check for {@code ThermalSources} lookups: the switch is on and {@code level} is a
     * {@link ServerLevel}. No thread compare (lookups are identity probes on an immutable snapshot).
     */
    public static boolean isServerLevel(LevelAccessor level) {
        return enabled && level instanceof ServerLevel;
    }

    public static boolean enabled() {
        return enabled;
    }

    /** Copies {@code temperature.enabled} from config. Called on {@code ServerAboutToStartEvent}. */
    public static void refreshFromConfig() {
        enabled = TemperatureConfig.isEnabled();
    }

    /**
     * Logs {@code message} at WARN the first time {@code key} is seen this session.
     *
     * @return true if this call logged
     */
    public static boolean warnOnce(String key, String message, Object... args) {
        if (!WARNED.add(key)) return false;
        LOGGER.warn("[NML/temperature] " + message, args);
        return true;
    }

    /** Clears every warn-once flag. Called on {@code ServerStoppedEvent}. */
    public static void resetSession() {
        WARNED.clear();
        insideEmitter = false;
    }
}
