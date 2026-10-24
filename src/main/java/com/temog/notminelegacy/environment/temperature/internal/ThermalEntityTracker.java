package com.temog.notminelegacy.environment.temperature.internal;

import com.temog.notminelegacy.environment.temperature.ThermalContactReceiver;
import com.temog.notminelegacy.environment.temperature.ThermalSource;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;

import java.util.Arrays;
import java.util.function.Predicate;

/**
 * Not API. The sparse per-level thermal entity tracker (v2.1 section 5.3), which pushes entity
 * contact into the {@link ContactLedger}. No block ever scans for entities.
 *
 * <ul>
 *   <li><b>Membership:</b> per {@code ServerLevel}, {@code interval} phase buckets
 *       ({@code ReferenceOpenHashSet<Entity>[]}); an entity goes into bucket
 *       {@code floorMod(e.getId(), interval)}. Join (priority LOWEST) adds it when armed and
 *       {@code forEntity(type)} is non-null; projectiles are never members.</li>
 *   <li><b>Leave (C-1):</b> removes only if {@code e.isRemoved()}. A demotion to HIDDEN keeps the
 *       member (a re-promotion posts no Join).</li>
 *   <li><b>Armed</b> when {@code temperature.entityContact.enabled}, the table has entity sources and
 *       some block implements {@code ThermalContactReceiver}. Disarmed: sets and ledgers cleared, joins
 *       return after one volatile read.</li>
 *   <li><b>Probe loop</b> ({@link #onLevelTickEnd}): member count 0 returns at once; otherwise only
 *       bucket {@code floorMod(-gameTime, interval)}: drop if {@code isRemoved()} (mandatory cleanup:
 *       a hidden entity unloaded with its chunk posts no Leave), skip unless
 *       {@code isPositionEntityTicking}, receiver-section pre-reject with
 *       {@code maybeHas(snapshot.receiverPredicate())} over <b>every</b> chunk section the actual probe
 *       slabs intersect, enumerated from the slabs' block bounds and deduplicated (no fixed "1 to 4"
 *       bound: a large modded entity can span many sections; truncating would miss contacts; a null
 *       {@code getChunkNow} chunk rejects its sections, a {@code GlobalPalette} section always passes;
 *       RECONCILIATION-WF2 S1-M3), then probe the slabs (e = 0.05; under only if
 *       {@code onGround()}; no corners; each (pos, face) once) and, per accepted cell, record in the
 *       ledger and {@code scheduleTick(pos, block, contactDelay(state))}. Also sweeps the level's
 *       ledger every {@code ledgerSweepInterval} ticks while it is non-empty.</li>
 *   <li><b>On every build</b> ({@link #onSnapshotPublished}): re-evaluate arming, cache the probe
 *       interval, re-scan {@code getAllEntities()} of every server level and re-bucket.</li>
 * </ul>
 * Server thread only.
 *
 * <p><b>Implementation notes (lane L5).</b>
 * <ul>
 *   <li>Arming also needs the kill switch ({@code TemperatureGate.enabled()}, RECONCILIATION R-7).
 *       The armed state is the armed snapshot itself, in one volatile field, so a join costs one
 *       volatile read when disarmed.</li>
 *   <li>A bucket is a plain {@code Entity[]} plus a level-wide identity index (entity to packed
 *       bucket and slot) with swap-remove, so the per-tick loop iterates without an iterator object
 *       and the probe path allocates nothing until a receiver accepts a contact.</li>
 *   <li>The re-scan on a build also keeps the surviving members of the previous buckets:
 *       {@code getAllEntities()} lists only visible entities, and a HIDDEN member re-promoted later
 *       posts no Join (C-1), so dropping it at a rebuild would lose it for good. An entity that
 *       became eligible only with this build and sat HIDDEN during it is picked up by the settle
 *       re-scans 20, 100 and 600 ticks later (Sol S2-3, partial; see {@code settleRescan}).</li>
 *   <li>Cells and sections are read only from {@code getChunkNow} FULL chunks, never through
 *       {@code Level#isLoaded}/{@code getBlockState}, which can enter the blocking chunk path
 *       (Sol S2-1).</li>
 *   <li>A contact is scheduled only when the ledger accepted it: at the cap the receiver would read
 *       "no contact" anyway.</li>
 *   <li>Projectile contact needs the tracker armed too (the disarmed state records nothing).</li>
 * </ul>
 *
 * <p>Owner: lane L5.
 */
public final class ThermalEntityTracker {

    /** Probe slab thickness (blocks). */
    private static final double E = 0.05D;
    /** Upper-bound shrink, so a cell that only touches a slab edge is excluded. */
    private static final double EDGE = 1.0E-7D;

    /** Slab order: under, over, then the four sides; the receiver face each slab reports. */
    private static final Direction[] SLAB_FACE = {
            Direction.UP,     // under slab: the cell below, touched on its top face
            Direction.DOWN,   // over slab: the cell above, touched on its bottom face
            Direction.SOUTH,  // north slab (-z): the cell to the north, touched on its south face
            Direction.NORTH,  // south slab (+z)
            Direction.EAST,   // west slab (-x)
            Direction.WEST    // east slab (+x)
    };
    private static final int SLABS = 6;

    /** The armed snapshot, or null when disarmed. The one volatile read on the join path. */
    private static volatile ThermalSnapshot armed;
    /** Probe interval cached at the last build; 0 = no build yet (config is used). */
    private static volatile int cachedInterval;
    /** Ledger sweep interval cached at the last build. */
    private static int sweepInterval = 20;

    private static Reference2ObjectOpenHashMap<ServerLevel, LevelTrack> tracks = new Reference2ObjectOpenHashMap<>();

    // Probe scratch (server thread only; never handed out).
    /** Slab bounds: {@code minX, minY, minZ, maxX, maxY, maxZ} per slab. */
    private static final double[] SLAB = new double[SLABS * 6];
    /** Block bounds of each slab: {@code x0, y0, z0, x1, y1, z1}. */
    private static final int[] CELLS = new int[SLABS * 6];
    /** Section keys the current pre-reject may hold in {@link #SEEN} before switching to {@link #SEEN_BIG}. */
    private static final int SEEN_LINEAR = 16;
    /** Section keys already tested by the current pre-reject (linear phase). */
    private static final long[] SEEN = new long[SEEN_LINEAR];
    private static int seenCount;
    /** Section keys of the current pre-reject once more than {@link #SEEN_LINEAR} were visited. */
    private static final LongOpenHashSet SEEN_BIG = new LongOpenHashSet(64);
    private static boolean seenBig;

    /**
     * Settle re-scans after a build (Sol S2-3, partial): delays in ticks between the re-scans of
     * {@code getAllEntities()} that pick up an entity which sat in a HIDDEN section during the build
     * and was re-promoted (no Join) before vanilla unloaded it.
     */
    private static final int[] RESCAN_DELAYS = {20, 80, 500};
    private static final BlockPos.MutableBlockPos CURSOR = new BlockPos.MutableBlockPos();

    private ThermalEntityTracker() {}

    // ------------------------------------------------------------------ per-level buckets

    /** One level's phase buckets. */
    private static final class LevelTrack {
        final int interval;
        final Entity[][] buckets;
        final int[] sizes;
        /** entity -> {@code (slot << 6) | bucket}; interval is at most 40, so 6 bits hold the bucket. */
        final Reference2IntOpenHashMap<Entity> index = new Reference2IntOpenHashMap<>();
        int count;
        /** Game time of the next settle re-scan ({@link #RESCAN_DELAYS}); {@code Long.MAX_VALUE} = none. */
        long nextRescan = Long.MAX_VALUE;
        /** Index into {@link #RESCAN_DELAYS} of the next settle re-scan. */
        int rescanStage;

        LevelTrack(int interval) {
            this.interval = interval;
            this.buckets = new Entity[interval][];
            for (int b = 0; b < interval; b++) buckets[b] = new Entity[8];
            this.sizes = new int[interval];
            index.defaultReturnValue(-1);
        }

        void add(Entity e) {
            if (index.containsKey(e)) return;
            int b = Math.floorMod(e.getId(), interval);
            int slot = sizes[b];
            if (slot == buckets[b].length) buckets[b] = Arrays.copyOf(buckets[b], slot * 2);
            buckets[b][slot] = e;
            sizes[b] = slot + 1;
            index.put(e, (slot << 6) | b);
            count++;
        }

        void remove(Entity e) {
            int packed = index.getInt(e);
            if (packed >= 0) removeAt(packed & 63, packed >>> 6);
        }

        /** Swap-remove: the bucket's last member moves into {@code slot}. */
        void removeAt(int b, int slot) {
            Entity[] arr = buckets[b];
            int last = sizes[b] - 1;
            index.removeInt(arr[slot]);
            if (slot != last) {
                Entity moved = arr[last];
                arr[slot] = moved;
                index.put(moved, (slot << 6) | b);
            }
            arr[last] = null;
            sizes[b] = last;
            count--;
        }
    }

    private static boolean qualifies(ThermalSnapshot snapshot, Entity entity) {
        return !entity.isRemoved()
                && snapshot.forEntity(entity.getType()) != null
                && !(entity instanceof Projectile);
    }

    // ------------------------------------------------------------------ lifecycle delegates

    /** {@code EntityJoinLevelEvent} (priority LOWEST, server levels only). */
    public static void onEntityJoin(Entity entity, ServerLevel level) {
        ThermalSnapshot snapshot = armed;
        if (snapshot == null) return;
        if (snapshot.forEntity(entity.getType()) == null || entity instanceof Projectile) return;
        LevelTrack track = tracks.get(level);
        if (track == null) {
            track = new LevelTrack(effectiveInterval());
            tracks.put(level, track);
        }
        track.add(entity);
    }

    /** {@code EntityLeaveLevelEvent} (server levels only): removes the member only if {@code entity.isRemoved()}. */
    public static void onEntityLeave(Entity entity, ServerLevel level) {
        if (armed == null || !entity.isRemoved()) return;
        LevelTrack track = tracks.get(level);
        if (track != null) track.remove(entity);
    }

    /** {@code LevelTickEvent} END (server levels only): the probe loop and the ledger sweep. */
    public static void onLevelTickEnd(ServerLevel level) {
        ThermalSnapshot snapshot = armed;
        if (snapshot == null) return;
        long gameTime = level.getGameTime();
        LevelTrack track = tracks.get(level);
        if (track != null && gameTime >= track.nextRescan) settleRescan(level, snapshot, track, gameTime);
        if (track != null && track.count > 0) {
            probeBucket(level, snapshot, track, Math.floorMod(-gameTime, track.interval));
        }
        if (gameTime % sweepInterval == 0L && ContactLedger.size(level) > 0) ContactLedger.sweep(level);
    }

    /** {@code LevelEvent.Unload} (server levels only): drops that level's buckets. */
    public static void onLevelUnload(ServerLevel level) {
        tracks.remove(level);
    }

    /** {@code ServerStoppedEvent}: drops every level's buckets and the armed state. */
    public static void onServerStopped() {
        armed = null;
        tracks.clear();
        cachedInterval = 0;
        sweepInterval = 20;
    }

    /**
     * Called by the build ({@link ThermalRegistry}) right after a snapshot is published: re-arm,
     * cache the interval, re-scan and re-bucket every server level's entities. Server thread.
     */
    public static void onSnapshotPublished(MinecraftServer server, ThermalSnapshot snapshot) {
        int interval = TemperatureConfig.probeInterval();
        cachedInterval = interval;
        sweepInterval = TemperatureConfig.ledgerSweepInterval();
        ContactLedger.cacheConfig();

        boolean arm = snapshot != null
                && TemperatureGate.enabled()
                && TemperatureConfig.isEntityContactEnabled()
                && snapshot.hasEntitySources()
                && snapshot.hasContactReceivers();
        if (!arm) {
            armed = null;
            tracks.clear();
            ContactLedger.clearAll();
            return;
        }

        Reference2ObjectOpenHashMap<ServerLevel, LevelTrack> previous = tracks;
        Reference2ObjectOpenHashMap<ServerLevel, LevelTrack> rebuilt = new Reference2ObjectOpenHashMap<>();
        if (server != null) {
            for (ServerLevel level : server.getAllLevels()) {
                LevelTrack track = new LevelTrack(interval);
                LevelTrack old = previous.get(level);
                if (old != null) {
                    // Keep surviving members (a HIDDEN member is not in getAllEntities and posts no Join later).
                    for (int b = 0; b < old.interval; b++) {
                        Entity[] arr = old.buckets[b];
                        for (int i = 0, n = old.sizes[b]; i < n; i++) {
                            if (qualifies(snapshot, arr[i])) track.add(arr[i]);
                        }
                    }
                }
                for (Entity entity : level.getAllEntities()) {
                    if (qualifies(snapshot, entity)) track.add(entity);
                }
                track.rescanStage = 0;
                track.nextRescan = level.getGameTime() + RESCAN_DELAYS[0];
                rebuilt.put(level, track);
            }
        }
        tracks = rebuilt;
        armed = snapshot;
    }

    /**
     * One settle re-scan (Sol S2-3, partial fix). A qualifying entity that sat in a HIDDEN entity
     * section during the build is in neither the previous buckets (it did not qualify then) nor
     * {@code getAllEntities()}, and its re-promotion posts no Join. Vanilla unloads a HIDDEN chunk's
     * entities on the next entity-manager tick (later only while that chunk's entity I/O is
     * pending), and a later reload posts a Join; so the only entity that can be missed is one
     * re-promoted inside that window, and it is visible again afterwards. Re-scanning the visible
     * entities a few times after the build picks it up. {@code add} is idempotent. Enumerating the
     * HIDDEN sections themselves would need reflection into the private
     * {@code ServerLevel.entityManager}, which NML does not do.
     */
    private static void settleRescan(ServerLevel level, ThermalSnapshot snapshot, LevelTrack track, long gameTime) {
        for (Entity entity : level.getAllEntities()) {
            if (qualifies(snapshot, entity)) track.add(entity);
        }
        int stage = ++track.rescanStage;
        track.nextRescan = stage < RESCAN_DELAYS.length ? gameTime + RESCAN_DELAYS[stage] : Long.MAX_VALUE;
    }

    // ------------------------------------------------------------------ probe loop

    private static void probeBucket(ServerLevel level, ThermalSnapshot snapshot, LevelTrack track, int b) {
        Entity[] arr = track.buckets[b];
        // Downward, so a swap-remove only moves an already-visited member into the current slot.
        for (int i = track.sizes[b] - 1; i >= 0; i--) {
            Entity entity = arr[i];
            if (entity.isRemoved()) {
                track.removeAt(b, i);
                continue;
            }
            if (!level.isPositionEntityTicking(entity.blockPosition())) continue;
            ThermalSource source = snapshot.forEntity(entity.getType());
            if (source == null) continue; // re-bucketed on every build, so this is only a guard
            if (TemperatureCounters.COUNTERS) TemperatureCounters.trackerProbes++;
            probe(level, snapshot, entity, source);
        }
    }

    /** Probes one member: slab geometry, receiver-section pre-reject, then the cell reads. */
    private static void probe(ServerLevel level, ThermalSnapshot snapshot, Entity entity, ThermalSource source) {
        AABB bb = entity.getBoundingBox();
        int first = entity.onGround() ? 0 : 1;
        fillSlabs(bb);
        if (!anyReceiverSection(level, snapshot.receiverPredicate(), first)) return;
        float strength = source.strength();
        for (int s = first; s < SLABS; s++) probeSlab(level, s, strength);
    }

    /** Fills {@link #SLAB} and {@link #CELLS} for every slab of {@code bb} (v2.1 section 5.3 probe geometry). */
    private static void fillSlabs(AABB bb) {
        double x0 = bb.minX, y0 = bb.minY, z0 = bb.minZ, x1 = bb.maxX, y1 = bb.maxY, z1 = bb.maxZ;
        setSlab(0, x0, y0 - E, z0, x1, y0, z1);       // under  -> UP
        setSlab(1, x0, y1, z0, x1, y1 + E, z1);       // over   -> DOWN
        setSlab(2, x0, y0, z0 - E, x1, y1, z0);       // north  -> SOUTH
        setSlab(3, x0, y0, z1, x1, y1, z1 + E);       // south  -> NORTH
        setSlab(4, x0 - E, y0, z0, x0, y1, z1);       // west   -> EAST
        setSlab(5, x1, y0, z0, x1 + E, y1, z1);       // east   -> WEST
    }

    private static void setSlab(int s, double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        int o = s * 6;
        SLAB[o] = minX;
        SLAB[o + 1] = minY;
        SLAB[o + 2] = minZ;
        SLAB[o + 3] = maxX;
        SLAB[o + 4] = maxY;
        SLAB[o + 5] = maxZ;
        CELLS[o] = Mth.floor(minX);
        CELLS[o + 1] = Mth.floor(minY);
        CELLS[o + 2] = Mth.floor(minZ);
        CELLS[o + 3] = Mth.floor(maxX - EDGE);
        CELLS[o + 4] = Mth.floor(maxY - EDGE);
        CELLS[o + 5] = Mth.floor(maxZ - EDGE);
    }

    /**
     * Receiver-section pre-reject (E-4): every chunk section any probed slab intersects, deduplicated.
     * True as soon as one section may hold a receiver state. A null {@code getChunkNow} chunk rejects
     * its sections; sections outside the build height hold no blocks and reject.
     */
    private static boolean anyReceiverSection(ServerLevel level, Predicate<BlockState> receivers, int first) {
        resetSeen();
        int minSection = level.getMinSection();
        int maxSection = level.getMaxSection() - 1;
        ServerChunkCache chunks = level.getChunkSource();
        for (int s = first; s < SLABS; s++) {
            int o = s * 6;
            if (CELLS[o + 3] < CELLS[o] || CELLS[o + 4] < CELLS[o + 1] || CELLS[o + 5] < CELLS[o + 2]) continue;
            int sx0 = SectionPos.blockToSectionCoord(CELLS[o]);
            int sx1 = SectionPos.blockToSectionCoord(CELLS[o + 3]);
            int sy0 = Math.max(SectionPos.blockToSectionCoord(CELLS[o + 1]), minSection);
            int sy1 = Math.min(SectionPos.blockToSectionCoord(CELLS[o + 4]), maxSection);
            int sz0 = SectionPos.blockToSectionCoord(CELLS[o + 2]);
            int sz1 = SectionPos.blockToSectionCoord(CELLS[o + 5]);
            if (sy1 < sy0) continue;
            for (int sx = sx0; sx <= sx1; sx++) {
                for (int sz = sz0; sz <= sz1; sz++) {
                    LevelChunk chunk = null;
                    boolean fetched = false;
                    for (int sy = sy0; sy <= sy1; sy++) {
                        if (!markSeen(SectionPos.asLong(sx, sy, sz))) continue;
                        if (!fetched) {
                            chunk = chunks.getChunkNow(sx, sz);
                            fetched = true;
                        }
                        if (chunk == null) continue;
                        LevelChunkSection section = chunk.getSection(level.getSectionIndexFromSectionY(sy));
                        if (section.hasOnlyAir()) continue;
                        if (section.maybeHas(receivers)) return true;
                    }
                }
            }
        }
        return false;
    }

    /** Starts a new pre-reject: forgets every section key seen by the previous one. */
    private static void resetSeen() {
        seenCount = 0;
        if (seenBig) {
            SEEN_BIG.clear();
            seenBig = false;
        }
    }

    /**
     * Records {@code key} for the current pre-reject (Sol S2-4). Up to {@link #SEEN_LINEAR} keys
     * (every ordinary mob: at most 8 sections) are a linear scan of a fixed array; past that the
     * keys move into a primitive hash set, so an entity spanning S sections costs O(S), not O(S^2).
     *
     * @return true if {@code key} was not yet seen by the current pre-reject
     */
    private static boolean markSeen(long key) {
        if (!seenBig) {
            for (int i = 0; i < seenCount; i++) {
                if (SEEN[i] == key) return false;
            }
            if (seenCount < SEEN_LINEAR) {
                SEEN[seenCount++] = key;
                return true;
            }
            for (int i = 0; i < seenCount; i++) SEEN_BIG.add(SEEN[i]);
            seenBig = true;
        }
        return SEEN_BIG.add(key);
    }

    /** Reads every cell of slab {@code s}; each accepted receiver cell is recorded and its tick scheduled. */
    private static void probeSlab(ServerLevel level, int s, float strength) {
        int o = s * 6;
        int x0 = CELLS[o], z0 = CELLS[o + 2];
        int x1 = CELLS[o + 3], z1 = CELLS[o + 5];
        // Cells outside the build height hold no blocks (Level#isLoaded answered false for them).
        int y0 = Math.max(CELLS[o + 1], level.getMinBuildHeight());
        int y1 = Math.min(CELLS[o + 4], level.getMaxBuildHeight() - 1);
        Direction face = SLAB_FACE[s];
        AABB box = null;
        ServerChunkCache chunks = level.getChunkSource();
        // FULL chunk per column through getChunkNow, never Level#getBlockState (Sol S2-1).
        int chunkX = Integer.MIN_VALUE, chunkZ = Integer.MIN_VALUE;
        LevelChunk chunk = null;
        for (int y = y0; y <= y1; y++) {
            for (int x = x0; x <= x1; x++) {
                for (int z = z0; z <= z1; z++) {
                    int cx = x >> 4, cz = z >> 4;
                    if (cx != chunkX || cz != chunkZ) {
                        chunk = chunks.getChunkNow(cx, cz);
                        chunkX = cx;
                        chunkZ = cz;
                    }
                    if (chunk == null) continue;
                    CURSOR.set(x, y, z);
                    BlockState state = chunk.getBlockState(CURSOR);
                    if (TemperatureCounters.COUNTERS) TemperatureCounters.probeCellReads++;
                    Block block = state.getBlock();
                    if (!(block instanceof ThermalContactReceiver receiver)) continue;
                    BlockPos pos = CURSOR.immutable(); // handed to the receiver and kept by the tick scheduler
                    if (box == null) box = new AABB(SLAB[o], SLAB[o + 1], SLAB[o + 2], SLAB[o + 3], SLAB[o + 4], SLAB[o + 5]);
                    if (!receiver.acceptsContact(state, pos, face, box)) continue;
                    if (ContactLedger.record(level, pos, face, strength)) {
                        level.scheduleTick(pos, block, receiver.contactDelay(state));
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ contact entry points

    /**
     * {@code ThermalContacts.fromProjectile} after the gate: resolves the projectile type's source,
     * records it on {@code hit.getDirection()} if the hit block is a receiver that accepts it, and
     * schedules the receiver's tick.
     */
    public static void fromProjectile(ServerLevel level, BlockState state, BlockHitResult hit, Projectile projectile) {
        ThermalSnapshot snapshot = armed;
        if (snapshot == null) return;
        ThermalSource source = snapshot.forEntity(projectile.getType());
        if (source == null) return;
        Block block = state.getBlock();
        if (!(block instanceof ThermalContactReceiver receiver)) return;
        BlockPos pos = hit.getBlockPos().immutable();
        Direction face = hit.getDirection();
        if (!receiver.acceptsContact(state, pos, face, faceSlab(pos, face))) return;
        if (ContactLedger.record(level, pos, face, source.strength())) {
            level.scheduleTick(pos, block, receiver.contactDelay(state));
        }
    }

    /** The 0.05-thick slab just inside {@code pos} on {@code face} (the projectile's contact box). */
    private static AABB faceSlab(BlockPos pos, Direction face) {
        double x0 = pos.getX(), y0 = pos.getY(), z0 = pos.getZ();
        double x1 = x0 + 1.0D, y1 = y0 + 1.0D, z1 = z0 + 1.0D;
        switch (face) {
            case DOWN -> y1 = y0 + E;
            case UP -> y0 = y1 - E;
            case NORTH -> z1 = z0 + E;
            case SOUTH -> z0 = z1 - E;
            case WEST -> x1 = x0 + E;
            case EAST -> x0 = x1 - E;
        }
        return new AABB(x0, y0, z0, x1, y1, z1);
    }

    /** {@code 2 * probeInterval + 1}, from the interval cached at the last build (config before the first build). */
    public static int ttlTicks() {
        return 2 * effectiveInterval() + 1;
    }

    // ------------------------------------------------------------------ state (debug command, tests)

    /** Whether the tracker is armed for the current snapshot. */
    public static boolean isArmed() {
        return armed != null;
    }

    /** The probe interval (bucket count) in effect. */
    public static int probeInterval() {
        return effectiveInterval();
    }

    private static int effectiveInterval() {
        int interval = cachedInterval;
        return interval > 0 ? interval : TemperatureConfig.probeInterval();
    }

    /** Members tracked in {@code level} (all buckets). */
    public static int memberCount(ServerLevel level) {
        LevelTrack track = tracks.get(level);
        return track == null ? 0 : track.count;
    }

    /** Whether {@code entity} is a member of {@code level}'s buckets (GT5b). */
    public static boolean isMember(ServerLevel level, Entity entity) {
        LevelTrack track = tracks.get(level);
        return track != null && track.index.containsKey(entity);
    }
}
