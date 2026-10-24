package com.temog.notminelegacy.environment.temperature.internal;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;

import java.util.Arrays;

/**
 * Not API. The sparse, transient, expiring contact ledger (v2.1 section 5.3).
 *
 * <ul>
 *   <li>One {@code Long2ObjectOpenHashMap<Contact>} per {@code ServerLevel}, keyed by
 *       {@code pos.asLong()} (all 64 bits, so the face is not packed into the key).</li>
 *   <li>{@code Contact}: per sign and face, its own reports with their own expiries (see the
 *       falling-strength note below), so heat and cold expire independently. {@link #record} writes
 *       only the queue of its own sign and face.</li>
 *   <li>{@link #read} is non-destructive: live heat plus live cold, 0 for none; an entry whose slots
 *       have all expired is dropped.</li>
 *   <li>Swept every {@code ledgerSweepInterval} ticks while non-empty (driven by the tracker).</li>
 *   <li>Hard cap {@code ledgerMaxEntries} per level: at the cap a <b>new</b> position is dropped
 *       (updates continue) with one WARN per session; safe because a missing entry means "no
 *       contact".</li>
 *   <li>Cleared on {@code LevelEvent.Unload} and {@code ServerStoppedEvent}; never saved.</li>
 * </ul>
 * Server thread only (the facade gate guarantees it).
 *
 * <p><b>Falling strength (lane L5 note, Sol S2-2).</b> "A live slot keeps the larger magnitude" plus
 * "refresh the expiry" would let a weaker contact that keeps arriving hold a stronger, vanished value
 * alive forever, which contradicts "a falling strength lags by at most one TTL". A fixed
 * primary/pending pair is not enough either: reports 3, 2, 1 at ticks 0, 1, 2 (TTL 11) would drop
 * the 1, and the face would read 0 at tick 12 although that report lives until tick 13. Each
 * (sign, face) therefore keeps a small <i>frontier queue</i> of (value, expiry) reports, ordered by
 * strictly ascending expiry and strictly descending magnitude: a report is kept unless another one
 * is at least as strong <i>and</i> lives at least as long, and a new report evicts every report it
 * dominates that way. A read answers the first live entry, which is exactly the strongest live
 * report, so a read always equals "max |strength| over the live reports of that sign and face".
 * The queue length is bounded by the distinct live expiry ticks (at most TTL = 81). Heat never
 * refreshes cold (or the reverse).
 *
 * <p>Owner: lane L5.
 */
public final class ContactLedger {

    /** {@link TemperatureGate#warnOnce} key of the one-per-session cap WARN (GT16). */
    public static final String CAP_WARN_KEY = "ledger.cap";

    // Queue index inside Contact: sign base + face.get3DDataValue().
    private static final int HEAT = 0;
    private static final int COLD = 6;
    private static final int QUEUES = 12;
    /** Initial capacity of one queue (a steady contact needs 1, a falling one 2). */
    private static final int QUEUE_CAPACITY = 2;

    /**
     * One entry: per sign and face a frontier queue of reports (class note). Entry {@code i} of
     * queue {@code q} is {@code value[q][i]} (signed), live while {@code expiresAt[q][i] > now};
     * expiries strictly ascend and magnitudes strictly descend along {@code 0 .. size[q] - 1}.
     */
    private static final class Contact {
        final float[][] value = new float[QUEUES][];
        /** First game tick at which the report is no longer live. */
        final long[][] expiresAt = new long[QUEUES][];
        final int[] size = new int[QUEUES];
        /** Largest expiry of any report: the entry is fully expired once {@code maxExpiresAt <= now}. */
        long maxExpiresAt;
    }

    private static final Reference2ObjectOpenHashMap<ServerLevel, Long2ObjectOpenHashMap<Contact>> LEDGERS =
            new Reference2ObjectOpenHashMap<>();

    /** {@code ledgerMaxEntries} cached at the last build (0 = not cached yet: read config). */
    private static int configMaxEntries;
    /** GT16 override; {@code <= 0} = none. */
    private static int testMaxEntries;

    private ContactLedger() {}

    // ------------------------------------------------------------------ queries

    /** Live heat plus live cold on one receiver face; 0 for none. {@code NaN} when there is no snapshot. */
    public static float read(ServerLevel level, BlockPos pos, Direction receiverFace) {
        if (ThermalRegistry.current() == null) return Float.NaN;
        Long2ObjectOpenHashMap<Contact> map = LEDGERS.get(level);
        if (map == null) return 0.0F;
        long key = pos.asLong();
        Contact c = map.get(key);
        if (c == null) return 0.0F;
        long now = level.getGameTime();
        if (c.maxExpiresAt <= now) {
            map.remove(key);
            return 0.0F;
        }
        int face = receiverFace.get3DDataValue();
        return live(c, HEAT + face, now) + live(c, COLD + face, now);
    }

    /** Live heat only on one face ({@code >= 0}); 0 for none (GT5 independent expiry). */
    public static float readHeat(ServerLevel level, BlockPos pos, Direction receiverFace) {
        Contact c = entry(level, pos);
        return c == null ? 0.0F : live(c, HEAT + receiverFace.get3DDataValue(), level.getGameTime());
    }

    /** Live cold only on one face ({@code <= 0}); 0 for none (GT5 independent expiry). */
    public static float readCold(ServerLevel level, BlockPos pos, Direction receiverFace) {
        Contact c = entry(level, pos);
        return c == null ? 0.0F : live(c, COLD + receiverFace.get3DDataValue(), level.getGameTime());
    }

    private static Contact entry(ServerLevel level, BlockPos pos) {
        Long2ObjectOpenHashMap<Contact> map = LEDGERS.get(level);
        return map == null ? null : map.get(pos.asLong());
    }

    /** The first live report of queue {@code q}, which is its strongest live report; 0 for none. Non-destructive. */
    private static float live(Contact c, int q, long now) {
        long[] e = c.expiresAt[q];
        for (int i = 0, n = c.size[q]; i < n; i++) {
            if (e[i] > now) return c.value[q][i];
        }
        return 0.0F;
    }

    // ------------------------------------------------------------------ writes (tracker, projectiles)

    /**
     * Records a contact of signed {@code strength} on {@code receiverFace}, expiring at
     * {@code level.getGameTime() + ttlTicks}.
     *
     * @return false when the entry was dropped at the cap (or {@code strength == 0})
     */
    public static boolean record(ServerLevel level, BlockPos pos, Direction receiverFace, float strength) {
        if (strength == 0.0F || !Float.isFinite(strength)) return false;
        Long2ObjectOpenHashMap<Contact> map = LEDGERS.get(level);
        if (map == null) {
            map = new Long2ObjectOpenHashMap<>();
            LEDGERS.put(level, map);
        }
        long key = pos.asLong();
        Contact c = map.get(key);
        if (c == null) {
            int max = maxEntries();
            if (map.size() >= max) {
                TemperatureGate.warnOnce(CAP_WARN_KEY,
                        "contact ledger cap of {} entries reached in {}; new contact positions are dropped and read as no contact",
                        max, level.dimension().location());
                return false;
            }
            c = new Contact();
            map.put(key, c);
        }

        long now = level.getGameTime();
        long expires = now + ThermalEntityTracker.ttlTicks();
        int face = receiverFace.get3DDataValue();
        write(c, (strength > 0.0F ? HEAT : COLD) + face, strength, now, expires);
        if (expires > c.maxExpiresAt) c.maxExpiresAt = expires;
        if (TemperatureCounters.COUNTERS) TemperatureCounters.ledgerRecords++;
        return true;
    }

    /**
     * Adds one report to queue {@code q} (class note): drops the expired front, discards the report
     * if a kept one is at least as strong and lives at least as long, evicts every kept report it
     * dominates the same way, and inserts it in expiry order. Allocates only when a queue is first
     * used or grows past its capacity.
     */
    private static void write(Contact c, int q, float strength, long now, long expires) {
        float[] v = c.value[q];
        long[] e = c.expiresAt[q];
        if (v == null) {
            v = c.value[q] = new float[QUEUE_CAPACITY];
            e = c.expiresAt[q] = new long[QUEUE_CAPACITY];
        }
        int n = c.size[q];

        // 1. Expired reports sit at the front (ascending expiry).
        int dead = 0;
        while (dead < n && e[dead] <= now) dead++;
        if (dead > 0) {
            n -= dead;
            System.arraycopy(v, dead, v, 0, n);
            System.arraycopy(e, dead, e, 0, n);
        }

        // 2. Dominated by a kept report: nothing changes.
        float m = Math.abs(strength);
        for (int i = 0; i < n; i++) {
            if (e[i] >= expires && Math.abs(v[i]) >= m) {
                c.size[q] = n;
                return;
            }
        }

        // 3. Evict every kept report the new one dominates.
        int w = 0;
        for (int i = 0; i < n; i++) {
            if (Math.abs(v[i]) <= m && e[i] <= expires) continue;
            v[w] = v[i];
            e[w] = e[i];
            w++;
        }
        n = w;

        // 4. Insert in ascending expiry order (normally at the end: expiries only grow).
        if (n == v.length) {
            v = c.value[q] = Arrays.copyOf(v, n * 2);
            e = c.expiresAt[q] = Arrays.copyOf(e, n * 2);
        }
        int at = n;
        while (at > 0 && e[at - 1] > expires) at--;
        if (at < n) {
            System.arraycopy(v, at, v, at + 1, n - at);
            System.arraycopy(e, at, e, at + 1, n - at);
        }
        v[at] = strength;
        e[at] = expires;
        c.size[q] = n + 1;
    }

    /** Drops every fully expired entry of {@code level}. */
    public static void sweep(ServerLevel level) {
        Long2ObjectOpenHashMap<Contact> map = LEDGERS.get(level);
        if (map == null || map.isEmpty()) return;
        long now = level.getGameTime();
        ObjectIterator<Long2ObjectMap.Entry<Contact>> it = map.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            if (it.next().getValue().maxExpiresAt <= now) it.remove();
        }
        if (map.isEmpty()) map.trim();
    }

    // ------------------------------------------------------------------ size and lifecycle

    /** Entries held for {@code level}. */
    public static int size(ServerLevel level) {
        Long2ObjectOpenHashMap<Contact> map = LEDGERS.get(level);
        return map == null ? 0 : map.size();
    }

    /** {@code LevelEvent.Unload} (server levels only). */
    public static void onLevelUnload(ServerLevel level) {
        LEDGERS.remove(level);
    }

    /** {@code ServerStoppedEvent} and tracker disarm: clears every level. */
    public static void clearAll() {
        LEDGERS.clear();
        testMaxEntries = 0;
    }

    /**
     * Test hook (GT16): overrides {@code ledgerMaxEntries} below the config minimum of 256.
     * {@code max <= 0} restores the config value. Cleared by {@link #clearAll()}.
     */
    public static void overrideMaxEntriesForTest(int max) {
        testMaxEntries = Math.max(0, max);
    }

    /** Caches {@code ledgerMaxEntries} from config; called by the tracker on every build (config is read at build, never per record). */
    static void cacheConfig() {
        configMaxEntries = TemperatureConfig.ledgerMaxEntries();
    }

    private static int maxEntries() {
        if (testMaxEntries > 0) return testMaxEntries;
        return configMaxEntries > 0 ? configMaxEntries : TemperatureConfig.ledgerMaxEntries();
    }
}
