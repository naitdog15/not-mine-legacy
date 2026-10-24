package com.temog.notminelegacy.environment.temperature.gametest;

import com.mojang.logging.LogUtils;
import com.temog.notminelegacy.NotMineLegacy;
import com.temog.notminelegacy.environment.temperature.ThermalSource;
import com.temog.notminelegacy.environment.temperature.ThermalSourceContributor;
import com.temog.notminelegacy.environment.temperature.ThermalSources;
import com.temog.notminelegacy.environment.temperature.internal.ThermalRegistry;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.EnumProperty;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;
import org.slf4j.Logger;

import javax.annotation.Nullable;

/**
 * Not API. Gametest-only content (ruling U5(a)): a {@code DeferredRegister<Block>} with
 * {@code notminelegacy:thermal_test_receiver} ({@code AXIS} + {@code LEVEL} 0..3; implements
 * {@code ThermalContactReceiver} and a directional {@code ThermalEmitter} with per-hop attenuation),
 * and a gametest-only {@code ThermalSourceContributor} giving {@code minecraft:lodestone} an UP-only
 * source (GT12).
 *
 * <p>Registered from the {@code NotMineLegacy} constructor only when {@link #enabled()}, so the
 * block exists only in NML's own dev and gametest worlds and never in production or in a sibling
 * repo's dev run (where the fanned-out NML jar also loads).
 *
 * <p><b>Test-receiver contract</b> (fixed here so lanes L7a, L7b and L7c share it; RECONCILIATION-WF2
 * R-1). For a state with {@code AXIS = a} and {@code LEVEL = n}:
 * <ul>
 *   <li>{@code n == 0} is the rest state: {@code mayEmit} false, so it is not in the table, the
 *       wake set or the ranged set; {@code thermalEmit} answers null.</li>
 *   <li>{@code n > 0} emits a positive, shared, precomputed {@code ThermalSource} (range 0) only
 *       toward the two directions along {@code a}; for every other direction <b>and for
 *       {@code emissionDirection == null}</b> it answers null (the null-direction rule).</li>
 *   <li>Its emission strength is strictly less than the input that holds it at level {@code n}
 *       (chain decay, O3). The block accepts contact on every face ({@code ThermalContactReceiver}
 *       defaults) and is a scheduled-tick consumer that sleeps at equilibrium (GT6, GT13).</li>
 * </ul>
 * The block class is {@link ThermalTestReceiverBlock}; its numbers are
 * {@code ThermalTestReceiverBlock.holdThreshold/emission/targetLevel}. A placed receiver keeps the
 * placed level for at least {@code ThermalTestReceiverBlock.STEP_DELAY} ticks before its first step.
 *
 * <p><b>Lodestone contributor</b> ({@link #LODESTONE_CONTRIBUTOR_ID}): every state of
 * {@code minecraft:lodestone} gets one shared source, strength +1.0, range 0, emitting {@code UP} only.
 * It is registered through {@code ThermalSources.registerContributor} only while
 * {@code ThermalRegistry.isRegistrationOpen()} (RECONCILIATION-WF2 R-6); otherwise one WARN and GT12
 * fails its precondition instead of the mod constructor throwing.
 *
 * <p>Owner: lane L7b. {@link #enabled()} and the constants are final (L1).
 */
public final class ThermalTestContent {

    /** The Forge system property naming the namespaces whose gametests load. */
    public static final String NAMESPACES_PROPERTY = "forge.enabledGameTestNamespaces";

    /** Registry id of the test receiver block. */
    public static final ResourceLocation RECEIVER_ID = new ResourceLocation(NotMineLegacy.MODID, "thermal_test_receiver");

    /** Contributor id of the gametest-only lodestone UP-only source (GT12). */
    public static final ResourceLocation LODESTONE_CONTRIBUTOR_ID = new ResourceLocation(NotMineLegacy.MODID, "gametest_lodestone_up");

    /** The receiver's emission axis. */
    public static final EnumProperty<Direction.Axis> AXIS = BlockStateProperties.AXIS;

    /** The receiver's visible thermal step; 0 = rest. */
    public static final IntegerProperty LEVEL = IntegerProperty.create("level", 0, 3);

    private static final Logger LOGGER = LogUtils.getLogger();

    /** Set once by {@link #register}; null when not enabled. */
    @Nullable
    private static DeferredRegister<Block> blocks;

    @Nullable
    private static RegistryObject<Block> receiver;

    private ThermalTestContent() {}

    /**
     * True only when not in production <b>and</b> {@code forge.enabledGameTestNamespaces}, split on
     * commas, contains {@code notminelegacy}. An absent or empty value is false here, although Forge
     * treats an empty value as "all namespaces". {@code ForgeGameTestHooks.isGametestEnabled()} is
     * deliberately not used: it is true in every sibling's IDE run, and siblings set the property to
     * their own mod id. Entries are compared exactly, as Forge does (no trimming).
     */
    public static boolean enabled() {
        if (FMLEnvironment.production) return false;
        String namespaces = System.getProperty(NAMESPACES_PROPERTY);
        if (namespaces == null || namespaces.isBlank()) return false;
        for (String namespace : namespaces.split(",")) {
            if (namespace.equals(NotMineLegacy.MODID)) return true;
        }
        return false;
    }

    /**
     * Registers the test block on the mod bus and the lodestone contributor through
     * {@code ThermalSources.registerContributor}. Call only when {@link #enabled()}. A second call
     * does nothing.
     */
    public static void register(IEventBus modBus) {
        if (blocks != null) return;
        DeferredRegister<Block> register = DeferredRegister.create(ForgeRegistries.BLOCKS, NotMineLegacy.MODID);
        receiver = register.register(RECEIVER_ID.getPath(), ThermalTestReceiverBlock::new);
        register.register(modBus);
        blocks = register;
        registerLodestoneContributor();
    }

    /** Whether {@link #register} ran and the receiver block is registered. */
    public static boolean isRegistered() {
        RegistryObject<Block> block = receiver;
        return block != null && block.isPresent();
    }

    /**
     * The registered receiver block.
     *
     * @throws IllegalStateException when not registered (not {@link #enabled()})
     */
    public static Block receiverBlock() {
        if (!isRegistered()) {
            throw new IllegalStateException("NML thermal test receiver not registered (gametests not enabled for "
                    + NotMineLegacy.MODID + ")");
        }
        return receiver.get();
    }

    /**
     * The receiver state with {@code AXIS = axis} and {@code LEVEL = level}.
     *
     * @param level 0..3
     * @throws IllegalStateException when not registered (not {@link #enabled()})
     */
    public static BlockState receiverState(Direction.Axis axis, int level) {
        return receiverBlock().defaultBlockState().setValue(AXIS, axis).setValue(LEVEL, level);
    }

    // ------------------------------------------------------------------ lodestone contributor (GT12)

    private static void registerLodestoneContributor() {
        if (!ThermalRegistry.isRegistrationOpen()) {
            LOGGER.warn("[NML/temperature] gametest lodestone contributor {} not registered: contributor registration is closed",
                    LODESTONE_CONTRIBUTOR_ID);
            return;
        }
        try {
            ThermalSources.registerContributor(LodestoneUpContributor.INSTANCE);
        } catch (UnsupportedOperationException e) {
            LOGGER.warn("[NML/temperature] gametest lodestone contributor {} not registered: {}",
                    LODESTONE_CONTRIBUTOR_ID, e.getMessage());
        }
    }

    /** Every lodestone state: +1.0, range 0, UP only. A holder class, so production never builds the source. */
    private static final class LodestoneUpContributor implements ThermalSourceContributor {

        static final LodestoneUpContributor INSTANCE = new LodestoneUpContributor();

        private static final ThermalSource SOURCE = ThermalSource.builder(LODESTONE_CONTRIBUTOR_ID)
                .strength(1.0F)
                .range(0)
                .emitFaces(Direction.UP)
                .build();

        @Override
        public ResourceLocation id() {
            return LODESTONE_CONTRIBUTOR_ID;
        }

        @Override
        public void contribute(Builder b) {
            b.block(Blocks.LODESTONE, SOURCE);
        }
    }
}
