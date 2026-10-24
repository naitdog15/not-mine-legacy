package com.temog.notminelegacy.scale;

/**
 * Duck interface mixed onto {@code net.minecraft.world.entity.Entity} by {@code EntityScaleMixin}, so
 * every entity -- living or not -- carries a render scale and a hitbox scale. Reach it only through
 * {@link NMLScale}.
 */
public interface NMLScaleAccess {

    /** Visual scale multiplier, 1.0 = unchanged. */
    float nml$getRender();

    /** Hitbox scale multiplier, 1.0 = unchanged. */
    float nml$getHitbox();

    /** Server side: stores both values (persisted + synced) and refreshes the hitbox. */
    void nml$apply(float render, float hitbox);
}
