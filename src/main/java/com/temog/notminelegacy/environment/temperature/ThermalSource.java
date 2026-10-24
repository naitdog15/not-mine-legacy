package com.temog.notminelegacy.environment.temperature;

import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;

import javax.annotation.Nullable;
import java.util.Objects;

/**
 * Immutable, shared descriptor of one thermal source: a signed TU delta, a reach and the faces it
 * emits through. Instances are built once (at table build, or as precomputed constants inside a
 * {@link ThermalEmitter}) and handed out as-is on the hot path, so queries never allocate.
 *
 * <p>A final class with a {@link Builder} rather than a record: a public record's canonical
 * constructor is positional, so adding a field later would break every caller.
 *
 * <p>Face mask bits follow {@link Direction#get3DDataValue()}: bit 0 DOWN, 1 UP, 2 NORTH, 3 SOUTH,
 * 4 WEST, 5 EAST (the same order as {@link Direction#values()}).
 *
 * <p>Identity semantics: {@code equals} is not overridden. Two separately built sources with the
 * same values are distinct objects.
 */
public final class ThermalSource {

    /** Pre-apply fluid-amount scaling at build (one shared instance per amount). Other bits are reserved. */
    public static final int FLAG_SCALE_WITH_FLUID_AMOUNT = 1;

    /** Every face. */
    public static final int ALL_FACES = 0x3F;
    /** Largest legal {@link #range()}. */
    public static final int MAX_RANGE = 4;
    /** Largest legal {@code |strength|}. */
    public static final float MAX_STRENGTH = 16.0F;

    private static final int KNOWN_FLAGS = FLAG_SCALE_WITH_FLUID_AMOUNT;

    private final ResourceLocation id;
    private final float strength;
    private final int range;
    private final int faceMask;
    private final int flags;

    private ThermalSource(ResourceLocation id, float strength, int range, int faceMask, int flags) {
        this.id = id;
        this.strength = strength;
        this.range = range;
        this.faceMask = faceMask;
        this.flags = flags;
    }

    /** Starts a builder. Defaults: strength 0, range 0 (contact-only), all faces, no flags. */
    public static Builder builder(ResourceLocation id) {
        return new Builder(id);
    }

    /** Provenance id (debug command, dominant-source reporting). */
    public ResourceLocation id() {
        return id;
    }

    /** Signed TU delta at contact. Finite, {@code |s| <= 16}. */
    public float strength() {
        return strength;
    }

    /** Greatest distance with a non-zero effect; 0 = contact-only; at most {@value #MAX_RANGE}. */
    public int range() {
        return range;
    }

    /** 6-bit mask of emission directions; {@link #ALL_FACES} = all; never 0. */
    public int faceMask() {
        return faceMask;
    }

    public int flags() {
        return flags;
    }

    /**
     * Whether this source emits toward a target along {@code emissionDirection} (the direction
     * from the source toward the target). Null (own cell, ranged cells) always answers true.
     */
    public boolean emitsToward(@Nullable Direction emissionDirection) {
        return emissionDirection == null || (faceMask & bit(emissionDirection)) != 0;
    }

    /**
     * Strength seen at Chebyshev distance {@code d}: full strength for {@code d <= 1};
     * {@code strength * (range - d + 1) / range} for {@code 1 < d <= range}; else 0.
     * A range-2 source of 3.0 gives 3.0 at d 1 and 1.5 at d 2.
     */
    public float atDistance(int d) {
        if (d <= 1) return strength;
        if (d > range) return 0.0F;
        return strength * (range - d + 1) / range;
    }

    @Override
    public String toString() {
        return "ThermalSource[" + id + ", strength=" + strength + ", range=" + range
                + ", faceMask=0x" + Integer.toHexString(faceMask) + ", flags=" + flags + "]";
    }

    /** Face-mask bit for one direction. */
    public static int bit(Direction direction) {
        return 1 << direction.get3DDataValue();
    }

    /**
     * Validating builder. {@link #build()} throws {@link IllegalArgumentException} for a
     * non-finite or out-of-range strength, a range outside [0, 4], an empty face mask or an
     * unknown flag bit. The JSON loader catches that and skips the entry with one WARN.
     */
    public static final class Builder {

        private final ResourceLocation id;
        private float strength = 0.0F;
        private int range = 0;
        private int faceMask = ALL_FACES;
        private int flags = 0;

        private Builder(ResourceLocation id) {
            this.id = Objects.requireNonNull(id, "id");
        }

        public Builder strength(float strength) {
            this.strength = strength;
            return this;
        }

        public Builder range(int range) {
            this.range = range;
            return this;
        }

        /** Replaces the face mask with exactly these faces. No arguments gives an empty mask, which {@link #build()} rejects. */
        public Builder emitFaces(Direction... faces) {
            int mask = 0;
            for (Direction face : faces) {
                mask |= bit(Objects.requireNonNull(face, "face"));
            }
            this.faceMask = mask;
            return this;
        }

        public Builder flags(int flags) {
            this.flags = flags;
            return this;
        }

        public ThermalSource build() {
            if (!Float.isFinite(strength) || Math.abs(strength) > MAX_STRENGTH) {
                throw new IllegalArgumentException(id + ": strength must be finite and |s| <= " + MAX_STRENGTH + ", got " + strength);
            }
            if (range < 0 || range > MAX_RANGE) {
                throw new IllegalArgumentException(id + ": range must be in [0, " + MAX_RANGE + "], got " + range);
            }
            if ((faceMask & ALL_FACES) == 0) {
                throw new IllegalArgumentException(id + ": emit faces must not be empty");
            }
            if ((flags & ~KNOWN_FLAGS) != 0) {
                throw new IllegalArgumentException(id + ": unknown flag bits 0x" + Integer.toHexString(flags & ~KNOWN_FLAGS));
            }
            return new ThermalSource(id, strength, range, faceMask, flags);
        }
    }
}
