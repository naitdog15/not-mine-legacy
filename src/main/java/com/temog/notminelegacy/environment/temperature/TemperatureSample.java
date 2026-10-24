package com.temog.notminelegacy.environment.temperature;

import javax.annotation.Nullable;

/**
 * One full temperature read at a position, from {@link NmlTemperature#sample}. This is the only
 * allocating query; every other facade call returns a primitive or a shared {@link ThermalSource}.
 *
 * <p>Only NML constructs this record. Components may be added later; that breaks only code that
 * deconstructs it.
 *
 * @param biomeBase    the frozen vanilla base temperature (same bits as {@code EnvironmentSampler})
 * @param ambient      provider ambient; {@code NaN} when the column at the position is absent
 * @param localHeat    strongest positive local contribution, after falloff ({@code >= 0})
 * @param localCold    strongest negative local contribution, after falloff ({@code <= 0})
 * @param exposed      NML's heightmap exposure (nothing motion-blocking above), even when a
 *                     non-native provider supplied {@code ambient}
 * @param dominantHeat the source behind {@code localHeat}, or null if none
 * @param dominantCold the source behind {@code localCold}, or null if none
 * @param gameTime     {@code level.getGameTime()} when the sample was taken
 */
public record TemperatureSample(float biomeBase, float ambient, float localHeat, float localCold,
                                boolean exposed,
                                @Nullable ThermalSource dominantHeat, @Nullable ThermalSource dominantCold,
                                long gameTime) {

    /** Net local field: {@code localHeat + localCold}. */
    public float local() {
        return localHeat + localCold;
    }

    /** {@code ambient + local()}; {@code NaN} when ambient is {@code NaN}. */
    public float effective() {
        return ambient + local();
    }

    /** The value of one channel from this sample. Throws {@code NullPointerException} on null, as vanilla does. */
    public float get(TemperatureChannel channel) {
        return switch (channel) {
            case BIOME_BASE -> biomeBase;
            case AMBIENT -> ambient;
            case LOCAL -> local();
            case EFFECTIVE -> effective();
        };
    }
}
