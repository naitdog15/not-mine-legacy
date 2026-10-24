package com.temog.notminelegacy.environment.temperature.internal;

import com.temog.notminelegacy.NotMineLegacy;
import com.temog.notminelegacy.environment.temperature.ThermalSource;
import com.temog.notminelegacy.environment.temperature.ThermalSourceContributor;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.material.Fluid;
import net.minecraftforge.common.ForgeMod;
import net.minecraftforge.fluids.FluidType;

import javax.annotation.Nullable;
import java.util.List;

/**
 * Not API. The FluidType Kelvin-band fallback (v2.1 section 2.2), an internal contributor at
 * priority {@link Integer#MIN_VALUE} that also proves the contributor SPI. Each registered fluid
 * type other than the empty one ({@code ForgeMod.EMPTY_TYPE}, 0 K), with no entry yet, is banded by
 * its stateless {@code FluidType#getTemperature()} and the result applies to every fluid of that
 * type:
 *
 * <table>
 *   <tr><th>Band</th><th>Kelvin</th><th>Entry</th></tr>
 *   <tr><td>strong heat</td><td>&gt;= 1000</td><td>+2.5, contact-only</td></tr>
 *   <tr><td>medium heat</td><td>500 to 999</td><td>+1.0, contact-only</td></tr>
 *   <tr><td>neutral</td><td>274 to 499</td><td>none</td></tr>
 *   <tr><td>cooling</td><td>&lt;= 273</td><td>-0.5, contact-only</td></tr>
 * </table>
 *
 * <p>Runs once per fluid type at build, never per query. Vanilla lava and water have explicit
 * JSON entries, so the bands only affect modded fluids. A type counts as "already has an entry"
 * when any of its fluids has one from a higher tier (including a strength-0 removal entry); such a
 * type is skipped entirely.
 *
 * <p>Owner: lane L3.
 */
public final class FluidTypeFallbackContributor implements ThermalSourceContributor {

    public static final ResourceLocation ID = new ResourceLocation(NotMineLegacy.MODID, "fluid_type_fallback");

    public static final FluidTypeFallbackContributor INSTANCE = new FluidTypeFallbackContributor();

    /** Shared band instances (one each, so the hot path hands out the same object for every fluid of a band). */
    private static final ThermalSource STRONG_HEAT = ThermalSource.builder(new ResourceLocation(NotMineLegacy.MODID, "fluid_type_fallback/strong_heat"))
            .strength(2.5F).range(0).build();
    private static final ThermalSource MEDIUM_HEAT = ThermalSource.builder(new ResourceLocation(NotMineLegacy.MODID, "fluid_type_fallback/medium_heat"))
            .strength(1.0F).range(0).build();
    private static final ThermalSource COOLING = ThermalSource.builder(new ResourceLocation(NotMineLegacy.MODID, "fluid_type_fallback/cooling"))
            .strength(-0.5F).range(0).build();

    private FluidTypeFallbackContributor() {}

    @Override
    public ResourceLocation id() {
        return ID;
    }

    @Override
    public int priority() {
        return Integer.MIN_VALUE;
    }

    /** Bands every non-empty fluid type that has no entry yet. */
    @Override
    public void contribute(ThermalSourceContributor.Builder b) {
        FluidType empty = ForgeMod.EMPTY_TYPE.get();
        if (b instanceof ThermalTableBuilder.Sink sink) {
            for (FluidType type : sink.fluidTypes()) {
                if (type == empty || sink.fluidTypeHasEntry(type)) continue;
                ThermalSource band = band(type.getTemperature());
                if (band == null) continue;
                List<Fluid> fluids = sink.fluidsOf(type);
                if (!fluids.isEmpty()) b.fluid(fluids.get(0), band);
            }
            return;
        }
        // Any other Builder (not used by NML itself): band per type through the public SPI only.
        // Without a per-type entry check, b.fluid still fills only the fluids that are empty.
        ReferenceOpenHashSet<FluidType> seen = new ReferenceOpenHashSet<>();
        for (Fluid fluid : BuiltInRegistries.FLUID) {
            FluidType type = fluid.getFluidType();
            if (type == empty || !seen.add(type)) continue;
            ThermalSource band = band(type.getTemperature());
            if (band != null) b.fluid(fluid, band);
        }
    }

    /**
     * The pure band function, testable directly (GT3: 0, 273, 274, 499, 500, 999, 1000 K and the
     * default 300 K). Returns a shared instance, or null for the neutral band. The empty-fluid
     * exclusion happens in {@link #contribute}, not here.
     *
     * @param kelvin {@code FluidType#getTemperature()}
     */
    @Nullable
    public static ThermalSource band(int kelvin) {
        if (kelvin >= 1000) return STRONG_HEAT;
        if (kelvin >= 500) return MEDIUM_HEAT;
        if (kelvin <= 273) return COOLING;
        return null;
    }
}
