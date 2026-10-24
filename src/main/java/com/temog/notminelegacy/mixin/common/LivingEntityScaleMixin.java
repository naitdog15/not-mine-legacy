package com.temog.notminelegacy.mixin.common;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.temog.notminelegacy.scale.NMLScale;

import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;

/**
 * Re-derives the hitbox when the {@code notminelegacy:scale} attribute changes. Vanilla 1.20.5
 * refreshes dimensions from its attribute-change hook; 1.20.1 has no such hook, so this watches the
 * value once per tick on both sides (the attribute is synced) and refreshes on a difference.
 */
@Mixin(LivingEntity.class)
public abstract class LivingEntityScaleMixin {

    @Unique
    private float nml$lastAttributeScale = 1.0F;

    @Shadow
    protected abstract float getStandingEyeHeight(Pose pose, EntityDimensions dimensions);

    /**
     * Scales the eye height with the hitbox for EVERY living entity. Many mobs return a constant from
     * {@code getStandingEyeHeight} (zombie, player...) that ignores the dimensions, so scaling only the
     * dimensions leaves their eyes outside a shrunk body. The original calculation is re-evaluated on
     * the un-scaled dimensions, then multiplied, which reproduces the default (height times 0.85)
     * exactly and scales the constants. Sleeping keeps its fixed 0.2 height, like vanilla.
     */
    @Inject(method = "getEyeHeight(Lnet/minecraft/world/entity/Pose;Lnet/minecraft/world/entity/EntityDimensions;)F",
            at = @At("RETURN"), cancellable = true)
    private void nml$scaleEyeHeight(Pose pose, EntityDimensions dimensions, CallbackInfoReturnable<Float> cir) {
        if (pose == Pose.SLEEPING) {
            return;
        }
        float factor = NMLScale.hitboxScale((LivingEntity) (Object) this);
        if (factor != 1.0F) {
            cir.setReturnValue(this.getStandingEyeHeight(pose, dimensions.scale(1.0F / factor)) * factor);
        }
    }

    @Inject(method = "tick", at = @At("TAIL"))
    private void nml$watchScaleAttribute(CallbackInfo ci) {
        LivingEntity self = (LivingEntity) (Object) this;
        float current = NMLScale.attributeFactor(self);
        if (current != this.nml$lastAttributeScale) {
            this.nml$lastAttributeScale = current;
            self.refreshDimensions();
        }
    }
}
