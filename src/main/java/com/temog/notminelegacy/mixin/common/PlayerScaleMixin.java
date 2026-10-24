package com.temog.notminelegacy.mixin.common;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.temog.notminelegacy.scale.NMLScale;

import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.player.Player;

/**
 * {@code Player#getDimensions} returns its pose table directly and never calls super, so the base
 * entity scaling in {@link EntityScaleMixin} never reaches it. This applies the same hitbox factor
 * (stored hitbox scale times the attribute). Eye height is handled for every living entity, players
 * included, in {@link LivingEntityScaleMixin}.
 */
@Mixin(Player.class)
public abstract class PlayerScaleMixin {

    @Inject(method = "getDimensions", at = @At("RETURN"), cancellable = true)
    private void nml$scalePlayerDimensions(Pose pose, CallbackInfoReturnable<EntityDimensions> cir) {
        float factor = NMLScale.hitboxScale((Player) (Object) this);
        if (factor != 1.0F) {
            cir.setReturnValue(cir.getReturnValue().scale(factor));
        }
    }
}
