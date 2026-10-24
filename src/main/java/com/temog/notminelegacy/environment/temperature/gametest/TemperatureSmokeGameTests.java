package com.temog.notminelegacy.environment.temperature.gametest;

import com.mojang.logging.LogUtils;
import com.temog.notminelegacy.NotMineLegacy;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestAssertException;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;

/**
 * Not API. GT9 (WF2 gate G5, lane L9): the dedicated-server command smoke, run through the server's
 * own command dispatcher instead of a console.
 *
 * <p>Why a gametest: ForgeGradle's {@code runServer} does not forward stdin, and the WF2 gradle
 * wrapper has no stdin, so console commands cannot be scripted there. This test sends
 * {@code /notminelegacy temperature at}, {@code sources}, {@code stats} and {@code rebuild} through
 * {@code Commands#performPrefixedCommand} (the same call {@code DedicatedServer#handleConsoleInputs}
 * makes for console input) with a permission-4 "Server" source, and captures every feedback line.
 * {@code stop} is not sent: the GameTestServer halts by itself after the last batch, and that clean
 * shutdown is the G5 "stops cleanly" check.
 *
 * <p>Runs in its own batch, because {@code rebuild} bumps the snapshot generation and GT4 counts
 * generations.
 */
@GameTestHolder(NotMineLegacy.MODID)
@PrefixGameTestTemplate(false)
public final class TemperatureSmokeGameTests {

    private static final String BATCH = "nml_temp_gt9_smoke";
    private static final String ROOT = "/notminelegacy temperature ";
    private static final Logger LOGGER = LogUtils.getLogger();

    private TemperatureSmokeGameTests() {}

    /** A console-like command sink that records every success and failure line, and logs it. */
    private static final class Capture implements CommandSource {
        final List<String> lines = new ArrayList<>();

        @Override
        public void sendSystemMessage(Component message) {
            String text = message.getString();
            lines.add(text);
            LOGGER.info("[GT9] {}", text);
        }

        @Override
        public boolean acceptsSuccess() {
            return true;
        }

        @Override
        public boolean acceptsFailure() {
            return true;
        }

        @Override
        public boolean shouldInformAdmins() {
            return false;
        }

        boolean any(String prefix) {
            for (String l : lines) {
                if (l.startsWith(prefix)) return true;
            }
            return false;
        }

        String last() {
            return lines.isEmpty() ? "<no output>" : lines.get(lines.size() - 1);
        }
    }

    /** Runs one command on a fresh capture; returns the capture after recording the exit code. */
    private static Capture exec(MinecraftServer server, CommandSourceStack base, String command, List<String> failures) {
        Capture cap = new Capture();
        LOGGER.info("[GT9] > {}", command);
        int result = server.getCommands().performPrefixedCommand(base.withSource(cap), command);
        if (result != 1) {
            failures.add(command + " returned " + result + " (last line: " + cap.last() + ")");
        }
        return cap;
    }

    private static void need(Capture cap, String prefix, String command, List<String> failures) {
        if (!cap.any(prefix)) failures.add(command + ": no line starting with '" + prefix + "' in " + cap.lines);
    }

    /**
     * GT9: {@code at}, {@code sources}, {@code stats} and {@code rebuild} all execute with result 1
     * and print their documented lines; {@code rebuild} reports a higher generation on a later tick.
     */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = 200)
    public static void gt9_debug_commands_via_dispatcher(final GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        BlockPos pos = helper.absolutePos(new BlockPos(0, 1, 0));
        CommandSourceStack base = new CommandSourceStack(CommandSource.NULL, Vec3.atCenterOf(pos), Vec2.ZERO,
                helper.getLevel(), 4, "Server", Component.literal("Server"), server, null);
        String xyz = pos.getX() + " " + pos.getY() + " " + pos.getZ();
        List<String> failures = new ArrayList<>();

        String at = ROOT + "at " + xyz;
        Capture atOut = exec(server, base, at, failures);
        need(atOut, "temperature at ", at, failures);
        need(atOut, "biomeBase=", at, failures);
        need(atOut, "local heat=", at, failures);
        need(atOut, "effective=", at, failures);
        need(atOut, "provider=", at, failures);

        String atHere = ROOT + "at";
        Capture atHereOut = exec(server, base, atHere, failures);
        need(atHereOut, "effective=", atHere, failures);

        String sources = ROOT + "sources " + xyz + " 1";
        Capture srcOut = exec(server, base, sources, failures);
        need(srcOut, "temperature sources at ", sources, failures);
        need(srcOut, "dominantHeat: ", sources, failures);
        need(srcOut, "dominantCold: ", sources, failures);
        need(srcOut, "cell state ", sources, failures);

        String stats = ROOT + "stats";
        Capture statsOut = exec(server, base, stats, failures);
        need(statsOut, "temperature stats: generation=", stats, failures);
        need(statsOut, "snapshot: states=", stats, failures);
        need(statsOut, "tracker armed=", stats, failures);
        need(statsOut, "provider=", stats, failures);

        String rebuild = ROOT + "rebuild";
        Capture rebuildOut = exec(server, base, rebuild, failures);
        need(rebuildOut, "rebuild requested (generation ", rebuild, failures);

        if (!failures.isEmpty()) {
            helper.fail("GT9: " + String.join("; ", failures));
            return;
        }
        helper.succeedWhen(() -> {
            String done = null;
            for (String l : rebuildOut.lines) {
                if (l.startsWith("rebuild done: generation ")) done = l;
            }
            if (done == null) throw new GameTestAssertException("GT9: rebuild has not reported done yet");
            if (done.contains("unchanged")) throw new GameTestAssertException("GT9: rebuild left the generation unchanged: " + done);
        });
    }
}
