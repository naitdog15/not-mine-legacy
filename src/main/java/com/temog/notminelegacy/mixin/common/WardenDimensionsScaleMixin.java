package com.temog.notminelegacy.mixin.common;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.temog.notminelegacy.scale.NMLScale;

import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.monster.warden.Warden;

/**
 * While digging or emerging, a warden keeps its (already scaled) width but replaces the height with a
 * fixed 1.0, discarding the hitbox scale. This restores it: the buried height is 1.0 times the factor.
 */
@Mixin(Warden.class)
public abstract class WardenDimensionsScaleMixin {

    @Shadow
    protected abstract boolean isDiggingOrEmerging();

    @Inject(method = "getDimensions(Lnet/minecraft/world/entity/Pose;)Lnet/minecraft/world/entity/EntityDimensions;",
            at = @At("RETURN"), cancellable = true)
    private void nml$scaleBuriedHeight(Pose pose, CallbackInfoReturnable<EntityDimensions> cir) {
        float factor = NMLScale.hitboxScale((Warden) (Object) this);
        if (factor != 1.0F && this.isDiggingOrEmerging()) {
            EntityDimensions dimensions = cir.getReturnValue();
            cir.setReturnValue(EntityDimensions.fixed(dimensions.width, 1.0F * factor));
        }
    }
}
