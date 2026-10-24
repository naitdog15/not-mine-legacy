package com.temog.notminelegacy.mixin.common;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.temog.notminelegacy.scale.NMLScale;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.animal.camel.Camel;
import net.minecraft.world.entity.animal.goat.Goat;

/**
 * A goat in its long-jump pose and a sitting camel return a fixed dimensions table scaled only by the
 * baby factor, skipping the super call that carries the hitbox scale. Every other pose does call
 * super and is already covered, so this scales ONLY the two poses that bypass it.
 */
@Mixin({Goat.class, Camel.class})
public abstract class PoseDimensionsScaleMixin {

    @Inject(method = "getDimensions(Lnet/minecraft/world/entity/Pose;)Lnet/minecraft/world/entity/EntityDimensions;",
            at = @At("RETURN"), cancellable = true)
    private void nml$scaleBypassedPose(Pose pose, CallbackInfoReturnable<EntityDimensions> cir) {
        // each species' bypassing pose only: a goat asked for SITTING (or a camel for LONG_JUMPING)
        // goes through super and is already scaled, so scaling it again would square the factor
        Entity self = (Entity) (Object) this;
        boolean bypassed = (self instanceof Goat && pose == Pose.LONG_JUMPING)
                || (self instanceof Camel && pose == Pose.SITTING);
        if (!bypassed) {
            return;
        }
        float factor = NMLScale.hitboxScale(self);
        if (factor != 1.0F) {
            cir.setReturnValue(cir.getReturnValue().scale(factor));
        }
    }
}
