package com.temog.notminelegacy.mixin.common;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.temog.notminelegacy.scale.NMLScale;
import com.temog.notminelegacy.scale.NMLScaleAccess;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.Mth;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.Pose;

/**
 * Gives every entity a render scale and a hitbox scale (see {@link NMLScale}).
 *
 * <p>The two floats are synced through the entity's own {@code SynchedEntityData} -- vanilla's entity
 * tracking carries them, no packet of ours -- and mirrored into plain fields so reading them is safe
 * during construction, when the data map does not exist yet. They persist in the entity's Forge
 * persistent data rather than a mixin-added save hook, which both survives subclasses overriding
 * {@code addAdditionalSaveData} and lets other modules read them with no dependency on this one.
 *
 * <p>Only the base {@code Entity#getDimensions} is scaled here; {@code LivingEntity} calls super, so
 * it is covered, and {@code PlayerScaleMixin} covers the player, which does not.
 */
@Mixin(Entity.class)
public abstract class EntityScaleMixin implements NMLScaleAccess {

    @Unique
    private static final EntityDataAccessor<Float> OO_RENDER =
            SynchedEntityData.defineId(Entity.class, EntityDataSerializers.FLOAT);
    @Unique
    private static final EntityDataAccessor<Float> OO_HITBOX =
            SynchedEntityData.defineId(Entity.class, EntityDataSerializers.FLOAT);

    @Unique
    private float nml$render = 1.0F;
    @Unique
    private float nml$hitbox = 1.0F;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void nml$defineScaleData(CallbackInfo ci) {
        SynchedEntityData data = ((Entity) (Object) this).getEntityData();
        data.define(OO_RENDER, 1.0F);
        data.define(OO_HITBOX, 1.0F);
    }

    @Inject(method = "onSyncedDataUpdated(Lnet/minecraft/network/syncher/EntityDataAccessor;)V", at = @At("TAIL"))
    private void nml$onScaleDataUpdated(EntityDataAccessor<?> accessor, CallbackInfo ci) {
        Entity self = (Entity) (Object) this;
        if (OO_RENDER.equals(accessor)) {
            this.nml$render = self.getEntityData().get(OO_RENDER);
        } else if (OO_HITBOX.equals(accessor)) {
            this.nml$hitbox = self.getEntityData().get(OO_HITBOX);
            self.refreshDimensions();
        }
    }

    /**
     * Pitches every sound the entity itself plays against its visual size: a bigger-looking entity
     * sounds deeper, a smaller one higher. {@code Entity#playSound(SoundEvent, float, float)} is the
     * one funnel for voice (ambient, hurt, death), steps, swimming and splashes, so one hook covers
     * them all. The factor is the inverse of the render scale, kept within 0.5 to 2.0 because the
     * sound engine clamps pitch to that range anyway. Players are excluded: {@code Player} overrides
     * this method with an empty body and plays its own sounds elsewhere.
     */
    @ModifyVariable(method = "playSound(Lnet/minecraft/sounds/SoundEvent;FF)V", at = @At("HEAD"),
            argsOnly = true, ordinal = 1)
    private float nml$scaleSoundPitch(float pitch) {
        float scale = NMLScale.renderScale((Entity) (Object) this);
        return scale == 1.0F ? pitch : pitch * Mth.clamp(1.0F / scale, 0.5F, 2.0F);
    }

    @Inject(method = "getDimensions", at = @At("RETURN"), cancellable = true)
    private void nml$scaleDimensions(Pose pose, CallbackInfoReturnable<EntityDimensions> cir) {
        float factor = this.nml$hitbox * NMLScale.attributeFactor((Entity) (Object) this);
        if (factor != 1.0F) {
            cir.setReturnValue(cir.getReturnValue().scale(factor));
        }
    }

    @Inject(method = "load", at = @At("TAIL"))
    private void nml$loadScale(CompoundTag tag, CallbackInfo ci) {
        Entity self = (Entity) (Object) this;
        if (self.level().isClientSide) {
            return;
        }
        CompoundTag stored = self.getPersistentData().getCompound(NMLScale.NBT_KEY);
        float render = stored.contains(NMLScale.NBT_RENDER) ? NMLScale.clamp(stored.getFloat(NMLScale.NBT_RENDER)) : 1.0F;
        float hitbox = stored.contains(NMLScale.NBT_HITBOX) ? NMLScale.clamp(stored.getFloat(NMLScale.NBT_HITBOX)) : 1.0F;
        // apply defaults too: loading {1,1} onto an already-scaled entity must reset it
        if (render != this.nml$render || hitbox != this.nml$hitbox) {
            nml$apply(render, hitbox);
        }
    }

    @Override
    public float nml$getRender() {
        return this.nml$render;
    }

    @Override
    public float nml$getHitbox() {
        return this.nml$hitbox;
    }

    @Override
    public void nml$apply(float render, float hitbox) {
        Entity self = (Entity) (Object) this;
        this.nml$render = render;
        this.nml$hitbox = hitbox;
        self.getEntityData().set(OO_RENDER, render);
        self.getEntityData().set(OO_HITBOX, hitbox);

        CompoundTag persistent = self.getPersistentData();
        if (render == 1.0F && hitbox == 1.0F) {
            persistent.remove(NMLScale.NBT_KEY);
        } else {
            CompoundTag stored = new CompoundTag();
            stored.putFloat(NMLScale.NBT_RENDER, render);
            stored.putFloat(NMLScale.NBT_HITBOX, hitbox);
            persistent.put(NMLScale.NBT_KEY, stored);
        }
        // no explicit refreshDimensions: SynchedEntityData#set above calls onSyncedDataUpdated on both
        // sides, which refreshes when the hitbox value actually changed
    }
}
