package com.temog.notminelegacy.scale;

import com.temog.notminelegacy.scale.NMLAttributes;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;

/**
 * Universal entity scale, the 1.20.1 counterpart of the 1.20.5 {@code generic.scale} attribute.
 *
 * <p>Vanilla 1.20.5+ keeps scale as a {@code LivingEntity} attribute that multiplies the entity's
 * dimensions and its render size together. This keeps that model and extends it two ways:
 * <ul>
 *   <li><b>Every entity</b> (items, boats, projectiles, minecarts...) carries two synced, saved
 *       multipliers -- a <i>render</i> scale and a <i>hitbox</i> scale -- so a model can be resized
 *       without touching collision, or both together. 1.0 is the registered size.</li>
 *   <li><b>Living entities</b> additionally get the {@code notminelegacy:scale} attribute
 *       (default 1.0, 0.0625 to 16.0 like vanilla), which scales render AND hitbox on top of the two
 *       multipliers, so {@code /attribute} and attribute modifiers behave as they do in 1.20.5.</li>
 * </ul>
 *
 * <p>The two multipliers are stored in the entity's persistent data under {@link #NBT_KEY}
 * ({@code Render}/{@code Hitbox} floats, key absent at 1.0) so other modules can read them with no
 * class dependency on this one. That literal is the cross-mod contract with Building Bridges.
 */
public final class NMLScale {

    public static final String NBT_KEY = "notminelegacy_scale";
    public static final String NBT_RENDER = "Render";
    public static final String NBT_HITBOX = "Hitbox";

    /** Same bounds vanilla gives {@code generic.scale}. */
    public static final float MIN = 0.0625F;
    public static final float MAX = 16.0F;

    private NMLScale() {}

    /** The stored render multiplier (excludes the attribute). */
    public static float getRender(Entity entity) {
        return ((NMLScaleAccess) entity).nml$getRender();
    }

    /** The stored hitbox multiplier (excludes the attribute). */
    public static float getHitbox(Entity entity) {
        return ((NMLScaleAccess) entity).nml$getHitbox();
    }

    /** Attribute multiplier for living entities, 1.0 for everything else or before attributes exist. */
    public static float attributeFactor(Entity entity) {
        // dimensions are first read inside the entity constructor, before LivingEntity has built its
        // attribute map, hence the null check
        if (entity instanceof LivingEntity living && NMLAttributes.SCALE.isPresent()
                && living.getAttributes() != null) {
            AttributeInstance instance = living.getAttribute(NMLAttributes.SCALE.get());
            if (instance != null) {
                return clamp((float) instance.getValue());
            }
        }
        return 1.0F;
    }

    /** Final visual multiplier: stored render scale times the attribute. */
    public static float renderScale(Entity entity) {
        return getRender(entity) * attributeFactor(entity);
    }

    /** Final hitbox multiplier: stored hitbox scale times the attribute. */
    public static float hitboxScale(Entity entity) {
        return getHitbox(entity) * attributeFactor(entity);
    }

    /** Server side. Sets the render scale, and the hitbox scale too when {@code hitbox} is non-null. */
    public static void set(Entity entity, float render, Float hitbox) {
        float newRender = clamp(render);
        float newHitbox = hitbox == null ? getHitbox(entity) : clamp(hitbox);
        ((NMLScaleAccess) entity).nml$apply(newRender, newHitbox);
    }

    public static float clamp(float value) {
        if (Float.isNaN(value)) {
            return 1.0F;
        }
        return Math.max(MIN, Math.min(MAX, value));
    }
}
