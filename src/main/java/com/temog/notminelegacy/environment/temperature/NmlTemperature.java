package com.temog.notminelegacy.environment.temperature;

import com.temog.notminelegacy.environment.temperature.internal.AmbientProviders;
import com.temog.notminelegacy.environment.temperature.internal.LocalField;
import com.temog.notminelegacy.environment.temperature.internal.TemperatureCounters;
import com.temog.notminelegacy.environment.temperature.internal.TemperatureGate;
import com.temog.notminelegacy.environment.temperature.internal.ThermalRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;

import javax.annotation.Nullable;
import java.util.Objects;

/**
 * The NML temperature facade: every read of the universal temperature layer goes through here.
 *
 * <p>Three numeric channels on one scale, the NML thermal unit (TU, a biome-equivalent gameplay
 * index: snowy plains 0.0, plains 0.8, desert 2.0; see {@link TemperatureChannel}):
 * <ul>
 *   <li>{@link #biomeBase}: the frozen vanilla base temperature, both sides, any thread, never gated;</li>
 *   <li>{@link #ambient}: provider-backed climate (the native model by default);</li>
 *   <li>{@link #local} and friends: the block/fluid thermal field;</li>
 * </ul>
 * plus {@link #effective} = ambient + local. Entity contact is a separate concept
 * ({@link ThermalContacts}) and is never part of {@code effective}.
 *
 * <p><b>Availability.</b> Every call except {@link #biomeBase} and {@link #isSamplePhase} starts
 * with one gate: the level must be a {@code ServerLevel}, the caller must be on that server's
 * thread, and {@code temperature.enabled} must be on. When the gate fails, or before the first
 * table build, the call answers the unavailable value: {@code NaN} for numbers and {@code null}
 * for {@link #faceSource} and {@link #sample}. An off-thread call on a server level logs one WARN
 * per session. Zero is never used to mean "unavailable"; inside an available LOCAL query an
 * unloaded neighbour contributes 0 ("no known source").
 *
 * <p><b>Allocation.</b> Hot-path calls return primitives or a shared immutable
 * {@link ThermalSource}; only {@link #sample} allocates (one record).
 *
 * <p><b>Inputs.</b> A null level, position, face or channel throws {@code NullPointerException},
 * as vanilla does. Radii are clamped to [0, {@value ThermalSource#MAX_RANGE}].
 *
 * <p>This class is a pure delegator: the work lives in the {@code internal} package.
 */
public final class NmlTemperature {

    /** Additive API revision, for soft feature checks by consumers. */
    public static final int API_REVISION = 1;

    private NmlTemperature() {}

    // ------------------------------------------------------------------ BIOME_BASE

    /**
     * Channel {@link TemperatureChannel#BIOME_BASE}: exactly
     * {@code level.getBiome(pos).value().getBaseTemperature()}, bit-identical to
     * {@code EnvironmentSampler}'s biome temperature. Works on both sides, on any thread, and on a
     * worldgen region (the only channel that does). Never gated and never "optimised": consumers'
     * outcomes at biome borders depend on the fuzzed {@code getBiome}.
     */
    public static float biomeBase(LevelReader level, BlockPos pos) {
        return level.getBiome(pos).value().getBaseTemperature();
    }

    // ------------------------------------------------------------------ AMBIENT

    /**
     * Channel {@link TemperatureChannel#AMBIENT}, from the configured provider
     * ({@code temperature.ambientProvider}, default the native model). {@code NaN} when
     * unavailable or when the column at {@code pos} is not loaded ({@code !hasChunkAt(pos)}).
     *
     * <p>Reads the unfuzzed noise biome, so it can differ from {@link #biomeBase} by one quart cell
     * at biome borders. That is intended.
     */
    public static float ambient(Level level, BlockPos pos) {
        Objects.requireNonNull(pos, "pos");
        return gate(level) ? AmbientProviders.ambient((ServerLevel) level, pos) : Float.NaN;
    }

    /**
     * The native ambient model, bypassing the configured provider. The only ambient read a provider
     * may make (dimension-scoped providers delegate here for levels they do not own).
     * {@code NaN} when unavailable or when the column is absent.
     */
    public static float nativeAmbient(Level level, BlockPos pos) {
        Objects.requireNonNull(pos, "pos");
        return gate(level) ? AmbientProviders.nativeAmbient((ServerLevel) level, pos) : Float.NaN;
    }

    // ------------------------------------------------------------------ LOCAL

    /**
     * The contribution of the one cell at {@code pos.relative(receiverFace)} to the target at
     * {@code pos}, at full contact strength. The source cell is evaluated with
     * {@code emissionDirection = receiverFace.getOpposite()} (the direction from the source toward
     * the target), so {@code faceContribution(level, pos, Direction.DOWN)} reads the cell below
     * with emission direction {@code UP}. When LOCAL is available it equals
     * {@code faceSource == null ? 0 : faceSource.strength()}. {@code NaN} when unavailable (the
     * equality does not hold then: {@link #faceSource} answers null); an unloaded neighbour
     * contributes 0.
     *
     * @param receiverFace the face of the block at {@code pos} that is being read
     */
    public static float faceContribution(Level level, BlockPos pos, Direction receiverFace) {
        Objects.requireNonNull(pos, "pos");
        Objects.requireNonNull(receiverFace, "receiverFace");
        return gate(level) ? LocalField.faceContribution((ServerLevel) level, pos, receiverFace) : Float.NaN;
    }

    /**
     * The shared source behind {@link #faceContribution}, or null for none or when unavailable. A
     * consumer that needs both the class and the value calls this once and reads
     * {@link ThermalSource#strength()} (one cell read per face).
     *
     * <p><b>Null is ambiguous:</b> it means both "no source" and "unavailable" (not a server level,
     * off thread, kill switch off, no table yet). A consumer using this shortcut must first check
     * {@link #isAvailable isAvailable(level, LOCAL)} (once per tick is enough) and, when it is
     * false, freeze (no step, no reschedule; v2.1 section 12.3) instead of reading null as zero.
     * Otherwise a disabled system would make the consumer cool instead of freeze.
     */
    @Nullable
    public static ThermalSource faceSource(Level level, BlockPos pos, Direction receiverFace) {
        Objects.requireNonNull(pos, "pos");
        Objects.requireNonNull(receiverFace, "receiverFace");
        return gate(level) ? LocalField.faceSource((ServerLevel) level, pos, receiverFace) : null;
    }

    /**
     * Channel {@link TemperatureChannel#LOCAL}: contact scope, meaning the own cell (emission
     * direction null) plus the 6 face neighbours, no diagonals, every source at full strength.
     * Combination is strongest per sign: {@code max(positive) + min(negative)}. {@code NaN} when
     * unavailable.
     */
    public static float local(Level level, BlockPos pos) {
        Objects.requireNonNull(pos, "pos");
        return gate(level) ? LocalField.local((ServerLevel) level, pos) : Float.NaN;
    }

    /**
     * Ranged scope: a Chebyshev cube of {@code radius} (clamped to [0, 4]; 0 is exactly
     * {@link #local}). Beyond the faces a cell at distance {@code d} counts only when its source's
     * {@code range >= d}, with {@link ThermalSource#atDistance} falloff. Blocks and fluids only (no
     * entities). Never loads a chunk: an absent chunk column is skipped. {@code NaN} when
     * unavailable.
     */
    public static float localRanged(Level level, BlockPos pos, int radius) {
        Objects.requireNonNull(pos, "pos");
        return gate(level) ? LocalField.localRanged((ServerLevel) level, pos, clampRadius(radius)) : Float.NaN;
    }

    // ------------------------------------------------------------------ combined

    /** Channel {@link TemperatureChannel#EFFECTIVE}: {@code ambient + local}; {@code NaN} if either is {@code NaN}. */
    public static float effective(Level level, BlockPos pos) {
        Objects.requireNonNull(pos, "pos");
        return gate(level) ? LocalField.effective((ServerLevel) level, pos) : Float.NaN;
    }

    /** One channel by enum. {@link TemperatureChannel#BIOME_BASE} is never gated; the others are. */
    public static float read(Level level, BlockPos pos, TemperatureChannel channel) {
        return switch (channel) {
            case BIOME_BASE -> biomeBase(level, pos);
            case AMBIENT -> ambient(level, pos);
            case LOCAL -> local(level, pos);
            case EFFECTIVE -> effective(level, pos);
        };
    }

    /**
     * Everything at once, from one shared internal frame (one {@code hasChunkAt}, one noise-biome
     * read, the two heightmap reads, one local scan collecting heat, cold and both dominant
     * sources). The only allocating call: one record.
     *
     * @param localRadius clamped to [0, 4]; 0 is contact scope
     * @return null when LOCAL is unavailable; a record with {@code ambient = NaN} when only the
     *         column is absent
     */
    @Nullable
    public static TemperatureSample sample(Level level, BlockPos pos, int localRadius) {
        Objects.requireNonNull(pos, "pos");
        return gate(level) ? LocalField.sample((ServerLevel) level, pos, clampRadius(localRadius)) : null;
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Level-wide availability of one channel: {@link TemperatureChannel#BIOME_BASE} is always
     * available; the others need the gate (server level, server thread, enabled) and a built table.
     * The per-position absent-column case is not covered; it shows up only as {@code NaN}.
     */
    public static boolean isAvailable(Level level, TemperatureChannel channel) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(channel, "channel");
        if (channel == TemperatureChannel.BIOME_BASE) return true;
        return TemperatureGate.pass(level) && ThermalRegistry.current() != null;
    }

    /**
     * Staggered phase for entity consumers that sample every {@code interval} ticks:
     * {@code interval <= 1} is always true; otherwise
     * {@code floorMod(e.getId() + gameTime, interval) == 0}. Id-based, so phases survive a reload
     * (unlike {@code tickCount}). Pure; works on either side. The contact tracker probes an entity
     * on exactly the ticks this answers true for its probe interval.
     */
    public static boolean isSamplePhase(Entity e, int interval) {
        Objects.requireNonNull(e, "entity");
        if (interval <= 1) return true;
        return Math.floorMod(e.getId() + e.level().getGameTime(), interval) == 0;
    }

    /**
     * Registers an ambient provider. Accepted from mod construction until the first table build
     * (server start); a duplicate id, or a later call, WARNs and is ignored. There is no unregister.
     * The provider is used only if config {@code temperature.ambientProvider} names its id.
     *
     * @throws NullPointerException if {@code p} is null
     */
    public static void registerAmbientProvider(AmbientTemperatureProvider p) {
        AmbientProviders.register(Objects.requireNonNull(p, "provider"));
    }

    // ------------------------------------------------------------------ internal

    /** The facade gate plus the query counter. Throws NPE on a null level. */
    private static boolean gate(Level level) {
        if (!TemperatureGate.pass(Objects.requireNonNull(level, "level"))) return false;
        if (TemperatureCounters.COUNTERS) TemperatureCounters.queries++;
        return true;
    }

    private static int clampRadius(int radius) {
        return Mth.clamp(radius, 0, ThermalSource.MAX_RANGE);
    }
}
