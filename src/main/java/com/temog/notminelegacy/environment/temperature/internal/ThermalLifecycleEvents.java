package com.temog.notminelegacy.environment.temperature.internal;

import com.temog.notminelegacy.NotMineLegacy;
import net.minecraft.server.level.ServerLevel;
import net.minecraftforge.event.AddReloadListenerEvent;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TagsUpdatedEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.EntityJoinLevelEvent;
import net.minecraftforge.event.entity.EntityLeaveLevelEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Not API. Every Forge hook of the temperature layer, on the FORGE bus. Each handler only filters
 * (phase, server level) and delegates; the work lives in the delegate classes. No mod-bus listener
 * is needed: registration closes at the first build, not at {@code FMLLoadCompleteEvent}.
 *
 * <p>Order on {@code ServerAboutToStartEvent} matters: the kill switch is read from config first,
 * then the ambient provider is resolved, then the table is built (the build re-evaluates tracker
 * arming).
 *
 * <p>Owner: lane L1 (wiring only). The delegate targets are filled by L2 ({@link AmbientProviders}),
 * L3 ({@link ThermalRegistry}), L5 ({@link ThermalEntityTracker}, {@link ContactLedger}) and L6
 * ({@link TemperatureDebugCommand}).
 */
@Mod.EventBusSubscriber(modid = NotMineLegacy.MODID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ThermalLifecycleEvents {

    private ThermalLifecycleEvents() {}

    @SubscribeEvent
    public static void onAddReloadListener(AddReloadListenerEvent event) {
        ThermalRegistry.onAddReloadListener(event);
    }

    @SubscribeEvent
    public static void onTagsUpdated(TagsUpdatedEvent event) {
        ThermalRegistry.onTagsUpdated(event);
    }

    @SubscribeEvent
    public static void onServerAboutToStart(ServerAboutToStartEvent event) {
        TemperatureGate.refreshFromConfig();
        AmbientProviders.onServerAboutToStart(event.getServer());
        ThermalRegistry.onServerAboutToStart(event.getServer());
    }

    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.START) ThermalRegistry.onServerTickStart(event.getServer());
    }

    @SubscribeEvent
    public static void onLevelTick(TickEvent.LevelTickEvent event) {
        if (event.phase == TickEvent.Phase.END && event.level instanceof ServerLevel level) ThermalEntityTracker.onLevelTickEnd(level);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onEntityJoin(EntityJoinLevelEvent event) {
        if (event.getLevel() instanceof ServerLevel level) ThermalEntityTracker.onEntityJoin(event.getEntity(), level);
    }

    @SubscribeEvent
    public static void onEntityLeave(EntityLeaveLevelEvent event) {
        if (event.getLevel() instanceof ServerLevel level) ThermalEntityTracker.onEntityLeave(event.getEntity(), level);
    }

    @SubscribeEvent
    public static void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) {
            ThermalEntityTracker.onLevelUnload(level);
            ContactLedger.onLevelUnload(level);
        }
    }

    @SubscribeEvent
    public static void onServerStopped(ServerStoppedEvent event) {
        ThermalEntityTracker.onServerStopped();
        ContactLedger.clearAll();
        AmbientProviders.onServerStopped();
        ThermalRegistry.onServerStopped();
        TemperatureGate.resetSession();
        TemperatureCounters.reset();
    }

    @SubscribeEvent
    public static void onRegisterCommands(RegisterCommandsEvent event) {
        TemperatureDebugCommand.register(event.getDispatcher(), event.getBuildContext());
    }
}
