package com.temog.notminelegacy.environment.temperature.internal;

import com.mojang.logging.LogUtils;
import com.temog.notminelegacy.environment.temperature.AmbientTemperatureProvider;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import org.slf4j.Logger;

import java.util.HashMap;
import java.util.Map;

/**
 * Not API. The ambient provider registry (v2.1 section 3.2):
 * <ul>
 *   <li><b>Registration</b> is open from mod construction until the first build; a duplicate id
 *       WARNs and is ignored; there is no unregister. {@link NativeAmbientProvider#INSTANCE} is
 *       always present.</li>
 *   <li><b>Selection:</b> {@code temperature.ambientProvider} is resolved on
 *       {@code ServerAboutToStartEvent} into one volatile field; an unknown id logs one INFO line and
 *       selects native. Each query makes one virtual call on it; no chain.</li>
 *   <li><b>Re-entrancy guard:</b> a plain static flag (the facade gate guarantees the server
 *       thread). A nested {@code ambient}/{@code effective}/{@code read}/{@code sample} from inside a
 *       provider answers the native value and logs one WARN.</li>
 *   <li><b>Fault isolation:</b> a provider that throws is disabled for the server session after one
 *       WARN and native is used; reset on {@code ServerStoppedEvent}.</li>
 * </ul>
 * Every query method here is called only after the facade gate passed. Each answers {@code NaN}
 * when there is no snapshot ({@code ThermalRegistry.current() == null}).
 *
 * <p>Owner: lane L2.
 */
public final class AmbientProviders {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final Object LOCK = new Object();
    private static final Map<ResourceLocation, AmbientTemperatureProvider> PROVIDERS = new HashMap<>();

    static {
        PROVIDERS.put(NativeAmbientProvider.INSTANCE.id(), NativeAmbientProvider.INSTANCE);
    }

    /** Registration stays closed after the first server start (there is no re-open). */
    private static volatile boolean registrationOpen = true;

    /** The provider queries use; native until resolved, and after a fault. */
    private static volatile AmbientTemperatureProvider active = NativeAmbientProvider.INSTANCE;

    /** True when the configured (non-native) provider threw this session. */
    private static boolean faulted;

    /** The re-entrancy flag; server thread only. */
    private static boolean inProvider;

    private AmbientProviders() {}

    // ------------------------------------------------------------------ registration and lifecycle

    /** Adds a provider while registration is open. The caller has already rejected null. */
    public static void register(AmbientTemperatureProvider provider) {
        ResourceLocation id = provider.id();
        if (id == null) {
            LOGGER.warn("[NML/temperature] ambient provider {} has a null id; ignored", provider.getClass().getName());
            return;
        }
        synchronized (LOCK) {
            if (!registrationOpen) {
                LOGGER.warn("[NML/temperature] ambient provider registration is closed; {} ({}) ignored",
                        id, provider.getClass().getName());
                return;
            }
            if (PROVIDERS.containsKey(id)) {
                LOGGER.warn("[NML/temperature] duplicate ambient provider id {}; {} ignored",
                        id, provider.getClass().getName());
                return;
            }
            PROVIDERS.put(id, provider);
        }
    }

    /** Whether {@link #register} still accepts providers. */
    public static boolean isRegistrationOpen() {
        return registrationOpen;
    }

    /** {@code ServerAboutToStartEvent}: closes registration and resolves the configured provider id. */
    public static void onServerAboutToStart(MinecraftServer server) {
        AmbientTemperatureProvider chosen;
        ResourceLocation wanted = TemperatureConfig.ambientProviderId();
        synchronized (LOCK) {
            registrationOpen = false;
            chosen = PROVIDERS.get(wanted);
        }
        faulted = false;
        inProvider = false;
        if (chosen == null) {
            LOGGER.info("[NML/temperature] ambient provider {} is not registered; using {}",
                    wanted, NativeAmbientProvider.INSTANCE.id());
            chosen = NativeAmbientProvider.INSTANCE;
        }
        active = chosen;
    }

    /** {@code ServerStoppedEvent}: clears the provider fault state and the re-entrancy flag. */
    public static void onServerStopped() {
        faulted = false;
        inProvider = false;
        // Registration stays closed; the next ServerAboutToStart re-resolves the provider.
        active = NativeAmbientProvider.INSTANCE;
    }

    // ------------------------------------------------------------------ queries (gate already passed)

    /** The resolved provider's ambient, with the re-entrancy guard and fault isolation. */
    public static float ambient(ServerLevel level, BlockPos pos) {
        if (ThermalRegistry.current() == null) return Float.NaN;
        AmbientTemperatureProvider p = active;
        if (p == NativeAmbientProvider.INSTANCE) {
            return NativeAmbientProvider.compute(level, pos);
        }
        if (inProvider) {
            TemperatureGate.warnOnce("ambient.reentrant",
                    "ambient provider {} made a nested NML temperature query; answering native", p.id());
            return NativeAmbientProvider.compute(level, pos);
        }
        inProvider = true;
        try {
            return p.ambient(level, pos);
        } catch (Throwable t) {
            fault(p, t);
            return NativeAmbientProvider.compute(level, pos);
        } finally {
            inProvider = false;
        }
    }

    /** The native model, bypassing the provider (allowed from inside a provider). */
    public static float nativeAmbient(ServerLevel level, BlockPos pos) {
        return NativeAmbientProvider.compute(level, pos);
    }

    /**
     * Shared-frame ambient for {@code NmlTemperature.sample} and the debug command: the resolved
     * provider's ambient, and this frame's exposure and depth recorded for {@link #frameExposed()}
     * and {@link #frameDepth()}. Under the native provider the heightmaps are read once; under
     * another provider one extra exposure read is made.
     */
    public static float ambientFrame(ServerLevel level, BlockPos pos) {
        if (ThermalRegistry.current() == null) {
            NativeAmbientProvider.measureColumn(level, pos);
            return Float.NaN;
        }
        AmbientTemperatureProvider p = active;
        if (p == NativeAmbientProvider.INSTANCE) {
            return NativeAmbientProvider.computeFrame(level, pos);
        }
        float value;
        if (inProvider) {
            TemperatureGate.warnOnce("ambient.reentrant",
                    "ambient provider {} made a nested NML temperature query; answering native", p.id());
            value = NativeAmbientProvider.compute(level, pos);
        } else {
            inProvider = true;
            try {
                value = p.ambient(level, pos);
            } catch (Throwable t) {
                fault(p, t);
                value = NativeAmbientProvider.compute(level, pos);
            } finally {
                inProvider = false;
            }
        }
        // After the provider call: the provider may itself have used nativeAmbient, which never writes the scratch.
        NativeAmbientProvider.measureColumn(level, pos);
        return value;
    }

    /** Exposure of the last {@link #ambientFrame} call (NML's heightmap exposure); false if the column was absent. */
    public static boolean frameExposed() {
        return NativeAmbientProvider.lastExposed();
    }

    /** Solid-roof depth of the last {@link #ambientFrame} call; 0 if the column was absent. */
    public static int frameDepth() {
        return NativeAmbientProvider.lastDepth();
    }

    private static void fault(AmbientTemperatureProvider p, Throwable t) {
        faulted = true;
        active = NativeAmbientProvider.INSTANCE;
        LOGGER.warn("[NML/temperature] ambient provider {} threw; disabled for this session, using native",
                p.id(), t);
    }

    // ------------------------------------------------------------------ state (debug command, tests)

    /** True while a provider's {@code ambient} is running (the re-entrancy flag). */
    public static boolean isInProvider() {
        return inProvider;
    }

    /** Id of the provider queries use now (native until resolved, and after a fault). */
    public static ResourceLocation activeProviderId() {
        return active.id();
    }

    /** Whether the configured provider was disabled this session after throwing. */
    public static boolean isActiveProviderFaulted() {
        return faulted;
    }
}
