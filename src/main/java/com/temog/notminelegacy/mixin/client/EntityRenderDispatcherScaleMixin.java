package com.temog.notminelegacy.mixin.client;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import com.mojang.blaze3d.vertex.PoseStack;
import com.temog.notminelegacy.client.ScaleRenderState;
import com.temog.notminelegacy.scale.NMLScale;

import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.LevelReader;

/**
 * Draws any entity at its render scale. By the time the dispatcher hands over to the renderer, the
 * pose stack is already translated to the entity's feet, so scaling there grows or shrinks the model
 * about its own base -- the same pivot vanilla 1.20.5 uses -- without touching the hitbox. One hook
 * covers living and non-living entities alike. The whole renderer call is scaled, so the nameplate
 * undoes the wrap itself ({@code EntityRendererNameTagScaleMixin}, via {@link ScaleRenderState}). The
 * shadow is drawn outside this call with a fixed radius, so its radius is scaled here instead; fire
 * is also outside the call and keeps following the real hitbox.
 */
@Mixin(EntityRenderDispatcher.class)
public abstract class EntityRenderDispatcherScaleMixin {

    @Shadow
    private static void renderShadow(PoseStack poseStack, MultiBufferSource buffer, Entity entity, float strength,
                                     float partialTick, LevelReader level, float radius) {
        throw new AssertionError();
    }

    /** Grows or shrinks the ground shadow with the entity's render scale (vanilla caps the radius at 32). */
    @Redirect(method = "render",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/entity/EntityRenderDispatcher;renderShadow(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/world/entity/Entity;FFLnet/minecraft/world/level/LevelReader;F)V"))
    private void nml$scaledShadow(PoseStack poseStack, MultiBufferSource buffer, Entity entity, float strength,
                                 float partialTick, LevelReader level, float radius) {
        renderShadow(poseStack, buffer, entity, strength, partialTick, level,
                Math.min(radius * NMLScale.renderScale(entity), 32.0F));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Redirect(method = "render",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/entity/EntityRenderer;render(Lnet/minecraft/world/entity/Entity;FFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V"))
    private void nml$renderScaled(EntityRenderer renderer, Entity entity, float yaw, float partialTick,
                                 PoseStack poseStack, MultiBufferSource buffer, int light) {
        float scale = NMLScale.renderScale(entity);
        if (scale == 1.0F) {
            renderer.render(entity, yaw, partialTick, poseStack, buffer, light);
            return;
        }

        float previousScale = ScaleRenderState.scale;
        float previousLift = ScaleRenderState.nameTagLift;
        ScaleRenderState.scale = scale;
        ScaleRenderState.nameTagLift = entity.getBbHeight() * (scale / NMLScale.hitboxScale(entity) - 1.0F);
        poseStack.pushPose();
        try {
            poseStack.scale(scale, scale, scale);
            renderer.render(entity, yaw, partialTick, poseStack, buffer, light);
        } finally {
            poseStack.popPose();
            ScaleRenderState.scale = previousScale;
            ScaleRenderState.nameTagLift = previousLift;
        }
    }
}
