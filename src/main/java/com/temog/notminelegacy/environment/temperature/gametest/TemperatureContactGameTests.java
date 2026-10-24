package com.temog.notminelegacy.environment.temperature.gametest;

import com.mojang.logging.LogUtils;
import com.temog.notminelegacy.NotMineLegacy;
import com.temog.notminelegacy.environment.temperature.NmlTemperature;
import com.temog.notminelegacy.environment.temperature.TemperatureChannel;
import com.temog.notminelegacy.environment.temperature.ThermalContacts;
import com.temog.notminelegacy.environment.temperature.ThermalSource;
import com.temog.notminelegacy.environment.temperature.ThermalSources;
import com.temog.notminelegacy.environment.temperature.internal.ContactLedger;
import com.temog.notminelegacy.environment.temperature.internal.TemperatureConfig;
import com.temog.notminelegacy.environment.temperature.internal.TemperatureCounters;
import com.temog.notminelegacy.environment.temperature.internal.TemperatureGate;
import com.temog.notminelegacy.environment.temperature.internal.ThermalEntityTracker;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestAssertException;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.animal.SnowGolem;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Snowball;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.entity.EntityLeaveLevelEvent;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

/**
 * Not API. Contact-path gametests (WF2 lane L7b; v2.1 section 7.3 rows GT5, GT5b, GT6, GT13, GT16
 * with errata E-3, E-5, E-7): GT5 (contact faces, projectile, independent expiry, falling-strength
 * lag, three reads, disarmed config, probe ratio), GT5b (synthetic Leave / removal pair), GT6
 * (4096 receivers asleep), GT13 (chain decay) and GT16 (ledger cap).
 *
 * <p>Every test runs on the in-memory {@code notminelegacy:empty} template (L7a's
 * {@code NmlGameTestTemplates}) and drives itself with a small per-tick {@link Script}: steps run in
 * order, an {@code await} fails with a named message before the gametest timeout, and cleanups run
 * on success and on failure. Tests that read level-wide state (ledger size, tracker counters,
 * config, membership) or use a large footprint run in their own batch, so no other test runs
 * beside them. Snow golems are spawned without free will (no goals: no wandering, no snowballs)
 * but keep their physics, so the under slab sees them {@code onGround()}.
 *
 * <p>Inert unless gametests are enabled for {@code notminelegacy}: Forge registers these methods only
 * for an enabled namespace, and each test first checks {@link ThermalTestContent#isRegistered()}.
 *
 * <p>Notes for G3: GT16 should leave exactly one ledger-cap WARN in {@code latest.log}; GT5b runs the
 * synthetic pair (E-7) and the real ticket demotion/unload stays a WF3 check.
 *
 * <p>Owner: lane L7b.
 */
@GameTestHolder(NotMineLegacy.MODID)
@PrefixGameTestTemplate(false)
public final class TemperatureContactGameTests {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final String BATCH_CONTACT = "nml_temp_contact";
    private static final String BATCH_PROBES = "nml_temp_contact_probes";
    private static final String BATCH_DISARMED = "nml_temp_contact_disarmed";
    private static final String BATCH_GT5B = "nml_temp_contact_gt5b";
    private static final String BATCH_GT6 = "nml_temp_contact_gt6";
    private static final String BATCH_GT16 = "nml_temp_contact_gt16";

    private static final float EPS = 1.0E-5F;

    /** Silent placement: no neighbour updates and no shape updates (setup and cleanup only). */
    private static final int SILENT = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;

    private TemperatureContactGameTests() {}

    // ======================================================================================================
    // GT5: contact faces (UP / EAST / DOWN), three reads, contact polling then sleep
    // ======================================================================================================

    /** GT5: a snow golem standing on the receiver is reported on the receiver's UP face only. */
    @GameTest(template = "empty", batch = BATCH_CONTACT, timeoutTicks = 200)
    public static void gt5_contact_on_top(final GameTestHelper helper) {
        contactFaceTest(helper, "GT5-top", Direction.UP);
    }

    /** GT5: a golem standing east of the cell touches it with its WEST slab, reported on the cell's EAST face. */
    @GameTest(template = "empty", batch = BATCH_CONTACT, timeoutTicks = 200)
    public static void gt5_contact_east_side(final GameTestHelper helper) {
        contactFaceTest(helper, "GT5-east", Direction.EAST);
    }

    /** GT5: a golem whose head touches a receiver ceiling is reported on the ceiling's DOWN face. */
    @GameTest(template = "empty", batch = BATCH_CONTACT, timeoutTicks = 200)
    public static void gt5_contact_under_ceiling(final GameTestHelper helper) {
        contactFaceTest(helper, "GT5-ceiling", Direction.DOWN);
    }

    /**
     * One geometry per face. UP: the golem stands on the receiver. EAST: an X-axis receiver, the
     * golem on the ground with its min X 0.02 east of the receiver's east face. DOWN: a receiver at
     * relative y 3, the golem without gravity with its top flush with the receiver's bottom (the over
     * slab [maxY, maxY + e] reaches the receiver cell; the side slabs' upper cell is
     * floor(maxY - 1e-7), one below it).
     */
    private static void contactFaceTest(GameTestHelper helper, String name, Direction face) {
        ServerLevel level = helper.getLevel();
        Script s = new Script(helper, name);
        BlockPos receiverPos = face == Direction.EAST ? abs(helper, 1, 0, 2)
                : face == Direction.DOWN ? abs(helper, 2, 3, 2) : abs(helper, 2, 0, 2);
        Direction.Axis axis = face.getAxis();
        SnowGolem[] golem = new SnowGolem[1];
        float[] expected = new float[1];

        s.then(() -> {
            requireReady(name, level, true);
            expected[0] = entityStrength(name, level, EntityType.SNOW_GOLEM);
            level.setBlock(receiverPos, ThermalTestContent.receiverState(axis, 0), Block.UPDATE_ALL);
            golem[0] = createGolem(name, level);
            double x;
            double y;
            double z = receiverPos.getZ() + 0.5;
            if (face == Direction.EAST) {
                x = receiverPos.getX() + 1.02 + golem[0].getBbWidth() / 2.0;
                y = receiverPos.getY();
            } else if (face == Direction.DOWN) {
                x = receiverPos.getX() + 0.5;
                // Flush: the golem's top sits exactly on the receiver's bottom face. With the top inside
                // the receiver cell, the side slabs (which span bb exactly in y) would also include
                // that shared cell and legitimately report N/S/E/W contacts too (v2.1 section 5.3).
                y = receiverPos.getY() - golem[0].getBbHeight();
                golem[0].setNoGravity(true);
            } else {
                x = receiverPos.getX() + 0.5;
                y = receiverPos.getY() + 1.0;
            }
            addGolem(name, level, golem[0], x, y, z);
        });
        s.await("the golem's contact on the receiver's " + face + " face", 4 * interval() + 20,
                () -> live(ThermalContacts.read(level, receiverPos, face)));
        s.then(() -> {
            check(ThermalEntityTracker.isMember(level, golem[0]), name + ": the golem is not a tracker member");
            for (Direction f : Direction.values()) {
                float v = ThermalContacts.read(level, receiverPos, f);
                if (f == face) {
                    check(near(v, expected[0]), name + ": read(" + f + ") = " + v + ", expected the golem's " + expected[0]);
                } else {
                    check(v == 0.0F, name + ": read(" + f + ") = " + v + ", expected 0 (only " + face + " is touched)");
                }
            }
            // three reads in one tick agree, and match the ledger's signed parts
            float r1 = ThermalContacts.read(level, receiverPos, face);
            float r2 = ThermalContacts.read(level, receiverPos, face);
            float r3 = ThermalContacts.read(level, receiverPos, face);
            check(Float.floatToRawIntBits(r1) == Float.floatToRawIntBits(r2)
                            && Float.floatToRawIntBits(r2) == Float.floatToRawIntBits(r3),
                    name + ": three reads in one tick disagree: " + r1 + ", " + r2 + ", " + r3);
            float heat = ContactLedger.readHeat(level, receiverPos, face);
            float cold = ContactLedger.readCold(level, receiverPos, face);
            check(near(heat + cold, r1), name + ": readHeat + readCold = " + heat + " + " + cold + " but read = " + r1);
            check(expected[0] < 0.0F ? heat == 0.0F : cold == 0.0F, name + ": the other sign should be empty (heat "
                    + heat + ", cold " + cold + ")");
            check(hasTick(level, receiverPos), name + ": a live contact should keep a tick scheduled on the receiver");
            golem[0].discard();
        });
        s.await("the receiver to sleep after the golem left (read 0 and no scheduled tick)",
                3 * ttl() + 20,
                () -> ThermalContacts.read(level, receiverPos, face) == 0.0F && !hasTick(level, receiverPos));
        s.then(() -> {
            check(!ThermalEntityTracker.isMember(level, golem[0]), name + ": a discarded golem is still a member");
            check(levelAt(level, receiverPos) == 0, name + ": a cold contact must leave the heat-only receiver at rest");
        });
        s.onFinish(() -> {
            if (golem[0] != null && !golem[0].isRemoved()) golem[0].discard();
            clearBox(level, helper, 1, 0, 1, 3, 4, 3);
        });
        s.start();
    }

    // ======================================================================================================
    // GT5: projectile hit
    // ======================================================================================================

    /** GT5: a snowball hitting the receiver's top records the snowball's source on UP and wakes the receiver. */
    @GameTest(template = "empty", batch = BATCH_CONTACT, timeoutTicks = 200)
    public static void gt5_projectile_hit(final GameTestHelper helper) {
        String name = "GT5-projectile";
        ServerLevel level = helper.getLevel();
        Script s = new Script(helper, name);
        BlockPos receiverPos = abs(helper, 2, 0, 2);
        Snowball[] ball = new Snowball[1];
        float[] expected = new float[1];

        s.then(() -> {
            requireReady(name, level, false);
            expected[0] = entityStrength(name, level, EntityType.SNOWBALL);
            level.setBlock(receiverPos, ThermalTestContent.receiverState(Direction.Axis.Y, 0), Block.UPDATE_ALL);
            Snowball snowball = new Snowball(level, receiverPos.getX() + 0.5, receiverPos.getY() + 2.5, receiverPos.getZ() + 0.5);
            snowball.setDeltaMovement(0.0, -0.5, 0.0);
            check(level.addFreshEntity(snowball), name + ": the snowball was not added");
            ball[0] = snowball;
        });
        s.await("the snowball's contact on UP", 40, () -> live(ThermalContacts.read(level, receiverPos, Direction.UP)));
        s.then(() -> {
            float v = ThermalContacts.read(level, receiverPos, Direction.UP);
            check(near(v, expected[0]), name + ": read(UP) = " + v + ", expected the snowball's " + expected[0]);
            for (Direction f : Direction.values()) {
                if (f == Direction.UP) continue;
                check(ThermalContacts.read(level, receiverPos, f) == 0.0F, name + ": read(" + f + ") should be 0");
            }
            check(hasTick(level, receiverPos), name + ": fromProjectile should have scheduled the receiver's tick");
        });
        s.await("the receiver to sleep after the contact expired", 3 * ttl() + 20,
                () -> ThermalContacts.read(level, receiverPos, Direction.UP) == 0.0F && !hasTick(level, receiverPos));
        s.onFinish(() -> {
            if (ball[0] != null && !ball[0].isRemoved()) ball[0].discard();
            clearBox(level, helper, 1, 0, 1, 3, 4, 3);
        });
        s.start();
    }

    // ======================================================================================================
    // GT5: independent heat/cold expiry, falling-strength lag
    // ======================================================================================================

    /**
     * GT5: heat and cold on one face expire independently, in both orders. P: heat once, then cold
     * every tick; one TTL later the heat is gone while the cold lives. Q: the reverse. Then both stop
     * and everything expires.
     */
    @GameTest(template = "empty", batch = BATCH_CONTACT, timeoutTicks = 200)
    public static void gt5_independent_expiry(final GameTestHelper helper) {
        String name = "GT5-expiry";
        ServerLevel level = helper.getLevel();
        Script s = new Script(helper, name);
        BlockPos p = abs(helper, 1, 2, 1);
        BlockPos q = abs(helper, 3, 2, 1);
        Direction face = Direction.UP;
        float heat = 1.5F;
        float cold = -0.8F;
        int[] ttl = new int[1];

        s.then(() -> {
            requireReady(name, level, false);
            ttl[0] = ttl();
            check(ContactLedger.record(level, p, face, heat), name + ": record(P, heat) refused");
            check(ContactLedger.record(level, q, face, cold), name + ": record(Q, cold) refused");
        });
        // ticks t0 .. t0 + ttl + 1: P gets cold every tick, Q gets heat every tick
        s.eachDynamic(() -> ttl[0] + 2, e -> {
            ContactLedger.record(level, p, face, cold);
            ContactLedger.record(level, q, face, heat);
        });
        s.then(() -> {
            // t0 + ttl + 1: the single records of t0 expired under either expiry convention
            check(ContactLedger.readHeat(level, p, face) == 0.0F, name + ": P heat should have expired while cold continued, readHeat = "
                    + ContactLedger.readHeat(level, p, face));
            check(near(ContactLedger.readCold(level, p, face), cold), name + ": P cold should be live, readCold = "
                    + ContactLedger.readCold(level, p, face));
            check(near(ThermalContacts.read(level, p, face), cold), name + ": P read should equal the live cold");
            check(ContactLedger.readCold(level, q, face) == 0.0F, name + ": Q cold should have expired while heat continued, readCold = "
                    + ContactLedger.readCold(level, q, face));
            check(near(ContactLedger.readHeat(level, q, face), heat), name + ": Q heat should be live, readHeat = "
                    + ContactLedger.readHeat(level, q, face));
            check(near(ThermalContacts.read(level, q, face), heat), name + ": Q read should equal the live heat");
        });
        s.idleDynamic(() -> ttl[0] + 2);
        s.then(() -> {
            for (BlockPos pos : new BlockPos[]{p, q}) {
                check(ThermalContacts.read(level, pos, face) == 0.0F
                                && ContactLedger.readHeat(level, pos, face) == 0.0F
                                && ContactLedger.readCold(level, pos, face) == 0.0F,
                        name + ": every slot should have expired at " + pos);
            }
        });
        s.start();
    }

    /**
     * GT5: a falling strength lags by at most one TTL. Heat 2.0 once, then heat 0.5 every tick: until
     * the 2.0 expires the face may read 2.0 (the live larger magnitude stays), but from TTL + 1 ticks on
     * it must read 0.5, and the contact never drops out while it is refreshed.
     */
    @GameTest(template = "empty", batch = BATCH_CONTACT, timeoutTicks = 200)
    public static void gt5_falling_strength_lag(final GameTestHelper helper) {
        String name = "GT5-lag";
        ServerLevel level = helper.getLevel();
        Script s = new Script(helper, name);
        BlockPos r = abs(helper, 2, 2, 3);
        Direction face = Direction.UP;
        float strong = 2.0F;
        float weak = 0.5F;
        int[] ttl = new int[1];
        int[] firstFallen = {-1};

        s.then(() -> {
            requireReady(name, level, false);
            ttl[0] = ttl();
            check(ContactLedger.record(level, r, face, strong), name + ": record(strong) refused");
        });
        s.eachDynamic(() -> 2 * ttl[0] + 2, e -> {
            ContactLedger.record(level, r, face, weak);
            float h = ContactLedger.readHeat(level, r, face);
            check(h >= weak - EPS && h <= strong + EPS, name + ": tick +" + e + " readHeat = " + h
                    + ", expected " + weak + " or the lagging " + strong);
            if (near(h, weak) && firstFallen[0] < 0) firstFallen[0] = e;
            if (e > ttl[0]) {
                check(near(h, weak), name + ": tick +" + e + " readHeat = " + h + ": the falling strength lagged beyond TTL "
                        + ttl[0]);
            }
        });
        s.then(() -> {
            check(firstFallen[0] >= 0 && firstFallen[0] <= ttl[0] + 1,
                    name + ": falling-strength lag " + firstFallen[0] + " ticks exceeds TTL " + ttl[0]);
            LOGGER.info("[NML/temperature] {}: falling-strength lag {} ticks (TTL {})", name, firstFallen[0], ttl[0]);
        });
        s.idleDynamic(() -> ttl[0] + 2);
        s.then(() -> check(ContactLedger.readHeat(level, r, face) == 0.0F, name + ": heat should have expired once the records stopped"));
        s.start();
    }

    /**
     * GT5 (Sol S2-2): every live report counts. Heat 3, 2, 1 on ticks +0, +1, +2, then 2.5 on +5
     * (it evicts the 2 and the 1, not the 3); cold mirrors it on another face. On every tick the
     * face must read the largest magnitude among the reports still live (recorded at {@code t},
     * live while {@code t + TTL > now}), so at +TTL+1 the 1 recorded on +2 is still read (the old
     * two-value slot read 0 there).
     */
    @GameTest(template = "empty", batch = BATCH_CONTACT, timeoutTicks = 200)
    public static void gt5_ledger_frontier(final GameTestHelper helper) {
        String name = "GT5-frontier";
        ServerLevel level = helper.getLevel();
        Script s = new Script(helper, name);
        BlockPos r = abs(helper, 1, 2, 3);
        Direction heatFace = Direction.UP;
        Direction coldFace = Direction.NORTH;
        int[] at = {0, 1, 2, 5};
        float[] strengths = {3.0F, 2.0F, 1.0F, 2.5F};
        long[] recordedAt = new long[at.length];
        int[] ttl = new int[1];
        int[] checkedLate = {0};

        s.then(() -> {
            requireReady(name, level, false);
            ttl[0] = ttl();
            java.util.Arrays.fill(recordedAt, Long.MIN_VALUE);
        });
        s.eachDynamic(() -> at[at.length - 1] + ttl[0] + 3, e -> {
            long now = level.getGameTime();
            for (int i = 0; i < at.length; i++) {
                if (at[i] != e) continue;
                check(ContactLedger.record(level, r, heatFace, strengths[i]), name + ": record(heat " + strengths[i] + ") refused");
                check(ContactLedger.record(level, r, coldFace, -strengths[i]), name + ": record(cold " + -strengths[i] + ") refused");
                recordedAt[i] = now;
            }
            float expected = 0.0F;
            for (int i = 0; i < at.length; i++) {
                if (recordedAt[i] != Long.MIN_VALUE && recordedAt[i] + ttl[0] > now) expected = Math.max(expected, strengths[i]);
            }
            float h = ContactLedger.readHeat(level, r, heatFace);
            float c = ContactLedger.readCold(level, r, coldFace);
            check(near(h, expected), name + ": tick +" + e + " readHeat = " + h + ", expected the largest live report " + expected);
            check(near(c, -expected), name + ": tick +" + e + " readCold = " + c + ", expected " + -expected);
            check(ContactLedger.readCold(level, r, heatFace) == 0.0F && ContactLedger.readHeat(level, r, coldFace) == 0.0F,
                    name + ": tick +" + e + ": heat and cold leaked across signs");
            if (e == ttl[0] + 1) {
                // Sol's case: the 3 (+0) and the 2 (+1) have expired, the 1 (+2) has not; the 2.5 (+5) dominates it.
                check(near(h, strengths[3]), name + ": tick +" + e + " readHeat = " + h + ", expected the 2.5 recorded on +5");
                checkedLate[0]++;
            }
        });
        s.then(() -> {
            check(checkedLate[0] == 1, name + ": the TTL + 1 tick was not checked");
            LOGGER.info("[NML/temperature] {}: ledger frontier matched the live-report maximum on every tick (TTL {})", name, ttl[0]);
        });
        s.start();
    }

    /**
     * GT5 (Sol S2-2): Sol's exact counter-example with nothing after it. Heat 3, 2, 1 on ticks +0,
     * +1, +2: at +TTL+1 only the 1 is live and the face must read 1, not 0.
     */
    @GameTest(template = "empty", batch = BATCH_CONTACT, timeoutTicks = 200)
    public static void gt5_ledger_three_falling(final GameTestHelper helper) {
        String name = "GT5-three-falling";
        ServerLevel level = helper.getLevel();
        Script s = new Script(helper, name);
        BlockPos r = abs(helper, 3, 2, 3);
        Direction face = Direction.UP;
        float[] strengths = {3.0F, 2.0F, 1.0F};
        long[] recordedAt = new long[strengths.length];
        int[] ttl = new int[1];

        s.then(() -> {
            requireReady(name, level, false);
            ttl[0] = ttl();
        });
        s.eachDynamic(() -> ttl[0] + 4, e -> {
            long now = level.getGameTime();
            if (e < strengths.length) {
                check(ContactLedger.record(level, r, face, strengths[e]), name + ": record(" + strengths[e] + ") refused");
                recordedAt[e] = now;
            }
            float expected = 0.0F;
            for (int i = 0; i < strengths.length && i <= e; i++) {
                if (recordedAt[i] + ttl[0] > now) expected = Math.max(expected, strengths[i]);
            }
            float h = ContactLedger.readHeat(level, r, face);
            check(near(h, expected), name + ": tick +" + e + " readHeat = " + h + ", expected " + expected);
        });
        s.then(() -> check(ContactLedger.readHeat(level, r, face) == 0.0F, name + ": every report should have expired"));
        s.start();
    }

    // ======================================================================================================
    // GT5: disarmed config
    // ======================================================================================================

    /**
     * GT5: with {@code entityContact.enabled = false} and a rebuild, the tracker is disarmed: no
     * members, an empty ledger, and a golem on a receiver records nothing. Restoring the config and
     * rebuilding re-arms it, re-buckets the golem and contact resumes.
     */
    @GameTest(template = "empty", batch = BATCH_DISARMED, timeoutTicks = 300)
    public static void gt5_disarmed_config(final GameTestHelper helper) {
        String name = "GT5-disarmed";
        ServerLevel level = helper.getLevel();
        Script s = new Script(helper, name);
        BlockPos receiverPos = abs(helper, 2, 0, 2);
        SnowGolem[] golem = new SnowGolem[1];
        long[] mark = new long[2];

        s.then(() -> {
            requireReady(name, level, true);
            check(TemperatureConfig.COMMON != null, name + ": the temperature config is not loaded");
            mark[0] = ThermalSources.generation();
            TemperatureConfig.COMMON.entityContactEnabled.set(false);
            ThermalSources.requestRebuild();
        });
        s.await("a rebuild that disarms the tracker", 20,
                () -> ThermalSources.generation() > mark[0] && !ThermalEntityTracker.isArmed());
        s.then(() -> {
            check(ThermalEntityTracker.memberCount(level) == 0, name + ": disarmed, but the level still has "
                    + ThermalEntityTracker.memberCount(level) + " members");
            check(ContactLedger.size(level) == 0, name + ": disarmed, but the ledger holds " + ContactLedger.size(level) + " entries");
            level.setBlock(receiverPos, ThermalTestContent.receiverState(Direction.Axis.Y, 0), Block.UPDATE_ALL);
            golem[0] = createGolem(name, level);
            addGolem(name, level, golem[0], receiverPos.getX() + 0.5, receiverPos.getY() + 1.0, receiverPos.getZ() + 0.5);
            mark[1] = TemperatureCounters.ledgerRecords;
        });
        s.idleDynamic(() -> 2 * interval() + 4);
        s.then(() -> {
            check(!ThermalEntityTracker.isMember(level, golem[0]), name + ": a golem joined while disarmed became a member");
            check(ThermalEntityTracker.memberCount(level) == 0, name + ": disarmed member count is "
                    + ThermalEntityTracker.memberCount(level));
            check(ContactLedger.size(level) == 0, name + ": disarmed ledger holds " + ContactLedger.size(level) + " entries");
            check(ThermalContacts.read(level, receiverPos, Direction.UP) == 0.0F, name + ": disarmed, yet the receiver reads a contact");
            check(TemperatureCounters.ledgerRecords == mark[1], name + ": disarmed, yet ledgerRecords moved by "
                    + (TemperatureCounters.ledgerRecords - mark[1]));
            mark[0] = ThermalSources.generation();
            TemperatureConfig.COMMON.entityContactEnabled.set(true);
            ThermalSources.requestRebuild();
        });
        s.await("a rebuild that re-arms the tracker", 20,
                () -> ThermalSources.generation() > mark[0] && ThermalEntityTracker.isArmed());
        s.then(() -> check(ThermalEntityTracker.isMember(level, golem[0]), name + ": the re-arm re-scan did not re-bucket the golem"));
        s.await("contact to resume after re-arming", 3 * interval() + 10,
                () -> live(ThermalContacts.read(level, receiverPos, Direction.UP)));
        s.onFinish(() -> {
            restoreEntityContactConfig();
            if (golem[0] != null && !golem[0].isRemoved()) golem[0].discard();
            clearBox(level, helper, 1, 0, 1, 3, 3, 3);
        });
        s.start();
    }

    /** Belt and braces for a timed-out {@link #gt5_disarmed_config}: re-enable contact and rebuild. */
    // Not annotated @AfterBatch on purpose: Forge registers batch functions of every @GameTestHolder class before the
    // namespace filter, and a sibling mod running gametests with this jar on its classpath failed at registration
    // ("AfterBatch missing element batch"). The test itself restores the config in a finally block; this stays as a helper.
    public static void afterDisarmedBatch(ServerLevel level) {
        restoreEntityContactConfig();
    }

    private static void restoreEntityContactConfig() {
        if (TemperatureConfig.COMMON != null && !TemperatureConfig.COMMON.entityContactEnabled.get()) {
            TemperatureConfig.COMMON.entityContactEnabled.set(true);
            ThermalSources.requestRebuild();
        }
    }

    // ======================================================================================================
    // GT5: probe ratio
    // ======================================================================================================

    /**
     * GT5: probes / (thermal entities x ticks) is about 1 / probeInterval (1/5 by default). Eight golems
     * on open ground, measured over 20 intervals with {@code TemperatureCounters.trackerProbes}. The
     * expectation uses the entity-ticking members found in the level (so leftovers from other batches
     * cannot skew it); the plain member count is accepted as the alternative basis.
     */
    @GameTest(template = "empty", batch = BATCH_PROBES, timeoutTicks = 300)
    public static void gt5_probe_ratio(final GameTestHelper helper) {
        String name = "GT5-probes";
        ServerLevel level = helper.getLevel();
        Script s = new Script(helper, name);
        List<SnowGolem> golems = new ArrayList<>();
        long[] mark = new long[3]; // probes at start, ticking members, members
        int[] window = new int[2]; // interval, ticks measured

        s.then(() -> {
            requireReady(name, level, true);
            check(TemperatureCounters.COUNTERS, name + ": counters are off (they should be on in NML gametest runs)");
            clearBox(level, helper, 1, 0, 1, 9, 4, 5); // never (0, 0, 0): the test's structure block
            discardEntities(level, helper, 0, 0, 0, 9, 4, 5);
            for (int i = 0; i < 4; i++) {
                for (int j = 0; j < 2; j++) {
                    BlockPos foot = abs(helper, 1 + 2 * i, 0, 1 + 2 * j);
                    SnowGolem golem = createGolem(name, level);
                    addGolem(name, level, golem, foot.getX() + 0.5, foot.getY(), foot.getZ() + 0.5);
                    golems.add(golem);
                }
            }
        });
        s.idleDynamic(() -> 2 * interval() + 5);
        s.then(() -> {
            for (SnowGolem golem : golems) {
                check(ThermalEntityTracker.isMember(level, golem), name + ": golem " + golem.getId() + " is not a member");
            }
            window[0] = interval();
            window[1] = 20 * window[0];
            mark[0] = TemperatureCounters.trackerProbes;
            mark[1] = tickingMembers(level);
            mark[2] = ThermalEntityTracker.memberCount(level);
        });
        s.idleDynamic(() -> window[1]);
        s.then(() -> {
            long probes = TemperatureCounters.trackerProbes - mark[0];
            int interval = window[0];
            int ticks = window[1];
            double expectedTicking = (double) mark[1] * ticks / interval;
            double expectedMembers = (double) mark[2] * ticks / interval;
            double ratio = mark[1] == 0 ? Double.NaN : (double) probes / ((double) mark[1] * ticks);
            LOGGER.info("[NML/temperature] {}: {} probes over {} ticks, {} ticking members ({} members), ratio {} vs 1/{}",
                    name, probes, ticks, mark[1], mark[2], ratio, interval);
            check(mark[1] >= golems.size(), name + ": only " + mark[1] + " entity-ticking members, expected at least " + golems.size());
            check(withinTolerance(probes, expectedTicking) || withinTolerance(probes, expectedMembers),
                    name + ": " + probes + " probes over " + ticks + " ticks; expected about " + expectedTicking
                            + " (ratio " + ratio + ", expected 1/" + interval + ")");
        });
        s.onFinish(() -> {
            for (SnowGolem golem : golems) {
                if (!golem.isRemoved()) golem.discard();
            }
            clearBox(level, helper, 1, 0, 1, 9, 4, 5);
        });
        s.start();
    }

    private static long tickingMembers(ServerLevel level) {
        long n = 0;
        for (Entity e : level.getAllEntities()) {
            if (!e.isRemoved() && ThermalEntityTracker.isMember(level, e) && level.isPositionEntityTicking(e.blockPosition())) n++;
        }
        return n;
    }

    private static boolean withinTolerance(long actual, double expected) {
        double tolerance = Math.max(2.0, 0.05 * expected);
        return Math.abs(actual - expected) <= tolerance;
    }

    // ======================================================================================================
    // GT5b: synthetic Leave / removal pair (errata E-7)
    // ======================================================================================================

    /**
     * GT5b (1): an {@code EntityLeaveLevelEvent} posted for a live (non-removed) member does not drop
     * it: it stays a member and is probed again (the ledger, cleared after the Leave, fills again).
     */
    @GameTest(template = "empty", batch = BATCH_GT5B, timeoutTicks = 200)
    public static void gt5b_leave_keeps_live_member(final GameTestHelper helper) {
        String name = "GT5b-leave";
        ServerLevel level = helper.getLevel();
        Script s = new Script(helper, name);
        BlockPos receiverPos = abs(helper, 2, 0, 2);
        SnowGolem[] golem = new SnowGolem[1];
        long[] mark = new long[1];

        s.then(() -> {
            requireReady(name, level, true);
            level.setBlock(receiverPos, ThermalTestContent.receiverState(Direction.Axis.Y, 0), Block.UPDATE_ALL);
            golem[0] = createGolem(name, level);
            addGolem(name, level, golem[0], receiverPos.getX() + 0.5, receiverPos.getY() + 1.0, receiverPos.getZ() + 0.5);
        });
        s.await("the golem to be a member in contact", 4 * interval() + 20,
                () -> ThermalEntityTracker.isMember(level, golem[0]) && live(ThermalContacts.read(level, receiverPos, Direction.UP)));
        s.then(() -> {
            MinecraftForge.EVENT_BUS.post(new EntityLeaveLevelEvent(golem[0], level));
            check(!golem[0].isRemoved(), name + ": the golem must still be live");
            check(ThermalEntityTracker.isMember(level, golem[0]), name + ": a Leave for a live entity removed the member (C-1)");
            ContactLedger.clearAll();
            check(ThermalContacts.read(level, receiverPos, Direction.UP) == 0.0F, name + ": clearAll left a contact");
            mark[0] = TemperatureCounters.trackerProbes;
        });
        s.await("the member to be probed again after the Leave", interval() + 3,
                () -> live(ThermalContacts.read(level, receiverPos, Direction.UP)));
        s.then(() -> {
            check(ThermalEntityTracker.isMember(level, golem[0]), name + ": the golem left the buckets after the Leave");
            if (TemperatureCounters.COUNTERS) {
                check(TemperatureCounters.trackerProbes > mark[0], name + ": trackerProbes did not move after the Leave");
            }
        });
        s.onFinish(() -> {
            if (golem[0] != null && !golem[0].isRemoved()) golem[0].discard();
            clearBox(level, helper, 1, 0, 1, 3, 3, 3);
        });
        s.start();
    }

    /**
     * GT5b (2): a member removed with {@code UNLOADED_TO_CHUNK} and no Leave (the hidden-then-unloaded
     * path) is dropped by the next probe-loop pass. The golem is a never-added entity joined through
     * {@code ThermalEntityTracker.onEntityJoin}: its level callback is the null callback, so
     * {@code setRemoved} posts no Leave, and nothing ghost-like stays in the level.
     */
    @GameTest(template = "empty", batch = BATCH_GT5B, timeoutTicks = 200)
    public static void gt5b_removed_without_leave_dropped(final GameTestHelper helper) {
        String name = "GT5b-unloaded";
        ServerLevel level = helper.getLevel();
        Script s = new Script(helper, name);
        SnowGolem[] golem = new SnowGolem[1];

        s.then(() -> {
            requireReady(name, level, true);
            BlockPos foot = abs(helper, 2, 0, 2);
            golem[0] = createGolem(name, level);
            golem[0].moveTo(foot.getX() + 0.5, foot.getY(), foot.getZ() + 0.5, 0.0F, 0.0F);
            ThermalEntityTracker.onEntityJoin(golem[0], level);
            check(ThermalEntityTracker.isMember(level, golem[0]),
                    name + ": onEntityJoin did not add an armed thermal entity (does the join require an in-level entity?)");
            golem[0].setRemoved(Entity.RemovalReason.UNLOADED_TO_CHUNK);
            check(golem[0].isRemoved(), name + ": setRemoved did not mark the golem removed");
            check(ThermalEntityTracker.isMember(level, golem[0]), name + ": no Leave was posted, so the member must still be there");
        });
        s.await("the probe loop to drop the removed member", interval() + 3,
                () -> !ThermalEntityTracker.isMember(level, golem[0]));
        s.start();
    }

    // ======================================================================================================
    // GT6: 4096 receivers asleep
    // ======================================================================================================

    /**
     * GT6: a 16 x 16 x 16 block of rest-state receivers (axis Y) settles, and 200 ticks later none of
     * the 4096 has a scheduled tick ({@code hasScheduledTick(pos, receiverBlock())}).
     */
    @GameTest(template = "empty", batch = BATCH_GT6, timeoutTicks = 300)
    public static void gt6_receivers_asleep(final GameTestHelper helper) {
        String name = "GT6";
        ServerLevel level = helper.getLevel();
        Script s = new Script(helper, name);
        int size = 16;
        BlockPos min = abs(helper, 1, 2, 1);
        BlockPos max = abs(helper, size, size + 1, size);

        s.then(() -> {
            requireReady(name, level, false);
            discardEntities(level, helper, -2, 0, -2, size + 3, size + 4, size + 3);
            clearAbsolute(level, min.offset(-1, -1, -1), max.offset(1, 1, 1));
            BlockState rest = ThermalTestContent.receiverState(Direction.Axis.Y, 0);
            for (BlockPos pos : BlockPos.betweenClosed(min, max)) {
                level.setBlock(pos, rest, Block.UPDATE_ALL);
            }
        });
        s.idle(10);
        s.then(() -> {
            int wrong = 0;
            for (BlockPos pos : BlockPos.betweenClosed(min, max)) {
                if (levelAt(level, pos) != 0) wrong++;
            }
            check(wrong == 0, name + ": " + wrong + " receivers are not at rest after settling");
        });
        s.idle(200);
        s.then(() -> {
            Block block = ThermalTestContent.receiverBlock();
            int scheduled = 0;
            int count = 0;
            for (BlockPos pos : BlockPos.betweenClosed(min, max)) {
                count++;
                if (level.getBlockTicks().hasScheduledTick(pos, block)) scheduled++;
            }
            check(count == size * size * size, name + ": visited " + count + " cells");
            check(scheduled == 0, name + ": " + scheduled + " of " + count + " receivers still have a scheduled tick 200 ticks after settling");
        });
        s.onFinish(() -> clearAbsolute(level, min.offset(-1, -1, -1), max.offset(1, 1, 1)));
        s.start();
    }

    // ======================================================================================================
    // GT13: chain decay
    // ======================================================================================================

    /**
     * GT13: a 4-high axis-Y column over contained lava settles at the levels the chain-decay model
     * predicts from the lava's face source (each hop strictly lower); removing the lava returns every
     * block to rest, and then no receiver has a scheduled tick.
     */
    @GameTest(template = "empty", batch = BATCH_CONTACT, timeoutTicks = 300)
    public static void gt13_chain_decay(final GameTestHelper helper) {
        String name = "GT13";
        ServerLevel level = helper.getLevel();
        Script s = new Script(helper, name);
        BlockPos lava = abs(helper, 2, 0, 2);
        BlockPos[] column = {lava.above(), lava.above(2), lava.above(3), lava.above(4)};
        int[] expected = new int[column.length];

        s.then(() -> {
            requireReady(name, level, false);
            for (Direction side : Direction.Plane.HORIZONTAL) {
                level.setBlock(lava.relative(side), Blocks.STONE.defaultBlockState(), Block.UPDATE_ALL);
            }
            for (BlockPos pos : column) {
                level.setBlock(pos, ThermalTestContent.receiverState(Direction.Axis.Y, 0), Block.UPDATE_ALL);
            }
            level.setBlock(lava, Blocks.LAVA.defaultBlockState(), Block.UPDATE_ALL);
            ThermalSource source = NmlTemperature.faceSource(level, column[0], Direction.DOWN);
            check(source != null, name + ": lava below the column has no face source (L3 lava.json / L4 faceSource)");
            int previous = ThermalTestReceiverBlock.targetLevel(source.strength());
            check(previous > 0, name + ": lava strength " + source.strength() + " does not heat the bottom receiver (hold "
                    + ThermalTestReceiverBlock.holdThreshold(1) + ")");
            expected[0] = previous;
            for (int i = 1; i < column.length; i++) {
                previous = ThermalTestReceiverBlock.targetLevel(ThermalTestReceiverBlock.emission(previous));
                expected[i] = previous;
            }
            for (int i = 1; i < column.length; i++) {
                check(expected[i] == 0 || expected[i] < expected[i - 1], name + ": the model does not decay hop by hop");
            }
        });
        s.await("the column to settle at the chain-decay levels", 120, () -> columnMatches(level, column, expected));
        s.then(() -> {
            LOGGER.info("[NML/temperature] {}: column settled at {}", name, describeColumn(level, column));
            level.setBlock(lava, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        });
        s.await("every block to return to rest after the lava is removed", 120,
                () -> columnMatches(level, column, new int[column.length]));
        s.await("the scheduled ticks to drain", 20, () -> !anyTick(level, column));
        s.idle(20);
        s.then(() -> {
            check(columnMatches(level, column, new int[column.length]), name + ": the column left rest again: " + describeColumn(level, column));
            check(!anyTick(level, column), name + ": a receiver re-scheduled a tick at rest");
        });
        s.onFinish(() -> {
            level.setBlock(lava, Blocks.AIR.defaultBlockState(), SILENT);
            clearBox(level, helper, 1, 0, 1, 3, 5, 3);
        });
        s.start();
    }

    private static boolean columnMatches(ServerLevel level, BlockPos[] column, int[] expected) {
        for (int i = 0; i < column.length; i++) {
            if (levelAt(level, column[i]) != expected[i]) return false;
        }
        return true;
    }

    private static boolean anyTick(ServerLevel level, BlockPos[] column) {
        for (BlockPos pos : column) {
            if (hasTick(level, pos)) return true;
        }
        return false;
    }

    private static String describeColumn(ServerLevel level, BlockPos[] column) {
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < column.length; i++) {
            if (i > 0) b.append(", ");
            b.append(levelAt(level, column[i]));
        }
        return b.append(']').toString();
    }

    // ======================================================================================================
    // GT16: ledger cap
    // ======================================================================================================

    /**
     * GT16: with the ledger cap overridden to 16 (S1-M2), 20 contacted receivers give 16 entries; the
     * last 4 records are refused and read 0, and those receivers stay at rest while the 16 recorded
     * ones step up. The override is restored in a {@code finally}. G3 greps for the one cap WARN.
     */
    @GameTest(template = "empty", batch = BATCH_GT16, timeoutTicks = 200)
    public static void gt16_ledger_cap(final GameTestHelper helper) {
        String name = "GT16";
        ServerLevel level = helper.getLevel();
        Script s = new Script(helper, name);
        int cap = 16;
        int total = 20;
        float strength = 2.5F;
        BlockPos[] receivers = new BlockPos[total];
        for (int i = 0; i < total; i++) {
            receivers[i] = abs(helper, 1 + i % 5, 2, 1 + i / 5);
        }

        s.then(() -> {
            requireReady(name, level, false);
            clearBox(level, helper, 0, 1, 0, 6, 3, 5);
            BlockState rest = ThermalTestContent.receiverState(Direction.Axis.Y, 0);
            for (BlockPos pos : receivers) {
                level.setBlock(pos, rest, Block.UPDATE_ALL);
            }
        });
        s.idle(5);
        s.then(() -> {
            boolean[] accepted = new boolean[total];
            int size;
            ContactLedger.clearAll();
            ContactLedger.overrideMaxEntriesForTest(cap);
            try {
                for (int i = 0; i < total; i++) {
                    accepted[i] = ContactLedger.record(level, receivers[i], Direction.UP, strength);
                }
                size = ContactLedger.size(level);
            } finally {
                ContactLedger.overrideMaxEntriesForTest(0);
            }
            check(size == cap, name + ": ledger size " + size + ", expected " + cap);
            // the cap WARN is warn-once: if the ledger logged it, this probe answers false and logs nothing
            check(!TemperatureGate.warnOnce(ContactLedger.CAP_WARN_KEY,
                            "GT16 probe: the ledger reached its cap without logging the cap WARN"),
                    name + ": no ledger-cap WARN was logged when the cap dropped a position");
            for (int i = 0; i < total; i++) {
                float v = ThermalContacts.read(level, receivers[i], Direction.UP);
                if (i < cap) {
                    check(accepted[i], name + ": record " + i + " was refused below the cap");
                    check(near(v, strength), name + ": receiver " + i + " reads " + v + ", expected " + strength);
                } else {
                    check(!accepted[i], name + ": record " + i + " was accepted above the cap");
                    check(v == 0.0F, name + ": dropped receiver " + i + " reads " + v + ", expected 0 (no contact)");
                }
            }
            Block block = ThermalTestContent.receiverBlock();
            for (BlockPos pos : receivers) {
                level.scheduleTick(pos, block, 1);
            }
        });
        s.idle(3);
        s.then(() -> {
            for (int i = 0; i < total; i++) {
                int n = levelAt(level, receivers[i]);
                if (i < cap) {
                    check(n >= 1, name + ": recorded receiver " + i + " did not step up (level " + n + ")");
                } else {
                    check(n == 0, name + ": dropped receiver " + i + " left rest (level " + n + "); it should behave as no contact");
                }
            }
        });
        s.onFinish(() -> {
            ContactLedger.overrideMaxEntriesForTest(0);
            ContactLedger.clearAll();
            clearBox(level, helper, 0, 1, 0, 6, 3, 5);
        });
        s.start();
    }

    // ======================================================================================================
    // helpers
    // ======================================================================================================

    private static void requireReady(String name, ServerLevel level, boolean needArmed) {
        check(ThermalTestContent.isRegistered(), name
                + ": precondition: ThermalTestContent is not registered (lane L7b body missing, or NML gametests not enabled)");
        check(NmlTemperature.isAvailable(level, TemperatureChannel.LOCAL), name
                + ": precondition: the temperature layer is unavailable (no published snapshot, or temperature.enabled=false)");
        if (needArmed) {
            check(ThermalEntityTracker.isArmed(), name
                    + ": precondition: the contact tracker is not armed (entityContact.enabled, entity sources, receiver block)");
        }
    }

    private static float entityStrength(String name, ServerLevel level, EntityType<?> type) {
        ThermalSource source = ThermalSources.forEntity(level, type);
        check(source != null, name + ": precondition: " + EntityType.getKey(type) + " has no entity source (L3 entities JSON)");
        return source.strength();
    }

    private static SnowGolem createGolem(String name, ServerLevel level) {
        SnowGolem golem = EntityType.SNOW_GOLEM.create(level);
        check(golem != null, name + ": could not create a snow golem");
        golem.setPersistenceRequired();
        golem.removeFreeWill();
        // GameTestServer reuses run/world, where earlier runs' fillbiome (GT7/GT8) can leave a desert
        // patch over the test grid; a melting golem dies mid-window and skews the probe count.
        golem.setInvulnerable(true);
        return golem;
    }

    private static void addGolem(String name, ServerLevel level, SnowGolem golem, double x, double y, double z) {
        golem.moveTo(x, y, z, 0.0F, 0.0F);
        golem.setDeltaMovement(Vec3.ZERO);
        check(level.addFreshEntity(golem), name + ": the snow golem was not added to the level");
    }

    private static BlockPos abs(GameTestHelper helper, int x, int y, int z) {
        return helper.absolutePos(new BlockPos(x, y, z));
    }

    private static int interval() {
        return Math.max(1, ThermalEntityTracker.probeInterval());
    }

    private static int ttl() {
        return Math.max(1, ThermalContacts.ttlTicks());
    }

    private static boolean live(float contact) {
        return contact != 0.0F && !Float.isNaN(contact);
    }

    private static boolean near(float a, float b) {
        return Math.abs(a - b) <= EPS;
    }

    private static boolean hasTick(ServerLevel level, BlockPos pos) {
        return level.getBlockTicks().hasScheduledTick(pos, ThermalTestContent.receiverBlock());
    }

    /** The receiver LEVEL at {@code pos}, or -1 when the block there is not the receiver. */
    private static int levelAt(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        return state.is(ThermalTestContent.receiverBlock()) ? state.getValue(ThermalTestContent.LEVEL) : -1;
    }

    /** Silently sets a relative box (inclusive) to air and clears its block ticks. */
    private static void clearBox(ServerLevel level, GameTestHelper helper, int x0, int y0, int z0, int x1, int y1, int z1) {
        clearAbsolute(level, abs(helper, x0, y0, z0), abs(helper, x1, y1, z1));
    }

    private static void clearAbsolute(ServerLevel level, BlockPos a, BlockPos b) {
        BlockState air = Blocks.AIR.defaultBlockState();
        for (BlockPos pos : BlockPos.betweenClosed(a, b)) {
            level.setBlock(pos, air, SILENT);
        }
        level.getBlockTicks().clearArea(BoundingBox.fromCorners(a, b));
    }

    /** Discards every non-player entity in a relative box (inclusive), so leftovers cannot touch the test. */
    private static void discardEntities(ServerLevel level, GameTestHelper helper, int x0, int y0, int z0, int x1, int y1, int z1) {
        BlockPos a = abs(helper, x0, y0, z0);
        BlockPos b = abs(helper, x1, y1, z1);
        AABB box = new AABB(a, b).expandTowards(1.0, 1.0, 1.0);
        for (Entity entity : level.getEntitiesOfClass(Entity.class, box, candidate -> !(candidate instanceof Player))) {
            entity.discard();
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new GameTestAssertException(message);
    }

    // ======================================================================================================
    // per-tick step driver
    // ======================================================================================================

    /**
     * A tiny ordered step runner, ticked once per test tick through {@code helper.onEachTick} (one
     * runnable per tick, so the order inside a tick is the step order). A step either completes (the
     * next step starts in the same tick) or waits. Any throwable runs the cleanups and fails the test
     * with a {@link GameTestAssertException}; the last step's completion runs the cleanups and
     * succeeds. Awaits fail before the gametest timeout so cleanups always run.
     */
    private static final class Script {

        private interface Step {
            /** @param elapsed ticks since this step became current (0 on its first tick) */
            boolean run(int elapsed);
        }

        private final GameTestHelper helper;
        private final String name;
        private final List<Step> steps = new ArrayList<>();
        private final List<Runnable> cleanups = new ArrayList<>();
        private int index;
        private long stepStart = -1L;
        private boolean finished;

        Script(GameTestHelper helper, String name) {
            this.helper = helper;
            this.name = name;
        }

        /** One action, run once. */
        Script then(Runnable action) {
            steps.add(elapsed -> {
                action.run();
                return true;
            });
            return this;
        }

        /** Waits {@code ticks} ticks. */
        Script idle(int ticks) {
            return idleDynamic(() -> ticks);
        }

        /** Waits a tick count computed when the step becomes current. */
        Script idleDynamic(java.util.function.IntSupplier ticks) {
            int[] resolved = {-1};
            steps.add(elapsed -> {
                if (resolved[0] < 0) resolved[0] = ticks.getAsInt();
                return elapsed >= resolved[0];
            });
            return this;
        }

        /** Runs {@code action(e)} on each of {@code ticks} consecutive ticks, {@code e} = 0 .. ticks - 1. */
        Script eachDynamic(java.util.function.IntSupplier ticks, IntConsumer action) {
            int[] resolved = {-1};
            steps.add(elapsed -> {
                if (resolved[0] < 0) resolved[0] = Math.max(1, ticks.getAsInt());
                action.accept(elapsed);
                return elapsed >= resolved[0] - 1;
            });
            return this;
        }

        /** Waits until {@code condition}; fails after {@code maxTicks} ticks. */
        Script await(String what, int maxTicks, BooleanSupplier condition) {
            steps.add(elapsed -> {
                if (condition.getAsBoolean()) return true;
                if (elapsed >= maxTicks) {
                    throw new GameTestAssertException(name + ": timed out after " + maxTicks + " ticks waiting for " + what);
                }
                return false;
            });
            return this;
        }

        /** Registers a cleanup, run once on success and on failure. */
        Script onFinish(Runnable cleanup) {
            cleanups.add(cleanup);
            return this;
        }

        void start() {
            helper.onEachTick(this::tick);
        }

        private void tick() {
            if (finished) return;
            try {
                long now = helper.getTick();
                while (index < steps.size()) {
                    if (stepStart < 0L) stepStart = now;
                    if (!steps.get(index).run((int) (now - stepStart))) return;
                    index++;
                    stepStart = -1L;
                }
                finished = true;
                runCleanups();
                helper.succeed();
            } catch (Throwable t) {
                finished = true;
                runCleanups();
                if (t instanceof GameTestAssertException assertion) throw assertion;
                GameTestAssertException wrapped = new GameTestAssertException(name + ": unexpected " + t);
                wrapped.initCause(t);
                throw wrapped;
            }
        }

        private void runCleanups() {
            for (Runnable cleanup : cleanups) {
                try {
                    cleanup.run();
                } catch (Throwable t) {
                    LOGGER.warn("[NML/temperature] {}: cleanup failed", name, t);
                }
            }
            cleanups.clear();
        }
    }
}
