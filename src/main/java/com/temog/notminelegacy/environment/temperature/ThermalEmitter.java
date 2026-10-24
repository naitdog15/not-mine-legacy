package com.temog.notminelegacy.environment.temperature;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;

import javax.annotation.Nullable;

/**
 * Block interface for dynamic thermal emission. An emitter always wins over table data for its
 * own block (this is how block-to-block transfer works).
 *
 * <p>Contract:
 * <ul>
 *   <li>Pure and cheap: no world writes, no scans, and no calls into {@link NmlTemperature} or
 *       {@link ThermalContacts}. Dev builds can assert this
 *       ({@code -Dnotminelegacy.temperature.assertEmitters=true}).</li>
 *   <li>Return shared, precomputed {@link ThermalSource} instances (for example one per visible
 *       step), so the hot path stays allocation-free and {@code faceSource} agrees with
 *       {@code faceContribution}.</li>
 *   <li><b>Null-direction rule:</b> a directional emitter must return null when
 *       {@code emissionDirection == null}. That excludes it only from the target's <i>own cell</i>
 *       and from <i>non-face ranged</i> cells. As a face neighbour of a target it is still asked
 *       with a real direction, so it contributes on its emitting faces through
 *       {@code faceContribution}/{@code faceSource} and through the face part of {@code local()},
 *       {@code localRanged()} and therefore {@code effective()}. An omnidirectional emitter may
 *       return a source for null, with {@code range >= 1} if it wants ranged reach.</li>
 *   <li><b>Chain decay rule:</b> a consumer that is also an emitter must emit strictly less than
 *       the input that holds it at its current level; a rest-state or locked consumer emits null.</li>
 * </ul>
 */
public interface ThermalEmitter {

    /**
     * @param emissionDirection the direction from this block toward the target; null for the
     *                          target's own cell and for ranged (non-face) cells
     * @return the source this state emits toward the target, or null for none
     */
    @Nullable
    ThermalSource thermalEmit(BlockState state, BlockGetter level, BlockPos pos, @Nullable Direction emissionDirection);

    /**
     * Evaluated ONCE per state at build. false => {@link #thermalEmit} returns null for every
     * direction and position, so the state is left out of the table and the wake set. Default true.
     */
    default boolean mayEmit(BlockState state) {
        return true;
    }
}
