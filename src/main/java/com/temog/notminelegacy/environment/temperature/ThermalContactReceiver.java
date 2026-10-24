package com.temog.notminelegacy.environment.temperature;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

/**
 * Declarative block interface: "this block wants entity contact". Implemented by consumer blocks.
 *
 * <p>When {@link #acceptsContact} returns true, NML itself records the contact in its ledger and
 * calls {@code level.scheduleTick(pos, block, contactDelay(state))}. No consumer code runs from
 * the tracker, so contact can never cause a synchronous world write. The block then reads the
 * contact in its own tick with {@link ThermalContacts#read}.
 *
 * <p>Projectiles have no tracker: call {@link ThermalContacts#fromProjectile} from the block's
 * own {@code onProjectileHit}.
 */
public interface ThermalContactReceiver {

    /**
     * Pure and cheap: no world access, no NML calls.
     *
     * @param receiverFace the RECEIVER's touched face
     * @param contactBox   the 0.05-thick probe slab that touched this cell (for partial-shape tests)
     */
    default boolean acceptsContact(BlockState state, BlockPos pos, Direction receiverFace, AABB contactBox) {
        return true;
    }

    /** Delay, in ticks, of the tick NML schedules after recording an accepted contact. */
    default int contactDelay(BlockState state) {
        return 2;
    }
}
