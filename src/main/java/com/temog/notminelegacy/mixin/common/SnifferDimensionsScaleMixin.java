package com.temog.notminelegacy.mixin.common;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.temog.notminelegacy.scale.NMLScale;

import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.animal.sniffer.Sniffer;

/**
 * A digging sniffer returns a fixed digging table scaled only by the baby factor, skipping the super
 * call that carries the hitbox scale. Other states call super and are already covered, so only the
 * digging branch is scaled here. The state is read behind the same data-exists guard vanilla uses,
 * because dimensions are first asked for during construction, before the state is defined.
 */
@Mixin(Sniffer.class)
public abstract class SnifferDimensionsScaleMixin {

    @Shadow
    @Final
    private static EntityDataAccessor<Sniffer.State> DATA_STATE;

    @Shadow
    public abstract Sniffer.State getState();

    @Inject(method = "getDimensions(Lnet/minecraft/world/entity/Pose;)Lnet/minecraft/world/entity/EntityDimensions;",
            at = @At("RETURN"), cancellable = true)
    private void nml$scaleDiggingDimensions(Pose pose, CallbackInfoReturnable<EntityDimensions> cir) {
        Sniffer self = (Sniffer) (Object) this;
        if (self.getEntityData().hasItem(DATA_STATE) && this.getState() == Sniffer.State.DIGGING) {
            float factor = NMLScale.hitboxScale(self);
            if (factor != 1.0F) {
                cir.setReturnValue(cir.getReturnValue().scale(factor));
            }
        }
    }
}
