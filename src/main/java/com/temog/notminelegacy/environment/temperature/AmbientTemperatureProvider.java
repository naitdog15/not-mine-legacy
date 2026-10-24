package com.temog.notminelegacy.environment.temperature;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;

/**
 * Replaces the AMBIENT channel only. Register with
 * {@link NmlTemperature#registerAmbientProvider} from mod construction until the first build; a
 * duplicate id WARNs and is ignored, and there is no unregister. Config
 * {@code temperature.ambientProvider} selects exactly one id (default {@code notminelegacy:native});
 * an unknown id logs INFO and selects native.
 *
 * <p>Dimension-scoped providers call {@link NmlTemperature#nativeAmbient} for levels they do not own.
 * A provider that throws is disabled for the rest of the server session after one WARN, and NML
 * falls back to native.
 */
public interface AmbientTemperatureProvider {

    ResourceLocation id();

    /**
     * Ambient ONLY, NML units. MUST NOT include any block/fluid/entity source. MUST NOT call any
     * {@link NmlTemperature} method except {@code nativeAmbient} and {@code biomeBase}. Server
     * thread only. May return {@code NaN} for "unavailable".
     */
    float ambient(Level level, BlockPos pos);
}
