package com.temog.notminelegacy.structure;

import com.mojang.logging.LogUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.tags.StructureTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.structure.Structure;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.Map;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.animal.IronGolem;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.entity.raid.Raider;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Public API for the NML village key system.
 *
 * <p>All methods are safe to call unconditionally; they no-op gracefully when the system is
 * disabled via {@code structures.villageKeys.enabled = false} in {@code notminelegacy-common.toml}.
 *
 * <h2>Integration guide for Tidal Accord (Stage 2)</h2>
 * <ol>
 *   <li><b>Startup</b> — in your module's mod-bus subscriber register the Sea Dwellers
 *       village structure so the system tracks it:
 *       <pre>VillageKeyService.registerTrackedStructure(
 *           new ResourceLocation("seadwellers", "sea_village"));</pre></li>
 *   <li><b>Structure generation</b> — in {@code SeaVillagePiece.generatePiece()} (or wherever
 *       the origin is first known) create or retrieve the village's UUID:
 *       <pre>UUID key = VillageKeyService.getOrCreateVillageKey(
 *           serverLevel, structureId, originPos);</pre></li>
 *   <li><b>Entity spawn</b> — after each mermorph is spawned for the village:
 *       <pre>VillageKeyService.setEntityVillageKey(mermorph, key);</pre></li>
 *   <li><b>Runtime lookup</b> — anywhere you currently read
 *       {@code tidalaccord_generated_village_origin_*} from entity NBT, prefer:
 *       <pre>Optional&lt;UUID&gt; key = VillageKeyService.getEntityVillageKey(entity);</pre>
 *       then resolve full origin via {@link #getVillageKeyEntry} if needed.</li>
 * </ol>
 *
 * <p>The {@code tidalaccord_generated_village_origin_*} NBT tags can remain on entities for
 * backwards compatibility; they are orthogonal to the village key UUID stored under
 * {@code nml_village_key}.
 */
public final class VillageKeyService {

    private static final Logger LOGGER = LogUtils.getLogger();

    // NBT key written to entity's PersistentData; survives save/load via IntArray UUID encoding.
    static final String ENTITY_VILLAGE_KEY_NBT = "nml_village_key";

    // In-memory set of structure IDs that modules have opted into tracking.
    // Re-populated each launch (not persisted); add-ons register at mod-init time.
    private static final Set<ResourceLocation> TRACKED_STRUCTURES = new HashSet<>();

    private static final Set<ResourceLocation> SELF_KEYED_STRUCTURES = ConcurrentHashMap.newKeySet();
    private static final Map<ResourceLocation, BindRule> BIND_RULES = new ConcurrentHashMap<>();
    private static final Set<ResourceLocation> VILLAGE_HOME_IDS = Set.of(
            new ResourceLocation("minecraft", "village_plains"),
            new ResourceLocation("minecraft", "village_desert"),
            new ResourceLocation("minecraft", "village_savanna"),
            new ResourceLocation("minecraft", "village_snowy"),
            new ResourceLocation("minecraft", "village_taiga"));

    static {
        java.util.List<String> villageIds = VILLAGE_HOME_IDS.stream().map(ResourceLocation::toString).toList();
        registerBindableEntity("minecraft:villager", villageIds, BoundsMode.PIECE);
        registerBindableEntity("minecraft:iron_golem", villageIds, BoundsMode.PIECE);
    }

    private VillageKeyService() {}

    // ── Structure registration ────────────────────────────────────────────────

    /**
     * Register a structure ID for village key tracking.
     * Call this from your module's mod-bus subscriber at startup.
     * Safe to call even when the village key system is disabled (it stores the ID regardless,
     * in case the config changes at a later launch).
     */
    public static void registerTrackedStructure(ResourceLocation structureId) {
        if (structureId != null) {
            TRACKED_STRUCTURES.add(structureId);
        }
    }

    /**
     * Registers the five vanilla village structure ids ({@code minecraft:village_plains|desert|
     * savanna|snowy|taiga}) as tracked. Additive and idempotent; called once from NML setup.
     */
    public static void registerVanillaVillages() {
        for (String type : new String[] {"plains", "desert", "savanna", "snowy", "taiga"}) {
            registerTrackedStructure(new ResourceLocation("minecraft", "village_" + type));
        }
    }

    /**
     * Registers join-time owner rules for vanilla non-village civilisation mobs: outpost pillagers,
     * mansion illagers, swamp hut witches and bastion piglins. Additive and idempotent. Raid and
     * patrol members are skipped by {@link #ruleFor}; natural spawns outside the structures stay untagged.
     */
    public static void registerVanillaStructureMobs() {
        bindVanilla("minecraft:pillager_outpost", "minecraft:pillager");
        bindVanilla("minecraft:mansion", "minecraft:vindicator", "minecraft:evoker");
        bindVanilla("minecraft:swamp_hut", "minecraft:witch");
        bindVanilla("minecraft:bastion_remnant", "minecraft:piglin_brute", "minecraft:piglin");
    }

    private static void bindVanilla(String structureId, String... entityIds) {
        registerTrackedStructureId(structureId);
        for (String e : entityIds) {
            registerBindableEntity(e, List.of(structureId), BoundsMode.PIECE);
        }
    }

    /** String form of {@link #registerTrackedStructure}; invalid ids are logged and ignored. */
    public static void registerTrackedStructureId(@Nullable String structureId) {
        ResourceLocation id = structureId == null ? null : ResourceLocation.tryParse(structureId);
        if (id == null) {
            LOGGER.warn("[NML VillageKey] Ignoring invalid tracked structure id '{}'", structureId);
            return;
        }
        registerTrackedStructure(id);
    }

    /**
     * Track a structure whose owning mod mints its keys itself (e.g. Tidal Accord sea villages).
     * It is tracked for reads ({@link #getOwnerStructureId}) but the generic binder never mints
     * or binds keys for it.
     */
    public static void registerSelfKeyedStructure(@Nullable String structureId) {
        ResourceLocation id = structureId == null ? null : ResourceLocation.tryParse(structureId);
        if (id == null) {
            LOGGER.warn("[NML VillageKey] Ignoring invalid self-keyed structure id '{}'", structureId);
            return;
        }
        SELF_KEYED_STRUCTURES.add(id);
        registerTrackedStructure(id);
    }

    public static boolean isSelfKeyedStructure(@Nullable ResourceLocation structureId) {
        return structureId != null && SELF_KEYED_STRUCTURES.contains(structureId);
    }

    /** How a position is tested against a structure start. */
    public enum BoundsMode {
        /** Position must be inside one of the start's pieces (villages, bastions). */
        PIECE,
        /** Position must be inside the start's overall bounding box (ships). */
        START_BBOX
    }

    record BindRule(Set<ResourceLocation> homes, BoundsMode mode, boolean villageTag) {}

    /**
     * Register (or replace) the join-time binding rule for an entity type: entities of that type
     * are bound to the tracked structure, among {@code homeStructureIds}, that contains them.
     * Does not by itself track the structure ids; call {@link #registerTrackedStructureId}.
     */
    public static void registerBindableEntity(String entityTypeId, Collection<String> homeStructureIds, BoundsMode mode) {
        ResourceLocation type = entityTypeId == null ? null : ResourceLocation.tryParse(entityTypeId);
        if (type == null || homeStructureIds == null) {
            LOGGER.warn("[NML VillageKey] Ignoring invalid bindable entity rule '{}'", entityTypeId);
            return;
        }
        Set<ResourceLocation> homes = new HashSet<>();
        for (String h : homeStructureIds) {
            ResourceLocation id = h == null ? null : ResourceLocation.tryParse(h);
            if (id != null) homes.add(id);
            else LOGGER.warn("[NML VillageKey] Ignoring invalid home structure id '{}' in rule for {}", h, entityTypeId);
        }
        if (homes.isEmpty()) return;
        BindRule rule = new BindRule(Set.copyOf(homes), mode == null ? BoundsMode.PIECE : mode,
                homes.equals(VILLAGE_HOME_IDS));
        BIND_RULES.put(type, rule);
    }

    /** Rule applicable to this entity, or null (also null for player-created iron golems). */
    @Nullable
    static BindRule ruleFor(Entity entity) {
        if (entity == null) return null;
        if (entity instanceof IronGolem golem && golem.isPlayerCreated()) return null;
        if (entity instanceof Raider raider
                && (raider.getCurrentRaid() != null || raider.hasActiveRaid()
                    || raider.hasPatrolTarget() || raider.isPatrolLeader())) return null;
        ResourceLocation type = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
        BindRule rule = BIND_RULES.get(type);
        if (rule == null && entity instanceof Villager) rule = BIND_RULES.get(new ResourceLocation("minecraft", "villager"));
        return rule;
    }

    public static boolean isTrackedStructure(@Nullable ResourceLocation structureId) {
        return structureId != null && TRACKED_STRUCTURES.contains(structureId);
    }

    // ── Key creation ─────────────────────────────────────────────────────────

    /**
     * Retrieve the village key for the given origin, creating and persisting one if absent.
     * Safe to call on structure generation OR on first entity spawn — the call is idempotent.
     *
     * <p>Returns a random UUID (not persisted) when the system is disabled; callers should
     * discard that value or check {@link #isVillageKeysEnabled()} first.
     */
    public static UUID getOrCreateVillageKey(ServerLevel level, ResourceLocation structureId, BlockPos origin) {
        if (!VillageKeyConfig.isEnabled()) {
            return UUID.randomUUID();
        }

        VillageKeyRegistry registry = VillageKeyRegistry.get(level);
        Optional<UUID> existing = registry.findByOrigin(origin);
        if (existing.isPresent()) {
            return existing.get();
        }

        String dimensionId = level.dimension().location().toString();
        UUID key = registry.register(dimensionId, structureId, origin, level.getGameTime());

        if (VillageKeyConfig.isDebug()) {
            LOGGER.debug("[NML VillageKey] Created key {} for structure {} at {} in {}",
                    key, structureId, origin, dimensionId);
        }
        return key;
    }

    /**
     * Resolve (creating if needed) the key of the tracked village structure that contains
     * {@code pos}. The canonical origin is the start chunk's minimum X/Z with Y=0.
     *
     * <p>Returns empty when the system is disabled, no valid tracked structure start is present
     * at {@code pos} or the needed chunks are not already loaded (never force-loads), or the start chunk already holds a different village
     * origin (refused and logged instead of aliasing two villages onto one key).
     */
    public static Optional<UUID> resolveOrCreateTrackedStructure(ServerLevel level, BlockPos pos) {
        return resolveTracked(level, pos).key();
    }

    /** Outcome of a tracked-structure resolution; {@code retryable} means chunks were not ready. */
    record Resolution(Optional<UUID> key, boolean retryable) {
        static final Resolution NONE = new Resolution(Optional.empty(), false);
        static final Resolution NOT_READY = new Resolution(Optional.empty(), true);
    }

    /**
     * Non-blocking resolution: the containing chunk and every referenced village start chunk
     * must already be loaded ({@code getChunkNow}); otherwise {@link Resolution#NOT_READY} is
     * returned and the (chunk-acquiring) structure manager is never called.
     */
    static Resolution resolveTracked(ServerLevel level, BlockPos pos) {
        return resolveTracked(level, pos, null);
    }

    /** As {@link #resolveTracked(ServerLevel, BlockPos)} but for an entity rule (null = village fast path). */
    static Resolution resolveTracked(ServerLevel level, BlockPos pos, @Nullable BindRule rule) {
        if (rule != null && !rule.villageTag()) return resolveGeneric(level, pos, rule);
        if (level == null || pos == null || !VillageKeyConfig.isEnabled()) return Resolution.NONE;

        ChunkPos containingPos = new ChunkPos(pos);
        LevelChunk containing = level.getChunkSource().getChunkNow(containingPos.x, containingPos.z);
        if (containing == null) return Resolution.NOT_READY;

        var structures = level.registryAccess().registryOrThrow(Registries.STRUCTURE);
        boolean any = false;
        for (Map.Entry<Structure, LongSet> entry : containing.getAllReferences().entrySet()) {
            if (!structures.wrapAsHolder(entry.getKey()).is(StructureTags.VILLAGE)) continue;
            any = true;
            LongIterator refs = entry.getValue().iterator();
            while (refs.hasNext()) {
                ChunkPos startPos = new ChunkPos(refs.nextLong());
                if (level.getChunkSource().getChunkNow(startPos.x, startPos.z) == null) {
                    return Resolution.NOT_READY;
                }
            }
        }
        if (!any) return Resolution.NONE;

        StructureStart start = level.structureManager().getStructureWithPieceAt(pos, StructureTags.VILLAGE);
        if (start == null || !start.isValid()) return Resolution.NONE;

        ResourceLocation structureId = structures.getKey(start.getStructure());
        if (!isTrackedStructure(structureId) || isSelfKeyedStructure(structureId)) return Resolution.NONE;
        return keyForStart(level, structureId, start.getChunkPos());
    }

    /**
     * Generic rule-driven resolution. Never force-loads: the containing chunk and every
     * referenced start chunk of a home structure must already be loaded, else NOT_READY.
     */
    private static Resolution resolveGeneric(ServerLevel level, BlockPos pos, BindRule rule) {
        if (level == null || pos == null || !VillageKeyConfig.isEnabled()) return Resolution.NONE;
        ChunkPos containingPos = new ChunkPos(pos);
        LevelChunk containing = level.getChunkSource().getChunkNow(containingPos.x, containingPos.z);
        if (containing == null) return Resolution.NOT_READY;

        var structures = level.registryAccess().registryOrThrow(Registries.STRUCTURE);
        List<Map.Entry<Structure, ChunkPos>> candidates = new java.util.ArrayList<>();
        for (Map.Entry<Structure, LongSet> entry : containing.getAllReferences().entrySet()) {
            ResourceLocation id = structures.getKey(entry.getKey());
            if (id == null || !rule.homes().contains(id) || !isTrackedStructure(id) || isSelfKeyedStructure(id)) continue;
            LongIterator refs = entry.getValue().iterator();
            while (refs.hasNext()) {
                ChunkPos startPos = new ChunkPos(refs.nextLong());
                if (level.getChunkSource().getChunkNow(startPos.x, startPos.z) == null) return Resolution.NOT_READY;
                candidates.add(Map.entry(entry.getKey(), startPos));
            }
        }
        for (Map.Entry<Structure, ChunkPos> c : candidates) {
            Structure structure = c.getKey();
            for (StructureStart start : level.structureManager().startsForStructure(c.getValue(), s -> s == structure)) {
                if (start == null || !start.isValid()) continue;
                boolean inside = rule.mode() == BoundsMode.START_BBOX
                        ? start.getBoundingBox().isInside(pos)
                        : start.getPieces().stream().anyMatch(p -> p.getBoundingBox().isInside(pos));
                if (!inside) continue;
                return keyForStart(level, structures.getKey(structure), start.getChunkPos());
            }
        }
        return Resolution.NONE;
    }

    private static Resolution keyForStart(ServerLevel level, ResourceLocation structureId, ChunkPos chunk) {
        BlockPos origin = new BlockPos(chunk.getMinBlockX(), 0, chunk.getMinBlockZ());

        VillageKeyRegistry registry = VillageKeyRegistry.get(level);
        Optional<UUID> existing = registry.findByOrigin(origin);
        if (existing.isPresent()) {
            VillageKeyEntry entry = registry.findByUuid(existing.get()).orElse(null);
            // Legacy entries without a structure id are treated as matching.
            if (entry == null || entry.structureId() == null || java.util.Objects.equals(entry.structureId(), structureId)) {
                return new Resolution(existing, false);
            }
            LOGGER.warn("[NML VillageKey] Refusing to key {} at {}: origin already belongs to {}",
                    structureId, origin, entry.structureId());
            return Resolution.NONE;
        }

        Optional<UUID> clash = registry.findByChunk(chunk);
        if (clash.isPresent()) {
            LOGGER.warn("[NML VillageKey] Refusing to key {} at {}: chunk {} already holds village key {} with a different origin",
                    structureId, origin, chunk, clash.get());
            return Resolution.NONE;
        }
        return new Resolution(Optional.of(getOrCreateVillageKey(level, structureId, origin)), false);
    }

    // ── Lookups ───────────────────────────────────────────────────────────────

    public static boolean isVillageKeysEnabled() {
        return VillageKeyConfig.isEnabled();
    }

    /**
     * Look up the village key whose origin chunk contains {@code pos}.
     * O(1) — backed by the chunk-position secondary index in {@link VillageKeyRegistry}.
     */
    public static Optional<UUID> getVillageKey(ServerLevel level, BlockPos pos) {
        if (!VillageKeyConfig.isEnabled()) return Optional.empty();
        return VillageKeyRegistry.get(level).findByChunk(new ChunkPos(pos));
    }

    public static Optional<UUID> getVillageKey(ServerLevel level, ChunkPos chunkPos) {
        if (!VillageKeyConfig.isEnabled()) return Optional.empty();
        return VillageKeyRegistry.get(level).findByChunk(chunkPos);
    }

    /** Resolve full entry data (origin, structureId, dimension, creation time) for a known key. */
    public static Optional<VillageKeyEntry> getVillageKeyEntry(ServerLevel level, UUID villageKey) {
        if (!VillageKeyConfig.isEnabled()) return Optional.empty();
        return VillageKeyRegistry.get(level).findByUuid(villageKey);
    }

    // ── Structure owner API ───────────────────────────────────────────────────

    /**
     * Owner key of an entity: its tag first, then the village key whose start chunk contains it.
     * Never creates a key. Empty when the system is disabled.
     */
    public static Optional<UUID> getOwnerStructureKey(Entity entity) {
        if (entity == null || !VillageKeyConfig.isEnabled()) return Optional.empty();
        Optional<UUID> tag = getEntityVillageKey(entity);
        if (tag.isPresent()) return tag;
        if (entity.level() instanceof ServerLevel level) return getVillageKey(level, entity.blockPosition());
        return Optional.empty();
    }

    /** Registry id of the structure that owns this entity (see {@link #getOwnerStructureKey}). */
    public static Optional<ResourceLocation> getOwnerStructureId(ServerLevel level, Entity entity) {
        if (level == null) return Optional.empty();
        return getOwnerStructureKey(entity)
                .flatMap(k -> getVillageKeyEntry(level, k))
                .map(VillageKeyEntry::structureId);
    }

    /**
     * Bind an entity to the tracked structure containing it, per its entity-type rule. Already
     * tagged entities return their tag. When chunks are not yet loaded a bounded retry is queued.
     * Server-side only; empty on a miss.
     */
    public static Optional<UUID> bindEntityToStructureAt(Entity entity) {
        if (entity == null || !VillageKeyConfig.isEnabled()) return Optional.empty();
        if (!(entity.level() instanceof ServerLevel level) || level.isClientSide()) return Optional.empty();
        Optional<UUID> tag = getEntityVillageKey(entity);
        if (tag.isPresent()) return tag;
        BindRule rule = ruleFor(entity);
        if (rule == null) return Optional.empty();
        Resolution r = resolveTracked(level, entity.blockPosition(), rule);
        if (r.key().isPresent()) {
            setEntityVillageKey(entity, r.key().get());
            return r.key();
        }
        if (r.retryable()) scheduleBindRetry(entity);
        return Optional.empty();
    }

    /** Queue the bounded join-time bind retry for an entity (cap, window and interval as the handler's). */
    public static void scheduleBindRetry(Entity entity) {
        VillageKeyEventHandler.scheduleRetry(entity);
    }

    // ── Entity affiliation ────────────────────────────────────────────────────

    /**
     * Read the village key UUID from an entity's persistent NBT data.
     * Returns empty if the entity has never been tagged or if the key was cleared.
     */
    public static Optional<UUID> getEntityVillageKey(Entity entity) {
        if (entity == null) return Optional.empty();
        CompoundTag data = entity.getPersistentData();
        if (!data.hasUUID(ENTITY_VILLAGE_KEY_NBT)) return Optional.empty();
        return Optional.of(data.getUUID(ENTITY_VILLAGE_KEY_NBT));
    }

    /**
     * Tag an entity with a village key UUID. The value is written to the entity's persistent
     * NBT and survives save/load automatically.
     * No-op when the system is disabled or when either argument is null.
     */
    public static void setEntityVillageKey(Entity entity, UUID villageKey) {
        if (entity == null || villageKey == null) return;
        if (!VillageKeyConfig.isEnabled()) return;
        entity.getPersistentData().putUUID(ENTITY_VILLAGE_KEY_NBT, villageKey);
        if (VillageKeyConfig.isDebug()) {
            LOGGER.debug("[NML VillageKey] Tagged entity {} ({}) with key {}",
                    entity.getUUID(), entity.getType().getDescriptionId(), villageKey);
        }
    }

    /**
     * Remove the village key tag from an entity.  No-op if the entity was not tagged.
     */
    public static void clearEntityVillageKey(Entity entity) {
        if (entity != null) {
            entity.getPersistentData().remove(ENTITY_VILLAGE_KEY_NBT);
        }
    }
}
