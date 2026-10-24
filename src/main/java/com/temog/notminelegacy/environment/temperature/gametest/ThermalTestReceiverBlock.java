package com.temog.notminelegacy.environment.temperature.gametest;

import com.temog.notminelegacy.NotMineLegacy;
import com.temog.notminelegacy.environment.temperature.NmlTemperature;
import com.temog.notminelegacy.environment.temperature.TemperatureChannel;
import com.temog.notminelegacy.environment.temperature.ThermalContactReceiver;
import com.temog.notminelegacy.environment.temperature.ThermalContacts;
import com.temog.notminelegacy.environment.temperature.ThermalEmitter;
import com.temog.notminelegacy.environment.temperature.ThermalSource;
import com.temog.notminelegacy.environment.temperature.ThermalSources;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.world.phys.BlockHitResult;

import javax.annotation.Nullable;

/**
 * Not API. The gametest-only {@code notminelegacy:thermal_test_receiver} (ruling U5(a)), registered
 * by {@link ThermalTestContent#register} only in NML's own non-production gametest/dev runs. It has
 * no item, blockstate JSON, model or loot table: it exists for gametests only.
 *
 * <p>It is the reference implementation of the v2.1 section 5.2 contact-driven consumer contract:
 * <ul>
 *   <li><b>State:</b> {@link ThermalTestContent#AXIS} (its two active faces) and
 *       {@link ThermalTestContent#LEVEL} 0..3 (0 = rest).</li>
 *   <li><b>Receiver:</b> {@link ThermalContactReceiver} with the defaults (accepts contact on every
 *       face, contact delay 2). Projectiles report through {@link #onProjectileHit}.</li>
 *   <li><b>Directional emitter:</b> level 0 has {@code mayEmit} false (not in the table, wake set or
 *       ranged set). Level {@code n > 0} emits a shared, precomputed, positive, range-0 source only
 *       toward the two directions along AXIS; any other direction and {@code null} (own cell, ranged
 *       cells) answer null (the null-direction rule, errata E-3).</li>
 *   <li><b>Chain decay (O3):</b> {@code emission(n) < holdThreshold(n)} for every {@code n > 0}, so
 *       each hop emits strictly less than the input that holds it, and a column with no outside
 *       input returns to rest (GT13).</li>
 *   <li><b>Wake rules:</b> {@code updateShape}/{@code neighborChanged} reject a non-{@code ServerLevel}
 *       (client, worldgen region), react only on an active face, and schedule a tick when the
 *       neighbour is a wake state or this block is not at rest. {@code onPlace} schedules one tick.</li>
 *   <li><b>Tick:</b> first {@code isAvailable(level, LOCAL)}; when false (or a contact read is NaN)
 *       the block freezes: no step, no reschedule (section 12.3, errata E-5). Otherwise it reads
 *       {@code faceSource} plus {@code ThermalContacts.read} on its two active faces only, takes
 *       one step toward the target level with {@code setBlock(..., 3)}, and reschedules only when it
 *       is still off its target ({@link #STEP_DELAY}) or, at its target, while a contact on an
 *       active face is live ({@code ttlTicks() + 1}, the contact-polling rule). At equilibrium with
 *       no live contact it schedules nothing (GT6).</li>
 * </ul>
 * Drive = the larger of the two active faces' {@code faceSource strength + contact}. This is a
 * heat-only consumer: a negative drive targets rest.
 *
 * <p>Owner: lane L7b.
 */
public final class ThermalTestReceiverBlock extends Block implements ThermalContactReceiver, ThermalEmitter {

    /** Delay of an off-equilibrium step and of the onPlace / neighbour wake, in ticks. */
    public static final int STEP_DELAY = 2;

    /** {@code HOLD[n]}: the smallest drive that holds level {@code n} ({@code n >= 1}); index 0 unused. */
    private static final float[] HOLD = {0.0F, 0.5F, 1.0F, 2.0F};

    /** {@code EMIT[n]}: the emission strength at level {@code n}; {@code EMIT[n] < HOLD[n]} (chain decay). */
    private static final float[] EMIT = {0.0F, 0.25F, 0.75F, 1.5F};

    /** Shared precomputed sources, {@code [axis.ordinal()][level]}; level 0 is null. */
    private static final ThermalSource[][] SOURCES = buildSources();

    public ThermalTestReceiverBlock() {
        super(BlockBehaviour.Properties.of().mapColor(MapColor.STONE).strength(1.5F).sound(SoundType.STONE));
        registerDefaultState(stateDefinition.any()
                .setValue(ThermalTestContent.AXIS, Direction.Axis.Y)
                .setValue(ThermalTestContent.LEVEL, 0));
    }

    @Override
    protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(ThermalTestContent.AXIS, ThermalTestContent.LEVEL);
    }

    // ------------------------------------------------------------------ level model (also used by tests)

    /** The level a steady drive settles at: the largest {@code n} with {@code drive >= holdThreshold(n)}; NaN gives 0. */
    public static int targetLevel(float drive) {
        if (!(drive >= HOLD[1])) return 0;
        if (drive >= HOLD[3]) return 3;
        if (drive >= HOLD[2]) return 2;
        return 1;
    }

    /** The smallest drive that holds {@code level} (0 for level 0). */
    public static float holdThreshold(int level) {
        return HOLD[clampLevel(level)];
    }

    /** The emission strength at {@code level} along the axis (0 for level 0). Strictly below {@link #holdThreshold}. */
    public static float emission(int level) {
        return EMIT[clampLevel(level)];
    }

    private static int clampLevel(int level) {
        return level < 0 ? 0 : Math.min(level, 3);
    }

    private static ThermalSource[][] buildSources() {
        Direction.Axis[] axes = Direction.Axis.values();
        ThermalSource[][] sources = new ThermalSource[axes.length][4];
        for (Direction.Axis axis : axes) {
            Direction negative = Direction.fromAxisAndDirection(axis, Direction.AxisDirection.NEGATIVE);
            Direction positive = Direction.fromAxisAndDirection(axis, Direction.AxisDirection.POSITIVE);
            for (int level = 1; level <= 3; level++) {
                ResourceLocation id = new ResourceLocation(NotMineLegacy.MODID,
                        "thermal_test_receiver/" + axis.getName() + "_" + level);
                sources[axis.ordinal()][level] = ThermalSource.builder(id)
                        .strength(EMIT[level])
                        .range(0)
                        .emitFaces(negative, positive)
                        .build();
            }
        }
        return sources;
    }

    // ------------------------------------------------------------------ ThermalEmitter (pure, no world access)

    @Nullable
    @Override
    public ThermalSource thermalEmit(BlockState state, BlockGetter level, BlockPos pos, @Nullable Direction emissionDirection) {
        if (emissionDirection == null) return null; // null-direction rule: own cell and ranged cells
        int n = state.getValue(ThermalTestContent.LEVEL);
        if (n == 0) return null;
        Direction.Axis axis = state.getValue(ThermalTestContent.AXIS);
        if (emissionDirection.getAxis() != axis) return null;
        return SOURCES[axis.ordinal()][n];
    }

    @Override
    public boolean mayEmit(BlockState state) {
        return state.getValue(ThermalTestContent.LEVEL) > 0;
    }

    // ------------------------------------------------------------------ wake triggers (section 5.2 table)

    @Override
    @SuppressWarnings("deprecation")
    public BlockState updateShape(BlockState state, Direction direction, BlockState neighborState,
                                  LevelAccessor level, BlockPos pos, BlockPos neighborPos) {
        if (level instanceof ServerLevel server) {
            wake(state, direction, neighborState, server, pos);
        }
        return state;
    }

    @Override
    @SuppressWarnings("deprecation")
    public void neighborChanged(BlockState state, Level level, BlockPos pos, Block neighborBlock,
                                BlockPos neighborPos, boolean movedByPiston) {
        if (!(level instanceof ServerLevel server)) return;
        Direction direction = Direction.fromDelta(neighborPos.getX() - pos.getX(),
                neighborPos.getY() - pos.getY(), neighborPos.getZ() - pos.getZ());
        if (direction == null) return; // not a face neighbour
        wake(state, direction, server.getBlockState(neighborPos), server, pos);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onPlace(BlockState state, Level level, BlockPos pos, BlockState oldState, boolean movedByPiston) {
        super.onPlace(state, level, pos, oldState, movedByPiston);
        if (level instanceof ServerLevel server && !oldState.is(this)) {
            server.scheduleTick(pos, this, STEP_DELAY);
        }
    }

    /** Active face only; then a wake-state neighbour or a non-rest self schedules a tick. */
    private void wake(BlockState state, Direction direction, BlockState neighborState, ServerLevel level, BlockPos pos) {
        if (direction.getAxis() != state.getValue(ThermalTestContent.AXIS)) return;
        if (state.getValue(ThermalTestContent.LEVEL) != 0 || ThermalSources.isWakeState(level, neighborState)) {
            level.scheduleTick(pos, this, STEP_DELAY);
        }
    }

    // ------------------------------------------------------------------ scheduled tick (the consumer)

    @Override
    @SuppressWarnings("deprecation")
    public void tick(BlockState state, ServerLevel level, BlockPos pos, RandomSource random) {
        // faceSource null is ambiguous (no source vs unavailable): freeze when LOCAL is unavailable (E-5, 12.3)
        if (!NmlTemperature.isAvailable(level, TemperatureChannel.LOCAL)) return;

        Direction.Axis axis = state.getValue(ThermalTestContent.AXIS);
        Direction negative = Direction.fromAxisAndDirection(axis, Direction.AxisDirection.NEGATIVE);
        Direction positive = Direction.fromAxisAndDirection(axis, Direction.AxisDirection.POSITIVE);

        float contactNegative = ThermalContacts.read(level, pos, negative);
        float contactPositive = ThermalContacts.read(level, pos, positive);
        if (Float.isNaN(contactNegative) || Float.isNaN(contactPositive)) return; // unavailable: freeze

        ThermalSource sourceNegative = NmlTemperature.faceSource(level, pos, negative);
        ThermalSource sourcePositive = NmlTemperature.faceSource(level, pos, positive);
        float driveNegative = strengthOf(sourceNegative) + contactNegative;
        float drivePositive = strengthOf(sourcePositive) + contactPositive;

        int target = targetLevel(Math.max(driveNegative, drivePositive));
        int current = state.getValue(ThermalTestContent.LEVEL);
        int next = current < target ? current + 1 : current > target ? current - 1 : current;
        if (next != current) {
            level.setBlock(pos, state.setValue(ThermalTestContent.LEVEL, next), Block.UPDATE_ALL);
        }

        if (next != target) {
            level.scheduleTick(pos, this, STEP_DELAY);
        } else if (contactNegative != 0.0F || contactPositive != 0.0F) {
            level.scheduleTick(pos, this, ThermalContacts.ttlTicks() + 1); // contact-polling rule (O2)
        }
    }

    private static float strengthOf(@Nullable ThermalSource source) {
        return source == null ? 0.0F : source.strength();
    }

    // ------------------------------------------------------------------ projectiles

    @Override
    @SuppressWarnings("deprecation")
    public void onProjectileHit(Level level, BlockState state, BlockHitResult hit, Projectile projectile) {
        super.onProjectileHit(level, state, hit, projectile);
        if (!level.isClientSide) {
            ThermalContacts.fromProjectile(level, state, hit, projectile);
        }
    }
}
