package com.temog.notminelegacy.client;

/**
 * The render scale currently wrapped around an entity renderer, so a nameplate drawn inside that
 * renderer can undo the wrap (text must not grow with the model) and re-anchor itself at the
 * model's visual height. Client render thread only; set and restored by
 * {@code EntityRenderDispatcherScaleMixin} around each entity.
 */
public final class ScaleRenderState {

    /** Scale currently applied to the pose stack, 1.0 = none. */
    public static float scale = 1.0F;

    /** Extra world-space height to add to the nameplate anchor: hitbox height times (visual ratio - 1). */
    public static float nameTagLift = 0.0F;

    private ScaleRenderState() {}
}
