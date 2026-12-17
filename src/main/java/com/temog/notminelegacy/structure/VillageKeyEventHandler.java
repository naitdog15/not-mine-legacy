package com.temog.notminelegacy.structure;

import com.mojang.logging.LogUtils;
import com.temog.notminelegacy.NotMineLegacy;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.event.entity.EntityJoinLevelEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.slf4j.Logger;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Forge event integration for the NML village key system.
 *
 * <h2>Current responsibilities</h2>
 * <ul>
 *   <li>Entity join: validates that an entity's stored village key still exists in the world
 *       registry and logs it when debug mode is on.</li>
 *   <li>Entity join: server-side villagers and non-player-created iron golems
 *       without a stored key are bound to the tracked village structure containing them (see
 *       {@link VillageKeyService#resolveOrCreateTrackedStructure}). If the needed chunks are
 *       not yet loaded (never force-loaded), resolution is retried for {@value #RETRY_WINDOW_TICKS} ticks, then
 *       the entity stays unbound.</li>
 * </ul>
 *
 * <h2>Structure-generation hooks</h2>
 * Add-on villages (e.g. Tidal Accord) create keys by calling
 * {@link VillageKeyService#getOrCreateVillageKey} from their structure piece code. Plain
 * lookups ({@link VillageKeyService#getVillageKey}) never create a key; only the join-time
 * binding above creates keys, and only for registered structures in {@code #minecraft:village}.
 *
 * <h2>Tidal Accord integration (Stage 2)</h2>
 * TA's {@code SeaVillagePiece.generatePiece()} should call:
 * <pre>
 *   UUID key = VillageKeyService.getOrCreateVillageKey(serverLevel, structureId, originPos);
 * </pre>
 * and TA's spawn code (currently in {@code SeaVillagePopulationHandler}) should call:
 * <pre>
 *   VillageKeyService.setEntityVillageKey(mermorph, key);
 * </pre>
 * immediately after the mermorph is added to the level.  From that point on, TA can replace
 * reads of {@code tidalaccord_generated_village_origin_*} with:
 * <pre>
 *   VillageKeyService.getEntityVillageKey(entity)
 *       .flatMap(k -> VillageKeyService.getVillageKeyEntry(serverLevel, k))
 *       .map(VillageKeyEntry::origin);
 * </pre>
 */
@Mod.EventBusSubscriber(modid = NotMineLegacy.MODID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class VillageKeyEventHandler {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** Bounded window (ticks) for retrying key resolution when the structure start is missing. */
    static final int RETRY_WINDOW_TICKS = 200;
    private static final int RETRY_INTERVAL_TICKS = 20;

    private record Pending(Entity entity, long deadline) {}

    private static final int MAX_PENDING = 4096;
    private static final Map<UUID, Pending> PENDING = new HashMap<>();

    private VillageKeyEventHandler() {}

    static void scheduleRetry(Entity entity) {
        if (entity == null || !(entity.level() instanceof ServerLevel level)) return;
        if (PENDING.size() < MAX_PENDING) {
            PENDING.putIfAbsent(entity.getUUID(), new Pending(entity, level.getGameTime() + RETRY_WINDOW_TICKS));
        }
    }

    @SubscribeEvent
    public static void onServerStopping(ServerStoppingEvent event) {
        PENDING.clear();
    }

    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || PENDING.isEmpty()) return;
        var it = PENDING.values().iterator();
        while (it.hasNext()) {
            Pending p = it.next();
            Entity e = p.entity();
            if (e.isRemoved() || !(e.level() instanceof ServerLevel level)
                    || VillageKeyService.getEntityVillageKey(e).isPresent()) {
                it.remove();
                continue;
            }
            long now = level.getGameTime();
            if (now > p.deadline()) {
                it.remove();
                continue;
            }
            if ((e.tickCount % RETRY_INTERVAL_TICKS) != 0) continue;
            VillageKeyService.BindRule rule = VillageKeyService.ruleFor(e);
            if (rule == null) {
                it.remove();
                continue;
            }
            VillageKeyService.Resolution r = VillageKeyService.resolveTracked(level, e.blockPosition(), rule);
            if (r.key().isPresent()) {
                VillageKeyService.setEntityVillageKey(e, r.key().get());
                it.remove();
            } else if (!r.retryable()) {
                it.remove();
            }
        }
    }

    @SubscribeEvent
    public static void onEntityJoinLevel(EntityJoinLevelEvent event) {
        if (!VillageKeyConfig.isEnabled()) return;
        if (event.getLevel().isClientSide()) return;
        if (!(event.getLevel() instanceof ServerLevel serverLevel)) return;

        Entity entity = event.getEntity();
        Optional<UUID> key = VillageKeyService.getEntityVillageKey(entity);
        if (key.isEmpty()) {
            VillageKeyService.BindRule rule = VillageKeyService.ruleFor(entity);
            if (rule != null) {
                VillageKeyService.Resolution resolved = VillageKeyService.resolveTracked(serverLevel, entity.blockPosition(), rule);
                if (resolved.key().isPresent()) {
                    VillageKeyService.setEntityVillageKey(entity, resolved.key().get());
                } else if (resolved.retryable()) {
                    scheduleRetry(entity);
                }
            }
            return;
        }

        if (VillageKeyConfig.isDebug()) {
            boolean known = VillageKeyRegistry.get(serverLevel).findByUuid(key.get()).isPresent();
            LOGGER.debug("[NML VillageKey] Entity {} ({}) joined with key {} (registry: {})",
                    entity.getUUID(),
                    entity.getType().getDescriptionId(),
                    key.get(),
                    known ? "known" : "UNKNOWN — village may be in another dimension or pre-dates registry");
        }
    }
}
