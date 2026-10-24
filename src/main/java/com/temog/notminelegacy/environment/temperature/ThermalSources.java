package com.temog.notminelegacy.environment.temperature;

import com.temog.notminelegacy.environment.temperature.internal.TemperatureGate;
import com.temog.notminelegacy.environment.temperature.internal.ThermalRegistry;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;

import javax.annotation.Nullable;
import java.util.Objects;

/**
 * The thermal source registry: lookups into the current pre-resolved table, plus the two seams for
 * code registration ({@link #registerContributor}) and external rebuilds ({@link #requestRebuild}).
 *
 * <p>The table is built on the server thread after every datapack load from, in precedence order:
 * a {@link ThermalEmitter} block answering for itself; else the block-state entry; else the fluid
 * entry. Within each tier datapack JSON
 * ({@code data/<ns>/notminelegacy/thermal/sources/{blocks,fluids,entities}/*.json}) beats code
 * contributors, and the FluidType Kelvin-band fallback comes last. It is published as one
 * immutable snapshot, so every lookup here is one identity probe.
 *
 * <p>Lookups take a {@link LevelAccessor} and answer null/false unless it is a {@code ServerLevel}
 * and {@code temperature.enabled} is on. That rejects the client (in singleplayer the table is a
 * JVM static of the integrated server) and worldgen regions. They answer null/false before the
 * first build.
 */
public final class ThermalSources {

    private ThermalSources() {}

    /**
     * The STATIC table entry of {@code state} (block-state entry, else its fluid's entry, with
     * fluid-amount scaling pre-applied), or null. A {@link ThermalEmitter} state answers null here:
     * its emission is dynamic and is read through {@link NmlTemperature#faceSource}.
     */
    @Nullable
    public static ThermalSource forState(LevelAccessor level, BlockState state) {
        return TemperatureGate.isServerLevel(level) ? ThermalRegistry.forState(state) : null;
    }

    /** The entry of {@code fluid} (unscaled; every fluid of a {@code FluidType} shares it unless overridden), or null. */
    @Nullable
    public static ThermalSource forFluid(LevelAccessor level, Fluid fluid) {
        return TemperatureGate.isServerLevel(level) ? ThermalRegistry.forFluid(fluid) : null;
    }

    /** The contact source of an entity type (also used by {@link ThermalContacts#fromProjectile}), or null. */
    @Nullable
    public static ThermalSource forEntity(LevelAccessor level, EntityType<?> type) {
        return TemperatureGate.isServerLevel(level) ? ThermalRegistry.forEntity(type) : null;
    }

    /**
     * Whether {@code state} is in the wake set (any STATIC entry of any range, or an emitter state
     * whose {@link ThermalEmitter#mayEmit} is true). The fast reject for consumer
     * {@code updateShape}/{@code neighborChanged}: one identity probe. False when the kill switch
     * is off.
     */
    public static boolean isWakeState(LevelAccessor level, BlockState state) {
        return TemperatureGate.isServerLevel(level) && ThermalRegistry.isWakeState(state);
    }

    /** Bumped on every published build; 0 before the first. Takes no level. */
    public static long generation() {
        return ThermalRegistry.generation();
    }

    /**
     * Registers a code contributor. Accepted from mod construction until the first build; a
     * duplicate id, or a later call, WARNs once and is ignored.
     *
     * @throws NullPointerException if {@code c} is null
     */
    public static void registerContributor(ThermalSourceContributor c) {
        ThermalRegistry.registerContributor(Objects.requireNonNull(c, "contributor"));
    }

    /**
     * Asks for a rebuild on the next server tick (one volatile write; safe from any thread). For
     * external data that changed after a datapack load, for example an adapter's own reload.
     */
    public static void requestRebuild() {
        ThermalRegistry.requestRebuild();
    }
}
