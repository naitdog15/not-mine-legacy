package com.temog.notminelegacy.mixin.client;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.mojang.blaze3d.vertex.PoseStack;
import com.temog.notminelegacy.client.ScaleRenderState;

import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;

/**
 * Keeps a nameplate readable on a scaled entity. {@code EntityRendererNameTagScaleMixin}'s sibling
 * wraps the whole renderer call in the entity's render scale, which would otherwise enlarge the
 * text and, because the anchor is the hitbox height, misplace it. Here the wrap is undone for the
 * nameplate (the stack is divided by the same scale) and the anchor is lifted from the hitbox height
 * to the model's visual height.
 */
@Mixin(EntityRenderer.class)
public abstract class EntityRendererNameTagScaleMixin {

    @Inject(method = "renderNameTag", at = @At("HEAD"))
    private void nml$enterNameTag(Entity entity, Component name, PoseStack poseStack, MultiBufferSource buffer,
                                 int light, CallbackInfo ci) {
        float scale = ScaleRenderState.scale;
        if (scale != 1.0F) {
            poseStack.pushPose();
            poseStack.scale(1.0F / scale, 1.0F / scale, 1.0F / scale);
            poseStack.translate(0.0F, ScaleRenderState.nameTagLift, 0.0F);
        }
    }

    @Inject(method = "renderNameTag", at = @At("RETURN"))
    private void nml$leaveNameTag(Entity entity, Component name, PoseStack poseStack, MultiBufferSource buffer,
                                 int light, CallbackInfo ci) {
        if (ScaleRenderState.scale != 1.0F) {
            poseStack.popPose();
        }
    }
}
