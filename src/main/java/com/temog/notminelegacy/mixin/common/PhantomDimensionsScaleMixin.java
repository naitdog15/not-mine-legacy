package com.temog.notminelegacy.mixin.common;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

import com.temog.notminelegacy.scale.NMLScale;

import net.minecraft.world.entity.monster.Phantom;

/**
 * A phantom's dimensions are the base (already hitbox-scaled via super) widened by 0.2 per size step:
 * {@code (width + 0.2 * size) / width}. With a hitbox scale F that becomes {@code F*w + 0.2*size}, so
 * the size growth stays unscaled and the ratio between steps is wrong. Scaling the 0.2 increment by F
 * too gives {@code (w + 0.2*size) * F}, the same result as scaling the finished dimensions.
 */
@Mixin(Phantom.class)
public abstract class PhantomDimensionsScaleMixin {

    @ModifyConstant(method = "getDimensions(Lnet/minecraft/world/entity/Pose;)Lnet/minecraft/world/entity/EntityDimensions;",
            constant = @Constant(floatValue = 0.2F))
    private float nml$scalePhantomSizeStep(float step) {
        return step * NMLScale.hitboxScale((Phantom) (Object) this);
    }
}
