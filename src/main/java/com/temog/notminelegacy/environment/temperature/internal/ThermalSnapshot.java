package com.temog.notminelegacy.environment.temperature.internal;

import com.temog.notminelegacy.environment.temperature.ThermalEmitter;
import com.temog.notminelegacy.environment.temperature.ThermalSource;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;

import javax.annotation.Nullable;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Not API. The immutable published thermal table: one build's complete answer, swapped in with a
 * single volatile write by {@link ThermalRegistry}. Every hot-path lookup is one identity probe.
 *
 * <p><b>Cell table.</b> {@code Reference2ObjectOpenHashMap<BlockState, Object>} holding only the
 * present states. A value is either
 * <ul>
 *   <li>a {@link ThermalSource} (STATIC: block-state entry, else the state's fluid entry, with
 *       {@code scale_with_fluid_amount} pre-applied), or</li>
 *   <li>a {@link ThermalEmitter} (EMITTER: the state's block, which implements
 *       {@code ThermalEmitter} and whose {@code mayEmit(state)} was true at build).</li>
 * </ul>
 * Its key set is the <b>wake set</b>.
 *
 * <p><b>Derived sets</b> (v2.1 C-4), all built once per build:
 * <ul>
 *   <li>ranged set: STATIC states whose source has {@code range >= 1}, plus EMITTER states; the
 *       {@code LevelChunkSection#maybeHas} pre-reject inside {@code localRanged};</li>
 *   <li>receiver set: every state of a block implementing {@code ThermalContactReceiver}; the
 *       tracker's section pre-reject.</li>
 * </ul>
 * {@link #rangedPredicate()} and {@link #receiverPredicate()} are allocated once here, so the
 * {@code maybeHas} call sites never allocate a capturing lambda.
 *
 * <p>The constructor takes ownership of the collections passed in; the builder must not touch
 * them afterwards. Accessors never copy.
 *
 * <p>Owner: lane L3 builds it ({@link ThermalTableBuilder}); L4, L5 and L6 read it through the
 * accessors below, whose signatures are fixed.
 */
public final class ThermalSnapshot {

    private final long generation;
    private final Reference2ObjectOpenHashMap<BlockState, Object> table;
    private final ReferenceOpenHashSet<BlockState> rangedSet;
    private final ReferenceOpenHashSet<BlockState> receiverSet;
    private final Reference2ObjectOpenHashMap<Fluid, ThermalSource> fluids;
    private final Reference2ObjectOpenHashMap<EntityType<?>, ThermalSource> entities;
    private final int maxRange;
    private final boolean hasEntitySources;
    private final boolean hasContactReceivers;
    private final ClimateTables climate;
    private final Predicate<BlockState> rangedPredicate;
    private final Predicate<BlockState> receiverPredicate;

    /**
     * @param generation  the generation this build publishes (strictly increasing, starting at 1)
     * @param table       present states only: value {@link ThermalSource} or {@link ThermalEmitter}
     * @param rangedSet   STATIC states with {@code range >= 1}, plus EMITTER states
     * @param receiverSet every state of every {@code ThermalContactReceiver} block
     * @param fluids      per-fluid entries (unscaled), after the FluidType expansion and fallback
     * @param entities    per-entity-type contact sources (including projectile types)
     * @param maxRange    the largest {@code range} of any STATIC source; emitter states count as
     *                    {@link ThermalSource#MAX_RANGE} unless the builder knows better
     * @param climate     the resolved ambient tables for this build
     */
    public ThermalSnapshot(long generation,
                           Reference2ObjectOpenHashMap<BlockState, Object> table,
                           ReferenceOpenHashSet<BlockState> rangedSet,
                           ReferenceOpenHashSet<BlockState> receiverSet,
                           Reference2ObjectOpenHashMap<Fluid, ThermalSource> fluids,
                           Reference2ObjectOpenHashMap<EntityType<?>, ThermalSource> entities,
                           int maxRange,
                           ClimateTables climate) {
        this.generation = generation;
        this.table = Objects.requireNonNull(table, "table");
        this.rangedSet = Objects.requireNonNull(rangedSet, "rangedSet");
        this.receiverSet = Objects.requireNonNull(receiverSet, "receiverSet");
        this.fluids = Objects.requireNonNull(fluids, "fluids");
        this.entities = Objects.requireNonNull(entities, "entities");
        this.maxRange = maxRange;
        this.hasEntitySources = !entities.isEmpty();
        this.hasContactReceivers = !receiverSet.isEmpty();
        this.climate = Objects.requireNonNull(climate, "climate");
        this.rangedPredicate = rangedSet::contains;
        this.receiverPredicate = receiverSet::contains;
    }

    /** Bumped on every published build; the value {@code ThermalSources.generation()} reports. */
    public long generation() {
        return generation;
    }

    // ------------------------------------------------------------------ cell table

    /**
     * The raw cell entry: a {@link ThermalSource} (STATIC), a {@link ThermalEmitter} (EMITTER), or
     * null (absent). One identity probe; the local-field scan branches on {@code instanceof}.
     */
    @Nullable
    public Object cell(BlockState state) {
        return table.get(state);
    }

    /** The STATIC entry of {@code state}, or null when the state is absent or an EMITTER. */
    @Nullable
    public ThermalSource staticSource(BlockState state) {
        return table.get(state) instanceof ThermalSource s ? s : null;
    }

    /** Wake-set membership (any present state). */
    public boolean isWakeState(BlockState state) {
        return table.containsKey(state);
    }

    /** Ranged-set membership. */
    public boolean isRangedState(BlockState state) {
        return rangedSet.contains(state);
    }

    /** Receiver-set membership. */
    public boolean isReceiverState(BlockState state) {
        return receiverSet.contains(state);
    }

    /** {@code rangedSet::contains}, allocated once, for {@code LevelChunkSection#maybeHas}. */
    public Predicate<BlockState> rangedPredicate() {
        return rangedPredicate;
    }

    /** {@code receiverSet::contains}, allocated once, for {@code LevelChunkSection#maybeHas}. */
    public Predicate<BlockState> receiverPredicate() {
        return receiverPredicate;
    }

    // ------------------------------------------------------------------ fluids, entities

    @Nullable
    public ThermalSource forFluid(Fluid fluid) {
        return fluids.get(fluid);
    }

    @Nullable
    public ThermalSource forEntity(EntityType<?> type) {
        return entities.get(type);
    }

    // ------------------------------------------------------------------ build facts

    /** Largest scan radius worth walking; {@code localRanged} scans {@code min(r, maxRange())}. */
    public int maxRange() {
        return maxRange;
    }

    /** True when any entity type has a contact source (one of the three tracker-arming conditions). */
    public boolean hasEntitySources() {
        return hasEntitySources;
    }

    /** True when some registered block implements {@code ThermalContactReceiver} (receiver set non-empty). */
    public boolean hasContactReceivers() {
        return hasContactReceivers;
    }

    /** The ambient climate tables resolved by this build. */
    public ClimateTables climate() {
        return climate;
    }

    // ------------------------------------------------------------------ sizes (debug command "stats")

    /** Present states (= wake-set size). */
    public int stateCount() {
        return table.size();
    }

    public int wakeSetSize() {
        return table.size();
    }

    public int rangedSetSize() {
        return rangedSet.size();
    }

    public int receiverSetSize() {
        return receiverSet.size();
    }

    public int fluidCount() {
        return fluids.size();
    }

    public int entityCount() {
        return entities.size();
    }
}
