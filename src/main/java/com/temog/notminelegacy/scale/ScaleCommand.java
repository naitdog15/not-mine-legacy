package com.temog.notminelegacy.scale;

import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.temog.notminelegacy.NotMineLegacy;
import com.temog.notminelegacy.scale.NMLAttributes;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * {@code /scale <number>} and {@code /scale <number> hitbox}: resizes the entity the player is looking
 * at (within {@link #REACH} blocks). The number alone changes how the entity is drawn; adding
 * {@code hitbox} resizes its hitbox to the same number as well. The number cannot be negative (the
 * argument parser rejects it) and {@code 0} leaves the entity unchanged. Values outside vanilla's
 * 0.0625 to 16 range are clamped into it. {@code 1} restores the registered size, and
 * {@code /scale reset} puts both the render and hitbox scale (and a living entity's base scale
 * attribute) back to normal in one go. The entity's voice, steps and splashes are pitched against
 * its render scale, so bigger sounds deeper and smaller higher.
 * Requires permission level 2, like {@code /gamemode}.
 */
@Mod.EventBusSubscriber(modid = NotMineLegacy.MODID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ScaleCommand {

    private static final double REACH = 64.0D;

    private ScaleCommand() {}

    @SubscribeEvent
    public static void register(RegisterCommandsEvent event) {
        event.getDispatcher().register(
                Commands.literal("scale")
                        .requires(source -> source.hasPermission(2))
                        .then(Commands.argument("value", DoubleArgumentType.doubleArg(0.0D))
                                .executes(ctx -> run(ctx, false))
                                .then(Commands.literal("hitbox")
                                        .executes(ctx -> run(ctx, true))))
                        .then(Commands.literal("reset")
                                .executes(ScaleCommand::reset)));
    }

    private static int run(CommandContext<CommandSourceStack> ctx, boolean hitbox) {
        CommandSourceStack source = ctx.getSource();
        double value = DoubleArgumentType.getDouble(ctx, "value");

        if (value == 0.0D) {
            source.sendSuccess(() -> Component.literal("[OO] Scale 0 leaves the target unchanged."), false);
            return 0;
        }

        ServerPlayer player = source.getPlayer();
        if (player == null) {
            source.sendFailure(Component.literal("[OO] /scale needs a player to aim it."));
            return 0;
        }

        Entity target = lookedAtEntity(player);
        if (target == null) {
            source.sendFailure(Component.literal("[OO] Look at an entity within " + (int) REACH + " blocks."));
            return 0;
        }

        float scale = NMLScale.clamp((float) value);
        NMLScale.set(target, scale, hitbox ? scale : null);

        Component name = target.getDisplayName();
        String scope = hitbox ? "render and hitbox" : "render";
        float shown = Mth.floor(scale * 10000.0F) / 10000.0F;
        source.sendSuccess(() -> Component.literal("[OO] Set ").append(name)
                .append(Component.literal(" " + scope + " scale to " + shown)), true);
        return 1;
    }

    private static int reset(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            source.sendFailure(Component.literal("[OO] /scale needs a player to aim it."));
            return 0;
        }
        Entity target = lookedAtEntity(player);
        if (target == null) {
            source.sendFailure(Component.literal("[OO] Look at an entity within " + (int) REACH + " blocks."));
            return 0;
        }
        NMLScale.set(target, 1.0F, 1.0F);
        if (target instanceof LivingEntity living) {
            AttributeInstance attribute = living.getAttribute(NMLAttributes.SCALE.get());
            if (attribute != null) {
                attribute.setBaseValue(1.0D);
            }
        }
        Component name = target.getDisplayName();
        source.sendSuccess(() -> Component.literal("[OO] Reset the scale of ").append(name), true);
        return 1;
    }

    /** The nearest non-spectator entity on the player's line of sight, ignoring the player itself. */
    private static Entity lookedAtEntity(ServerPlayer player) {
        Vec3 eye = player.getEyePosition();
        Vec3 reach = player.getViewVector(1.0F).scale(REACH);
        AABB sweep = player.getBoundingBox().expandTowards(reach).inflate(1.0D);
        EntityHitResult hit = ProjectileUtil.getEntityHitResult(player, eye, eye.add(reach), sweep,
                entity -> !entity.isSpectator() && entity != player, REACH * REACH);
        return hit == null ? null : hit.getEntity();
    }
}
