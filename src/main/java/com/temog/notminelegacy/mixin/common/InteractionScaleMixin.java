package com.temog.notminelegacy.mixin.common;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.temog.notminelegacy.scale.NMLScale;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.Interaction;

/**
 * The interaction entity builds its bounding box from a private, pose-less {@code getDimensions()}
 * helper, and its public {@code getDimensions(Pose)} just returns that helper. Scaling the helper
 * therefore covers both the box and the pose version, once; scaling both would apply the factor twice.
 */
@Mixin(Interaction.class)
public abstract class InteractionScaleMixin {

    @Inject(method = "getDimensions()Lnet/minecraft/world/entity/EntityDimensions;",
            at = @At("RETURN"), cancellable = true)
    private void nml$scaleInteractionDimensions(CallbackInfoReturnable<EntityDimensions> cir) {
        float factor = NMLScale.hitboxScale((Entity) (Object) this);
        if (factor != 1.0F) {
            cir.setReturnValue(cir.getReturnValue().scale(factor));
        }
    }
}
