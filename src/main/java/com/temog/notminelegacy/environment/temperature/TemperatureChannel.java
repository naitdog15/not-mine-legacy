package com.temog.notminelegacy.environment.temperature;

/**
 * The numeric temperature channels NML answers, all on the one NML thermal-unit (TU) scale: a
 * biome-equivalent gameplay index (snowy plains 0.0, plains 0.8, desert 2.0), not a physical
 * temperature.
 *
 * <p>Receiver contact ({@link ThermalContacts}) is deliberately <b>not</b> a channel and is never
 * part of {@link #EFFECTIVE}.
 *
 * <p>Availability is per channel: every channel except {@link #BIOME_BASE} answers {@code NaN}
 * when it is unavailable (client side, off the server thread, kill switch off, no snapshot yet).
 * Zero is never used to mean "unavailable".
 */
public enum TemperatureChannel {

    /** Exactly {@code level.getBiome(pos).value().getBaseTemperature()}; both sides, any thread, never gated. */
    BIOME_BASE,

    /** Provider-backed climate (native model by default). {@code NaN} when unavailable or the column is absent. */
    AMBIENT,

    /** Block/fluid thermal field: own cell plus the 6 faces, strongest per sign. {@code NaN} when unavailable. */
    LOCAL,

    /** {@code AMBIENT + LOCAL}; {@code NaN} if either operand is {@code NaN}. */
    EFFECTIVE
}
