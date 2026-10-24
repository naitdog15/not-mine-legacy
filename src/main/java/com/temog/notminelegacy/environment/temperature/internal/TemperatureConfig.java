package com.temog.notminelegacy.environment.temperature.internal;

import com.temog.notminelegacy.NotMineLegacy;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.config.ModConfig;
import org.apache.commons.lang3.tuple.Pair;

/**
 * Not API. COMMON config for the NML temperature layer, in its own file.
 *
 * <p>TOML path (in notminelegacy-temperature.toml):
 * <pre>
 *   [temperature]
 *     enabled         = true                    # master kill switch
 *     ambientProvider = "notminelegacy:native"  # one registered provider id
 *     [temperature.entityContact]
 *       enabled             = true
 *       probeInterval       = 5       # 1-40; contact TTL = 2 * interval + 1
 *       ledgerSweepInterval = 20      # 5-200
 *       ledgerMaxEntries    = 65536   # 256-1048576, per level
 *     [temperature.debug]
 *       commandPermission   = 2       # 0-4; rebuild always needs max(3, this)
 * </pre>
 *
 * <p>Every value is read at build or server start, never per query. The dev switches
 * {@code notminelegacy.temperature.counters} and {@code notminelegacy.temperature.assertEmitters}
 * are JVM system properties, not config ({@link TemperatureCounters}, {@link TemperatureGate}).
 */
public final class TemperatureConfig {

    public static final String FILE_NAME = "notminelegacy-temperature.toml";
    public static final ResourceLocation NATIVE_PROVIDER_ID = new ResourceLocation(NotMineLegacy.MODID, "native");

    private static Pair<Common, ForgeConfigSpec> PAIR;
    public static ForgeConfigSpec SPEC;
    public static Common COMMON;

    private TemperatureConfig() {}

    @SuppressWarnings("removal")
    public static void register() {
        if (SPEC == null) {
            PAIR = new ForgeConfigSpec.Builder().configure(Common::new);
            SPEC = PAIR.getRight();
            COMMON = PAIR.getLeft();
        }
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, SPEC, FILE_NAME);
    }

    public static class Common {

        public final ForgeConfigSpec.BooleanValue enabled;
        public final ForgeConfigSpec.ConfigValue<String> ambientProvider;
        public final ForgeConfigSpec.BooleanValue entityContactEnabled;
        public final ForgeConfigSpec.IntValue probeInterval;
        public final ForgeConfigSpec.IntValue ledgerSweepInterval;
        public final ForgeConfigSpec.IntValue ledgerMaxEntries;
        public final ForgeConfigSpec.IntValue commandPermission;

        public Common(ForgeConfigSpec.Builder builder) {
            builder.comment("NML universal temperature (biome base, ambient, local block/fluid field, entity contact)")
                   .push("temperature");

            enabled = builder
                    .comment("Master kill switch. When false, biomeBase keeps working; ambient, local and effective",
                             "answer unavailable (NaN), the contact tracker is disarmed and consumers freeze in place.")
                    .define("enabled", true);

            ambientProvider = builder
                    .comment("Id of the ambient temperature provider. Resolved at server start;",
                             "an unknown id logs one INFO line and selects notminelegacy:native.")
                    .define("ambientProvider", NATIVE_PROVIDER_ID.toString());

            builder.push("entityContact");

            entityContactEnabled = builder
                    .comment("Arms the thermal entity tracker (also needs entity sources and a receiver block).")
                    .define("enabled", true);

            probeInterval = builder
                    .comment("Ticks between probes of one thermal entity (phase bucket count).",
                             "Contact TTL is derived as 2 * interval + 1 and is not configurable.")
                    .defineInRange("probeInterval", 5, 1, 40);

            ledgerSweepInterval = builder
                    .comment("Ticks between sweeps of expired contact-ledger entries.")
                    .defineInRange("ledgerSweepInterval", 20, 5, 200);

            ledgerMaxEntries = builder
                    .comment("Hard cap on contact-ledger entries per level. At the cap, new positions are dropped",
                             "(read as 'no contact') and one WARN is logged per session.")
                    .defineInRange("ledgerMaxEntries", 65536, 256, 1048576);

            builder.pop(); // entityContact
            builder.push("debug");

            commandPermission = builder
                    .comment("Permission level for the read-only /notminelegacy temperature subcommands.",
                             "'rebuild' always needs max(3, this).")
                    .defineInRange("commandPermission", 2, 0, 4);

            builder.pop(); // debug
            builder.pop(); // temperature
        }
    }

    // Accessors fall back to the defaults if the spec is not loaded yet (same idiom as VillageKeyConfig).

    public static boolean isEnabled() {
        return COMMON == null || COMMON.enabled.get();
    }

    /** The configured provider id; a malformed string answers {@link #NATIVE_PROVIDER_ID}. */
    public static ResourceLocation ambientProviderId() {
        if (COMMON == null) return NATIVE_PROVIDER_ID;
        ResourceLocation id = ResourceLocation.tryParse(COMMON.ambientProvider.get());
        return id != null ? id : NATIVE_PROVIDER_ID;
    }

    public static boolean isEntityContactEnabled() {
        return COMMON == null || COMMON.entityContactEnabled.get();
    }

    public static int probeInterval() {
        return COMMON == null ? 5 : COMMON.probeInterval.get();
    }

    /** {@code 2 * probeInterval() + 1}. */
    public static int contactTtlTicks() {
        return 2 * probeInterval() + 1;
    }

    public static int ledgerSweepInterval() {
        return COMMON == null ? 20 : COMMON.ledgerSweepInterval.get();
    }

    public static int ledgerMaxEntries() {
        return COMMON == null ? 65536 : COMMON.ledgerMaxEntries.get();
    }

    public static int commandPermission() {
        return COMMON == null ? 2 : COMMON.commandPermission.get();
    }

    /** {@code max(3, commandPermission())}. */
    public static int rebuildPermission() {
        return Math.max(3, commandPermission());
    }
}
