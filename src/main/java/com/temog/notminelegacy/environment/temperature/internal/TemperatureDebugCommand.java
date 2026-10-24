package com.temog.notminelegacy.environment.temperature.internal;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.temog.notminelegacy.environment.temperature.ThermalSource;
import com.temog.notminelegacy.environment.temperature.ThermalSources;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import javax.annotation.Nullable;
import java.util.Locale;

/**
 * Not API. {@code /notminelegacy temperature ...} (v2.1 section 12.2), registered on
 * {@code RegisterCommandsEvent} through {@link ThermalLifecycleEvents}; server only, so every
 * subcommand runs on the server thread and the facade gate passes.
 *
 * <table>
 *   <tr><th>Subcommand</th><th>Permission</th><th>Output</th></tr>
 *   <tr><td>{@code at [pos]}</td><td>{@link TemperatureConfig#commandPermission()}</td>
 *       <td>biomeBase, ambient, local heat / cold / net, effective, exposed, depth, provider id;
 *       NaN printed as {@code unavailable}</td></tr>
 *   <tr><td>{@code sources [pos] [radius 0-4]}</td><td>same</td>
 *       <td>dominantHeat and dominantCold (id, strength, range, cell); wake/ranged/receiver
 *       membership of the cell's state</td></tr>
 *   <tr><td>{@code stats}</td><td>same</td>
 *       <td>generation, table sizes, maxRange, armed flag, per-level tracker members and ledger
 *       entries, provider id and fault flag, counters</td></tr>
 *   <tr><td>{@code rebuild}</td><td>{@link TemperatureConfig#rebuildPermission()}</td>
 *       <td>{@code requestRebuild()}; prints the new generation on the next tick</td></tr>
 * </table>
 * Never loads chunks: an unloaded position prints {@code unloaded}.
 *
 * <p>Owner: lane L6.
 */
public final class TemperatureDebugCommand {

    /** Root literal (U9: {@code /notminelegacy}, no collision risk with other mods' {@code /nml}). */
    public static final String ROOT = "notminelegacy";
    /** Subcommand literal under {@link #ROOT}. */
    public static final String SUBCOMMAND = "temperature";

    private TemperatureDebugCommand() {}

    /** Registers {@code /notminelegacy temperature} and its subcommands. */
    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, CommandBuildContext buildContext) {
        LiteralArgumentBuilder<CommandSourceStack> temperature = Commands.literal(SUBCOMMAND)
                .requires(src -> src.hasPermission(TemperatureConfig.commandPermission()))
                .then(Commands.literal("at")
                        .executes(ctx -> at(ctx, BlockPos.containing(ctx.getSource().getPosition())))
                        .then(Commands.argument("pos", BlockPosArgument.blockPos())
                                .executes(ctx -> at(ctx, BlockPosArgument.getBlockPos(ctx, "pos")))))
                .then(Commands.literal("sources")
                        .executes(ctx -> sources(ctx, BlockPos.containing(ctx.getSource().getPosition()), 0))
                        .then(Commands.argument("pos", BlockPosArgument.blockPos())
                                .executes(ctx -> sources(ctx, BlockPosArgument.getBlockPos(ctx, "pos"), 0))
                                .then(Commands.argument("radius", IntegerArgumentType.integer(0, 4))
                                        .executes(ctx -> sources(ctx, BlockPosArgument.getBlockPos(ctx, "pos"),
                                                IntegerArgumentType.getInteger(ctx, "radius"))))))
                .then(Commands.literal("stats").executes(TemperatureDebugCommand::stats))
                .then(Commands.literal("rebuild")
                        .requires(src -> src.hasPermission(TemperatureConfig.rebuildPermission()))
                        .executes(TemperatureDebugCommand::rebuild));
        dispatcher.register(Commands.literal(ROOT).then(temperature));
    }

    private static void line(CommandContext<CommandSourceStack> ctx, String text) {
        ctx.getSource().sendSuccess(() -> Component.literal(text), false);
    }

    private static String f(float v) {
        return Float.isNaN(v) ? "unavailable" : String.format(Locale.ROOT, "%.3f", v);
    }

    private static String src(@Nullable ThermalSource s, @Nullable BlockPos cell) {
        if (s == null) return "none";
        return s.id() + " strength=" + f(s.strength()) + " range=" + s.range()
                + " cell=" + (cell == null ? "unknown" : cell.getX() + "," + cell.getY() + "," + cell.getZ());
    }

    /** Null (after printing the reason) when the position cannot be read. */
    @Nullable
    private static TemperatureDiagnostics diagnose(CommandContext<CommandSourceStack> ctx, BlockPos pos, int radius) {
        ServerLevel level = ctx.getSource().getLevel();
        if (LocalField.fullChunk(level, pos.getX(), pos.getZ()) == null) {
            line(ctx, "unloaded");
            return null;
        }
        if (!TemperatureGate.pass(level)) {
            line(ctx, "unavailable");
            return null;
        }
        TemperatureDiagnostics d = LocalField.diagnose(level, pos, radius);
        if (d == null) {
            line(ctx, "unavailable");
        }
        return d;
    }

    private static int at(CommandContext<CommandSourceStack> ctx, BlockPos pos) {
        TemperatureDiagnostics d = diagnose(ctx, pos, 0);
        if (d == null) return 0;
        line(ctx, "temperature at " + pos.getX() + "," + pos.getY() + "," + pos.getZ()
                + " gameTime=" + d.gameTime());
        line(ctx, "biomeBase=" + f(d.biomeBase()) + " ambient=" + f(d.ambient()));
        line(ctx, "local heat=" + f(d.localHeat()) + " cold=" + f(d.localCold()) + " net=" + f(d.local()));
        line(ctx, "effective=" + f(d.effective()));
        line(ctx, "exposed=" + d.exposed() + " depth=" + d.depth());
        line(ctx, "provider=" + AmbientProviders.activeProviderId());
        return 1;
    }

    private static int sources(CommandContext<CommandSourceStack> ctx, BlockPos pos, int radius) {
        TemperatureDiagnostics d = diagnose(ctx, pos, radius);
        if (d == null) return 0;
        ServerLevel level = ctx.getSource().getLevel();
        line(ctx, "temperature sources at " + pos.getX() + "," + pos.getY() + "," + pos.getZ()
                + " radius=" + d.radius() + " (requested " + radius + ")");
        line(ctx, "dominantHeat: " + src(d.dominantHeat(), d.dominantHeatPos()) + " localHeat=" + f(d.localHeat()));
        line(ctx, "dominantCold: " + src(d.dominantCold(), d.dominantColdPos()) + " localCold=" + f(d.localCold()));
        ThermalSnapshot snap = ThermalRegistry.current();
        LevelChunk chunk = level.isOutsideBuildHeight(pos) ? null : LocalField.fullChunk(level, pos.getX(), pos.getZ());
        if (snap != null && chunk != null) {
            BlockState state = chunk.getBlockState(pos);
            line(ctx, "cell state " + state.getBlock().builtInRegistryHolder().key().location()
                    + ": wake=" + snap.isWakeState(state) + " ranged=" + snap.isRangedState(state)
                    + " receiver=" + snap.isReceiverState(state));
        }
        return 1;
    }

    private static int stats(CommandContext<CommandSourceStack> ctx) {
        MinecraftServer server = ctx.getSource().getServer();
        line(ctx, "temperature stats: generation=" + ThermalRegistry.generation());
        ThermalSnapshot s = ThermalRegistry.current();
        if (s == null) {
            line(ctx, "snapshot: none");
        } else {
            line(ctx, "snapshot: states=" + s.stateCount() + " wake=" + s.wakeSetSize()
                    + " ranged=" + s.rangedSetSize() + " receiver=" + s.receiverSetSize()
                    + " fluids=" + s.fluidCount() + " entities=" + s.entityCount() + " maxRange=" + s.maxRange());
        }
        line(ctx, "tracker armed=" + ThermalEntityTracker.isArmed());
        for (ServerLevel level : server.getAllLevels()) {
            line(ctx, level.dimension().location() + ": members=" + ThermalEntityTracker.memberCount(level)
                    + " ledger=" + ContactLedger.size(level));
        }
        line(ctx, "provider=" + AmbientProviders.activeProviderId()
                + " faulted=" + AmbientProviders.isActiveProviderFaulted());
        line(ctx, TemperatureCounters.describe());
        return 1;
    }

    private static int rebuild(CommandContext<CommandSourceStack> ctx) {
        MinecraftServer server = ctx.getSource().getServer();
        CommandSourceStack source = ctx.getSource();
        long before = ThermalRegistry.generation();
        int startTick = server.getTickCount();
        ThermalSources.requestRebuild();
        line(ctx, "rebuild requested (generation " + before + ")");
        // The rebuild runs at ServerTickEvent START, which fires before tickCount is incremented in
        // MinecraftServer#tickServer. Once getTickCount() > startTick that build has happened; until
        // then re-queue (a queued task may be polled again before the next tick begins).
        server.tell(new TickTask(startTick, new Runnable() {
            @Override
            public void run() {
                if (server.getTickCount() <= startTick && server.isRunning()) {
                    server.tell(new TickTask(startTick, this));
                    return;
                }
                long now = ThermalRegistry.generation();
                source.sendSuccess(() -> Component.literal("rebuild done: generation " + before + " -> " + now
                        + (now == before ? " (unchanged; build may still be pending)" : "")), false);
            }
        }));
        return 1;
    }
}
