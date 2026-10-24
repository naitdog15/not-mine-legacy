package com.temog.notminelegacy.mixin.common;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.temog.notminelegacy.scale.NMLScale;

import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.boss.EnderDragonPart;
import net.minecraft.world.entity.decoration.ArmorStand;

/**
 * Entities whose {@code getDimensions(Pose)} never calls super, so {@link EntityScaleMixin}'s base hook
 * cannot reach them: the armor stand (small/marker/baby table) and the area effect cloud (radius
 * based). Neither calls super in any branch, so scaling the return value applies the hitbox factor
 * exactly once. The interaction entity is handled separately ({@link InteractionScaleMixin}) because
 * its bounding box is built from a private helper.
 */
@Mixin({ArmorStand.class, AreaEffectCloud.class, EnderDragonPart.class})
public abstract class SpecialDimensionsScaleMixin {

    @Inject(method = "getDimensions(Lnet/minecraft/world/entity/Pose;)Lnet/minecraft/world/entity/EntityDimensions;",
            at = @At("RETURN"), cancellable = true)
    private void nml$scaleSpecialDimensions(Pose pose, CallbackInfoReturnable<EntityDimensions> cir) {
        float factor = NMLScale.hitboxScale((Entity) (Object) this);
        if (factor != 1.0F) {
            cir.setReturnValue(cir.getReturnValue().scale(factor));
        }
    }
}
