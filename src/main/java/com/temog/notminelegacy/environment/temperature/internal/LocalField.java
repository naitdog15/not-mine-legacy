package com.temog.notminelegacy.environment.temperature.internal;

import com.temog.notminelegacy.api.thermal.CandidateResult;
import com.temog.notminelegacy.environment.temperature.NmlTemperature;
import com.temog.notminelegacy.environment.temperature.TemperatureSample;
import com.temog.notminelegacy.environment.temperature.ThermalEmitter;
import com.temog.notminelegacy.environment.temperature.ThermalSource;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

import javax.annotation.Nullable;
import java.util.Arrays;
import java.util.function.Predicate;

/**
 * Not API. The block/fluid thermal field (v2.1 section 5.1). Every method is called by the facade
 * after the gate passed, so {@code level} is the server thread's level; each answers the
 * unavailable value ({@code NaN} / null) when there is no snapshot.
 *
 * <ul>
 *   <li><b>Cell value:</b> one identity probe on the source cell's state in
 *       {@link ThermalSnapshot#cell}: an emitter is asked {@code thermalEmit(state, level, c,
 *       emissionDirection)} (with {@code TemperatureGate.insideEmitter} set around the call when
 *       {@code ASSERT_EMITTERS}); a STATIC source counts if it {@code emitsToward(emissionDirection)}
 *       (own and ranged cells skip the test); absent counts nothing.</li>
 *   <li><b>Directions:</b> {@code sourcePos = pos.relative(receiverFace)},
 *       {@code emissionDirection = receiverFace.getOpposite()}; own and non-face ranged cells use
 *       {@code null}.</li>
 *   <li><b>Contact scope</b> ({@link #local}, face reads): own cell + 6 faces, full strength,
 *       read from the {@code getChunkNow} FULL chunk (never {@code Level#getBlockState}, Sol S2-1);
 *       an absent neighbour contributes 0.</li>
 *   <li><b>Ranged scope</b> ({@link #localRanged}): Chebyshev cube of {@code min(r, maxRange)};
 *       per column {@code ServerChunkCache#getChunkNow} (null = skip), per section skip
 *       {@code hasOnlyAir()}, pre-reject with {@code maybeHas(snapshot.rangedPredicate())}, then read
 *       states from the section. Never {@code Level#getBlockState} in the ranged part.</li>
 *   <li><b>Combination:</b> strongest per sign, {@code heat = max(positive)},
 *       {@code cold = min(negative)}, {@code net = heat + cold}.</li>
 *   <li><b>Dominant tie rule:</b> own cell; faces in {@code Direction.values()} order; ranged cells by
 *       increasing distance, then y, z, x ascending; a later cell replaces only if strictly stronger.</li>
 * </ul>
 *
 * <p><b>One scan routine.</b> {@link #local}, {@link #localRanged}, {@link #effective},
 * {@link #sample} and {@link #diagnose} all run {@link #scan}, so their heat, cold and dominant
 * answers can never disagree. The ranged part visits cells in chunk/section order, not in tie
 * order; the tie rule is applied through an explicit order key per cell (own 0, faces 1..6, ranged
 * cells keyed by distance, then y, z, x), and an equally strong cell replaces the current dominant
 * only when its key is smaller. That gives exactly the answer of a scan in tie order.
 *
 * <p><b>Allocation.</b> The scan accumulates into one private static scratch object (server thread
 * only, behind the facade gate), with the dominant cells as packed {@code long}s, so the
 * {@code sample} path allocates only its one record. A nested scan (an emitter or provider that
 * breaks its contract and queries NML from inside a scan) gets its own scratch instance instead
 * of clobbering the outer one. A ranged cell allocates a {@link BlockPos} only when its state is an
 * emitter (the emitter must receive an immutable position).
 *
 * <p>Owner: lane L4.
 */
public final class LocalField {

    /** {@code Direction.values()} copied once; the face scan order of the tie rule. */
    private static final Direction[] FACES = Direction.values();

    /** Order key of the own cell. Faces are {@code 1 + ordinal}; ranged cells start at {@link #RANGED_KEY_BASE}. */
    private static final int OWN_KEY = 0;
    private static final int RANGED_KEY_BASE = 1 + 6;
    /** Offsets lie in [-MAX_RANGE, MAX_RANGE]: 9 values per axis. */
    private static final int AXIS_SPAN = 2 * ThermalSource.MAX_RANGE + 1;

    /** The scratch of the outermost scan. Server thread only. */
    private static final Scan SHARED = new Scan();
    /** Scan nesting depth; above 0 a nested scan gets a fresh scratch. Server thread only. */
    private static int scanDepth;
    /**
     * Face-read cursor for {@link #faceContribution} / {@link #faceSource}. Only read before an
     * emitter call (an emitter gets an immutable copy), so a nested face read cannot corrupt it.
     */
    private static final BlockPos.MutableBlockPos FACE_CURSOR = new BlockPos.MutableBlockPos();

    private LocalField() {}

    // ------------------------------------------------------------------ face reads

    /** One face cell at full contact strength; 0 for none or an unloaded neighbour. */
    public static float faceContribution(ServerLevel level, BlockPos pos, Direction receiverFace) {
        ThermalSnapshot snap = ThermalRegistry.current();
        if (snap == null) return Float.NaN;
        ThermalSource src = contactSource(snap, level, FACE_CURSOR.setWithOffset(pos, receiverFace), receiverFace.getOpposite());
        return src == null ? 0.0F : src.strength();
    }

    /** The shared source behind {@link #faceContribution}, or null. */
    @Nullable
    public static ThermalSource faceSource(ServerLevel level, BlockPos pos, Direction receiverFace) {
        ThermalSnapshot snap = ThermalRegistry.current();
        if (snap == null) return null;
        return contactSource(snap, level, FACE_CURSOR.setWithOffset(pos, receiverFace), receiverFace.getOpposite());
    }

    // ------------------------------------------------------------------ local field

    /** Contact scope (own cell + 6 faces), strongest per sign, net. */
    public static float local(ServerLevel level, BlockPos pos) {
        ThermalSnapshot snap = ThermalRegistry.current();
        if (snap == null) return Float.NaN;
        return scanNet(snap, level, pos, 0);
    }

    /**
     * Ranged scope, net.
     *
     * @param radius already clamped to [0, 4] by the facade; 0 is exactly {@link #local}
     */
    public static float localRanged(ServerLevel level, BlockPos pos, int radius) {
        ThermalSnapshot snap = ThermalRegistry.current();
        if (snap == null) return Float.NaN;
        return scanNet(snap, level, pos, effectiveRadius(snap, radius));
    }

    /** {@code AmbientProviders.ambient + local}; {@code NaN} if either is {@code NaN}. */
    public static float effective(ServerLevel level, BlockPos pos) {
        ThermalSnapshot snap = ThermalRegistry.current();
        if (snap == null) return Float.NaN;
        float ambient = AmbientProviders.ambient(level, pos);
        if (Float.isNaN(ambient)) return Float.NaN;
        float local = scanNet(snap, level, pos, 0);
        if (Float.isNaN(local)) return Float.NaN;
        return ambient + local;
    }

    /**
     * The shared frame: {@code biomeBase}, {@link AmbientProviders#ambientFrame} (and its exposure),
     * one scan collecting heat, cold and both dominant sources, {@code getGameTime()}. One record.
     *
     * @param radius already clamped to [0, 4] by the facade
     * @return null when there is no snapshot
     */
    @Nullable
    public static TemperatureSample sample(ServerLevel level, BlockPos pos, int radius) {
        ThermalSnapshot snap = ThermalRegistry.current();
        if (snap == null) return null;
        float biomeBase = NmlTemperature.biomeBase(level, pos);
        float ambient = AmbientProviders.ambientFrame(level, pos);
        boolean exposed = AmbientProviders.frameExposed();
        int r = effectiveRadius(snap, radius);
        Scan s = acquire();
        try {
            scan(s, snap, level, pos, r);
            return new TemperatureSample(biomeBase, ambient, s.heat, s.cold, exposed,
                    s.heatSrc, s.coldSrc, level.getGameTime());
        } finally {
            release(s);
        }
    }

    /**
     * Debug-only diagnostic read (RECONCILIATION-WF2 S1-B) for the debug command's {@code at} and
     * {@code sources}: the same frame as {@link #sample} plus the solid-roof depth
     * ({@link AmbientProviders#frameDepth()}) and the cell position of each dominant source. Must
     * share {@link #sample}'s private scan routine (same scan order, same tie rule), so
     * {@code diagnose} and {@code sample} can never disagree. The scan may track the dominant cells
     * as packed {@code long}s in private scratch fields, so the {@code sample} path still allocates
     * only its one record; {@code diagnose} converts them with {@code BlockPos.of}. The caller
     * (the debug command) has already passed {@code TemperatureGate.pass(level)}.
     *
     * @param radius already clamped to [0, 4] by the caller
     * @return null when there is no snapshot
     */
    @Nullable
    public static TemperatureDiagnostics diagnose(ServerLevel level, BlockPos pos, int radius) {
        ThermalSnapshot snap = ThermalRegistry.current();
        if (snap == null) return null;
        float biomeBase = NmlTemperature.biomeBase(level, pos);
        float ambient = AmbientProviders.ambientFrame(level, pos);
        boolean exposed = AmbientProviders.frameExposed();
        int depth = AmbientProviders.frameDepth();
        int r = effectiveRadius(snap, radius);
        Scan s = acquire();
        try {
            scan(s, snap, level, pos, r);
            BlockPos heatPos = s.heatSrc == null ? null : BlockPos.of(s.heatPos);
            BlockPos coldPos = s.coldSrc == null ? null : BlockPos.of(s.coldPos);
            return new TemperatureDiagnostics(biomeBase, ambient, s.heat, s.cold, exposed, depth,
                    s.heatSrc, heatPos, s.coldSrc, coldPos, r, level.getGameTime());
        } finally {
            release(s);
        }
    }

    // ------------------------------------------------------------------ scan

    /** The radius actually scanned: {@code min(radius, maxRange)}, never negative. */
    private static int effectiveRadius(ThermalSnapshot snap, int radius) {
        return Math.max(0, Math.min(radius, snap.maxRange()));
    }

    /** Runs the shared scan and answers only the net value. */
    private static float scanNet(ThermalSnapshot snap, ServerLevel level, BlockPos pos, int r) {
        Scan s = acquire();
        try {
            scan(s, snap, level, pos, r);
            return s.heat + s.cold;
        } finally {
            release(s);
        }
    }

    private static Scan acquire() {
        return scanDepth++ == 0 ? SHARED : new Scan();
    }

    private static void release(Scan s) {
        scanDepth--;
    }

    /**
     * The one scan routine: contact scope (own cell, then the faces in {@code Direction.values()}
     * order), then, when {@code r >= 1}, every other cell of the Chebyshev cube of radius
     * {@code r} read from chunk sections.
     *
     * @param r the effective radius ({@code min(requested, maxRange)}); 0 = contact scope only
     */
    private static void scan(Scan s, ThermalSnapshot snap, ServerLevel level, BlockPos pos, int r) {
        s.reset();
        final int px = pos.getX();
        final int py = pos.getY();
        final int pz = pos.getZ();

        // Own cell: emission direction null.
        ThermalSource own = contactSource(snap, level, pos, null);
        if (own != null) s.offer(own, own.strength(), OWN_KEY, px, py, pz);

        // Faces, with their real emission direction (E-3), at full strength.
        for (int i = 0; i < FACES.length; i++) {
            Direction face = FACES[i];
            // Scratch cursor (no allocation on STATIC paths); an emitter gets an immutable copy.
            ThermalSource src = contactSource(snap, level, s.cursor.setWithOffset(pos, face), face.getOpposite());
            if (src != null) {
                s.offer(src, src.strength(), 1 + i,
                        px + face.getStepX(), py + face.getStepY(), pz + face.getStepZ());
            }
        }

        if (r >= 1) scanRanged(s, snap, level, px, py, pz, r);
    }

    /**
     * The ranged part: every cell of the cube except the own cell and the 6 faces (already counted
     * by the contact part), read straight from {@link LevelChunkSection}s. Never loads a chunk and
     * never calls {@code Level#getBlockState}.
     */
    private static void scanRanged(Scan s, ThermalSnapshot snap, ServerLevel level,
                                   int px, int py, int pz, int r) {
        final int minY = Math.max(py - r, level.getMinBuildHeight());
        final int maxY = Math.min(py + r, level.getMaxBuildHeight() - 1);
        if (minY > maxY) return;
        if (LocatorHook.usable() != null && scanRangedLocated(s, snap, level, px, py, pz, r, minY, maxY)) return;

        final Predicate<BlockState> ranged = snap.rangedPredicate();
        final ServerChunkCache chunks = level.getChunkSource();
        final int minX = px - r;
        final int maxX = px + r;
        final int minZ = pz - r;
        final int maxZ = pz + r;

        for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
            final int x0 = Math.max(minX, cx << 4);
            final int x1 = Math.min(maxX, (cx << 4) + 15);
            for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) {
                LevelChunk chunk = chunks.getChunkNow(cx, cz);
                if (chunk == null) continue; // absent column: skip, never load
                final int z0 = Math.max(minZ, cz << 4);
                final int z1 = Math.min(maxZ, (cz << 4) + 15);
                for (int sy = minY >> 4; sy <= maxY >> 4; sy++) {
                    LevelChunkSection section = chunk.getSection(chunk.getSectionIndexFromSectionY(sy));
                    if (section.hasOnlyAir()) continue;
                    if (!section.maybeHas(ranged)) continue;
                    final int y0 = Math.max(minY, sy << 4);
                    final int y1 = Math.min(maxY, (sy << 4) + 15);
                    for (int y = y0; y <= y1; y++) {
                        final int dy = y - py;
                        final int ady = Math.abs(dy);
                        for (int z = z0; z <= z1; z++) {
                            final int dz = z - pz;
                            final int adz = Math.abs(dz);
                            for (int x = x0; x <= x1; x++) {
                                final int dx = x - px;
                                final int adx = Math.abs(dx);
                                // Own cell (sum 0) and faces (sum 1) belong to the contact part.
                                if (adx + ady + adz <= 1) continue;
                                BlockState state = section.getBlockState(x & 15, y & 15, z & 15);
                                Object entry = snap.cell(state);
                                if (entry == null) continue;
                                ThermalSource src;
                                if (entry instanceof ThermalSource st) {
                                    src = st; // ranged cells skip the faceMask test
                                } else if (entry instanceof ThermalEmitter emitter) {
                                    src = emit(emitter, state, level, new BlockPos(x, y, z), null);
                                    if (src == null) continue;
                                } else {
                                    continue;
                                }
                                final int d = Math.max(adx, Math.max(ady, adz));
                                if (src.range() < d) continue; // beyond the faces: counts only when range >= d
                                s.offer(src, src.atDistance(d), rangedKey(d, dx, dy, dz), x, y, z);
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * The ranged part driven by a registered {@code ThermalCandidateLocator}. The locator only says
     * where to look: every candidate is re-checked against the box, the own/face cells, the loaded
     * chunk and the live block state, and then goes through the same value, range and tie logic as the
     * walk. Candidates are visited in the walk's order (chunk x, chunk z, section y, then y, z, x), so
     * even the order of emitter calls matches.
     *
     * @return false when the locator could not answer (nothing was offered); the caller then walks
     */
    private static boolean scanRangedLocated(Scan s, ThermalSnapshot snap, ServerLevel level,
                                             int px, int py, int pz, int r, int minY, int maxY) {
        final LocatorHook.Registration reg = LocatorHook.usable();
        if (reg == null) return false;
        final int minX = px - r;
        final int maxX = px + r;
        final int minZ = pz - r;
        final int maxZ = pz + r;
        final long generation = snap.generation();
        final CandidateResult result;
        try {
            result = reg.locator().locate(level, new BoundingBox(minX, minY, minZ, maxX, maxY, maxZ), generation);
        } catch (Throwable t) {
            LocatorHook.fault(reg, t);
            return false;
        }
        if (result == null || !result.isAvailable()) {
            LocatorHook.unavailable++;
            return false;
        }
        if (result.generation() != generation) {
            LocatorHook.stale++;
            return false;
        }
        LocatorHook.hits++;

        final int cx0 = minX >> 4;
        final int cz0 = minZ >> 4;
        final int sy0 = minY >> 4;
        final int czN = (maxZ >> 4) - cz0 + 1;
        final int syN = (maxY >> 4) - sy0 + 1;
        final int n = result.size();
        final long[] order = new long[n];
        int m = 0;
        for (int i = 0; i < n; i++) {
            final long packed = result.positionAt(i);
            final int x = BlockPos.getX(packed);
            final int y = BlockPos.getY(packed);
            final int z = BlockPos.getZ(packed);
            if (x < minX || x > maxX || y < minY || y > maxY || z < minZ || z > maxZ) continue;
            if (Math.abs(x - px) + Math.abs(y - py) + Math.abs(z - pz) <= 1) continue;
            // walk order: chunk x, chunk z, section y, then y, z, x inside the section
            final int key = ((((((x >> 4) - cx0) * czN + ((z >> 4) - cz0)) * syN + ((y >> 4) - sy0)) * 16
                    + (y & 15)) * 16 + (z & 15)) * 16 + (x & 15);
            order[m++] = ((long) key << 32) | i;
        }
        Arrays.sort(order, 0, m);

        final ServerChunkCache chunks = level.getChunkSource();
        LevelChunk chunk = null;
        int chunkX = Integer.MIN_VALUE;
        int chunkZ = Integer.MIN_VALUE;
        long lastKey = -1L;
        for (int j = 0; j < m; j++) {
            final long entry = order[j];
            final long key = entry >>> 32;
            if (key == lastKey) continue; // duplicate position
            lastKey = key;
            final long packed = result.positionAt((int) entry);
            final int x = BlockPos.getX(packed);
            final int y = BlockPos.getY(packed);
            final int z = BlockPos.getZ(packed);
            if ((x >> 4) != chunkX || (z >> 4) != chunkZ) {
                chunkX = x >> 4;
                chunkZ = z >> 4;
                chunk = chunks.getChunkNow(chunkX, chunkZ);
            }
            if (chunk == null) continue; // absent column: skip, never load
            LevelChunkSection section = chunk.getSection(chunk.getSectionIndexFromSectionY(y >> 4));
            BlockState state = section.getBlockState(x & 15, y & 15, z & 15);
            Object cell = snap.cell(state);
            if (cell == null) continue;
            final int dx = x - px;
            final int dy = y - py;
            final int dz = z - pz;
            ThermalSource src;
            if (cell instanceof ThermalSource st) {
                src = st;
            } else if (cell instanceof ThermalEmitter emitter) {
                src = emit(emitter, state, level, new BlockPos(x, y, z), null);
                if (src == null) continue;
            } else {
                continue;
            }
            final int d = Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz)));
            if (src.range() < d) continue;
            s.offer(src, src.atDistance(d), rangedKey(d, dx, dy, dz), x, y, z);
        }
        return true;
    }

    /** Tie order of a ranged cell: distance, then y, z, x ascending. Always above the contact keys. */
    private static int rangedKey(int d, int dx, int dy, int dz) {
        final int m = ThermalSource.MAX_RANGE;
        return RANGED_KEY_BASE
                + ((d * AXIS_SPAN + (dy + m)) * AXIS_SPAN + (dz + m)) * AXIS_SPAN + (dx + m);
    }

    // ------------------------------------------------------------------ cell value

    /**
     * The FULL chunk of the column holding block {@code (blockX, blockZ)}, or null when it is absent
     * or not FULL yet. Never loads or waits (Sol S2-1): {@code isLoaded}/{@code hasChunkAt} only
     * check the ticket level, so a following {@code Level#getBlockState} or {@code Level#getHeight}
     * could still enter the blocking {@code getChunk} path. Every temperature read of a column goes
     * through this and then reads the returned chunk directly. Server thread only.
     */
    @Nullable
    static LevelChunk fullChunk(ServerLevel level, int blockX, int blockZ) {
        return level.getChunkSource().getChunkNow(blockX >> 4, blockZ >> 4);
    }

    /**
     * Contact-scope cell value: the FULL chunk ({@link #fullChunk}), then the chunk's
     * {@code getBlockState}, then one identity probe. An absent or out-of-height cell contributes
     * nothing.
     */
    @Nullable
    private static ThermalSource contactSource(ThermalSnapshot snap, ServerLevel level, BlockPos c,
                                               @Nullable Direction emissionDirection) {
        if (level.isOutsideBuildHeight(c)) return null;
        LevelChunk chunk = fullChunk(level, c.getX(), c.getZ());
        if (chunk == null) return null;
        BlockState state = chunk.getBlockState(c);
        Object entry = snap.cell(state);
        if (entry == null) return null;
        if (entry instanceof ThermalSource st) {
            return st.emitsToward(emissionDirection) ? st : null;
        }
        if (entry instanceof ThermalEmitter emitter) {
            // immutable() is a no-op for a BlockPos; a scratch MutableBlockPos is copied, never handed out.
            return emit(emitter, state, level, c.immutable(), emissionDirection);
        }
        return null;
    }

    /** Calls an emitter, with the dev assertion flag set around the call when it is enabled. */
    @Nullable
    private static ThermalSource emit(ThermalEmitter emitter, BlockState state, ServerLevel level, BlockPos c,
                                      @Nullable Direction emissionDirection) {
        if (!TemperatureGate.ASSERT_EMITTERS) {
            return emitter.thermalEmit(state, level, c, emissionDirection);
        }
        boolean previous = TemperatureGate.insideEmitter;
        TemperatureGate.insideEmitter = true;
        try {
            return emitter.thermalEmit(state, level, c, emissionDirection);
        } finally {
            TemperatureGate.insideEmitter = previous;
        }
    }

    // ------------------------------------------------------------------ scratch

    /** Accumulator of one scan: strongest per sign, with the dominant cell of each sign. */
    private static final class Scan {
        /** Contact-scope cursor; read only before an emitter call. */
        final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        float heat;
        float cold;
        @Nullable ThermalSource heatSrc;
        @Nullable ThermalSource coldSrc;
        int heatKey;
        int coldKey;
        long heatPos;
        long coldPos;

        void reset() {
            heat = 0.0F;
            cold = 0.0F;
            heatSrc = null;
            coldSrc = null;
            heatKey = Integer.MAX_VALUE;
            coldKey = Integer.MAX_VALUE;
            heatPos = 0L;
            coldPos = 0L;
        }

        /**
         * Offers one cell's value after falloff. A cell replaces the current dominant of its sign
         * when it is strictly stronger, or equally strong and earlier in tie order (smaller key).
         * Zero counts toward neither sign.
         */
        void offer(ThermalSource src, float value, int key, int x, int y, int z) {
            if (value > 0.0F) {
                if (value > heat || (value == heat && key < heatKey)) {
                    heat = value;
                    heatSrc = src;
                    heatKey = key;
                    heatPos = BlockPos.asLong(x, y, z);
                }
            } else if (value < 0.0F) {
                if (value < cold || (value == cold && key < coldKey)) {
                    cold = value;
                    coldSrc = src;
                    coldKey = key;
                    coldPos = BlockPos.asLong(x, y, z);
                }
            }
        }
    }
}
