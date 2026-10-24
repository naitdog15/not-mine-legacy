package com.temog.notminelegacy.effect;

import java.util.function.Supplier;

/**
 * Lets a caller tell a status effect how much damage caused its application. Wrap the
 * {@code addEffect} call; an effect that cares (for example Mixed Blessings' Bleeding) reads
 * {@link #currentDamage()} while it is being added. Anything applied outside a wrapper (potions,
 * commands, other mods) sees {@link #NO_DAMAGE} and falls back to its own default.
 *
 * <p>The value is thread-local and strictly scoped to the wrapped call, restored on exit even if
 * the call throws, so it can never leak into an unrelated effect application. Nesting is allowed;
 * the innermost value wins and the outer one is restored afterwards. Server thread only in
 * practice; effects are applied there.
 */
public final class EffectApplyContext {

    /** Returned by {@link #currentDamage()} when no damage context is active. */
    public static final float NO_DAMAGE = -1F;

    private static final ThreadLocal<Float> DAMAGE = new ThreadLocal<>();

    private EffectApplyContext() {}

    /** Damage of the hit that is applying the effect, or {@link #NO_DAMAGE} outside a wrapper. */
    public static float currentDamage() {
        Float damage = DAMAGE.get();
        return damage == null ? NO_DAMAGE : damage;
    }

    /** Run {@code action} with {@code damage} visible to effects added inside it. */
    public static void withDamage(float damage, Runnable action) {
        Float previous = DAMAGE.get();
        DAMAGE.set(Float.isFinite(damage) && damage >= 0F ? damage : null);
        try {
            action.run();
        } finally {
            if (previous == null) DAMAGE.remove();
            else DAMAGE.set(previous);
        }
    }

    /** As {@link #withDamage(float, Runnable)}, returning the action's result. */
    public static <T> T withDamage(float damage, Supplier<T> action) {
        Float previous = DAMAGE.get();
        DAMAGE.set(Float.isFinite(damage) && damage >= 0F ? damage : null);
        try {
            return action.get();
        } finally {
            if (previous == null) DAMAGE.remove();
            else DAMAGE.set(previous);
        }
    }
}
