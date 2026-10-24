package com.temog.notminelegacy.environment.temperature.internal;

import com.temog.notminelegacy.environment.temperature.ThermalSource;
import net.minecraft.core.BlockPos;

import javax.annotation.Nullable;

/**
 * Not API. The debug-only diagnostic result of {@link LocalField#diagnose}: everything the public
 * {@code TemperatureSample} carries, plus the two facts the debug command prints that the public
 * record deliberately does not expose (RECONCILIATION-WF2 S1-B):
 * <ul>
 *   <li>{@code depth}: the solid-roof depth of the native exposure read
 *       ({@link AmbientProviders#frameDepth()}, filled by lane L2);</li>
 *   <li>{@code dominantHeatPos} / {@code dominantColdPos}: the cell each dominant source was read
 *       from, under the same scan order and tie rule as {@code sample} (filled by lane L4).</li>
 * </ul>
 * The public {@code TemperatureSample} is unchanged. Only {@link LocalField} constructs this; the
 * debug command (lane L6) and tests read it. It may allocate freely (it is never on a hot path).
 *
 * @param biomeBase       the frozen vanilla base temperature
 * @param ambient         resolved-provider ambient; {@code NaN} when the column is absent
 * @param localHeat       strongest positive local contribution after falloff ({@code >= 0})
 * @param localCold       strongest negative local contribution after falloff ({@code <= 0})
 * @param exposed         NML's heightmap exposure
 * @param depth           solid-roof depth ({@code OCEAN_FLOOR} heightmap); 0 when exposed or the column is absent
 * @param dominantHeat    source behind {@code localHeat}, or null
 * @param dominantHeatPos immutable position of the cell {@code dominantHeat} was read from, or null
 * @param dominantCold    source behind {@code localCold}, or null
 * @param dominantColdPos immutable position of the cell {@code dominantCold} was read from, or null
 * @param radius          the ranged radius actually scanned ({@code min(requested, maxRange)}); 0 = contact scope
 * @param gameTime        {@code level.getGameTime()} at the read
 */
public record TemperatureDiagnostics(float biomeBase, float ambient, float localHeat, float localCold,
                                     boolean exposed, int depth,
                                     @Nullable ThermalSource dominantHeat, @Nullable BlockPos dominantHeatPos,
                                     @Nullable ThermalSource dominantCold, @Nullable BlockPos dominantColdPos,
                                     int radius, long gameTime) {

    /** Net local field: {@code localHeat + localCold}. */
    public float local() {
        return localHeat + localCold;
    }

    /** {@code ambient + local()}; {@code NaN} when ambient is {@code NaN}. */
    public float effective() {
        return ambient + local();
    }
}
