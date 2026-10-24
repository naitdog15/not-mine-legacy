package com.temog.notminelegacy.environment.temperature;

import com.temog.notminelegacy.environment.temperature.internal.ContactLedger;
import com.temog.notminelegacy.environment.temperature.internal.TemperatureGate;
import com.temog.notminelegacy.environment.temperature.internal.ThermalEntityTracker;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;

import java.util.Objects;

/**
 * Receiver contact: transient entity-to-block contact, read only by
 * {@link ThermalContactReceiver} blocks in their own scheduled tick. <b>Not a channel</b> and never
 * part of {@link NmlTemperature#effective}.
 *
 * <p>NML's sparse tracker probes thermal entities (types with an entity source) every probe
 * interval and records each touched receiver face in a per-level ledger, then schedules the
 * receiver's tick. Heat and cold expire independently after {@link #ttlTicks()}. A missing entry
 * means "no contact", which is authoritative (for example after a restart).
 *
 * <p>Contact-polling rule: while a receiver's progress depends on a live contact it reschedules at
 * {@code ttlTicks() + 1} until {@link #read} returns 0 on that face, because an entity walking away
 * fires no block event.
 */
public final class ThermalContacts {

    private ThermalContacts() {}

    /**
     * The live contact on one face: live heat plus live cold. Non-destructive (several reads in one
     * tick agree). 0 when there is no live contact; {@code NaN} when unavailable (not a server level,
     * off the server thread, kill switch off).
     *
     * @param receiverFace the receiver's touched face (for an entity standing on top: {@code UP})
     */
    public static float read(Level level, BlockPos pos, Direction receiverFace) {
        Objects.requireNonNull(pos, "pos");
        Objects.requireNonNull(receiverFace, "receiverFace");
        return TemperatureGate.pass(Objects.requireNonNull(level, "level"))
                ? ContactLedger.read((ServerLevel) level, pos, receiverFace)
                : Float.NaN;
    }

    /** Contact lifetime in ticks: {@code 2 * probeInterval + 1} (11 by default). */
    public static int ttlTicks() {
        return ThermalEntityTracker.ttlTicks();
    }

    /**
     * Projectile contact. Forge 1.20.1 has no projectile tick hook that fits, so a receiver calls
     * this from its own {@code onProjectileHit}. NML resolves the projectile type's entity source,
     * records it on {@code hit.getDirection()} and schedules the receiver's tick. Does nothing when
     * unavailable or when the projectile type has no source.
     */
    public static void fromProjectile(Level level, BlockState state, BlockHitResult hit, Projectile p) {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(hit, "hit");
        Objects.requireNonNull(p, "projectile");
        if (TemperatureGate.pass(Objects.requireNonNull(level, "level"))) {
            ThermalEntityTracker.fromProjectile((ServerLevel) level, state, hit, p);
        }
    }
}
