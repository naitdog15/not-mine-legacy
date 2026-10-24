package com.temog.notminelegacy.environment.temperature.gametest;

import com.temog.notminelegacy.NotMineLegacy;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerStartingEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Not API. Supplies the one structure template every NML temperature gametest shares,
 * {@code notminelegacy:empty}: a 1x1x1 cube with no block entries, built in memory so no binary
 * {@code .nbt} ships.
 *
 * <p>Vanilla's {@code StructureUtils.spawnStructure} throws when a test's template cannot be found,
 * and {@code StructureTemplateManager.get} only reads the generated folder, the IDE-only
 * {@code gameteststructures} folder and {@code data/<ns>/structures/}. {@code getOrCreate} caches an
 * empty template under the id instead and {@code StructureTemplate.load} fills it from a hand-built
 * tag. The gametest batch only starts on the server's first tick, after this runs.
 *
 * <p>Inert unless gametests are enabled for the {@code notminelegacy} namespace
 * ({@link ThermalTestContent#enabled()}), so production and sibling-repo dev runs never touch the
 * template manager. Wired by {@code @Mod.EventBusSubscriber}; no edit to {@code NotMineLegacy}.
 *
 * <p>Fallback if this ever fails ({@code Failed to load structure}): save a 1x1x1 air template as
 * {@code data/notminelegacy/structures/empty.nbt} in a dev client; this handler then overwrites the
 * loaded copy with the same empty template, which is harmless.
 */
@Mod.EventBusSubscriber(modid = NotMineLegacy.MODID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class NmlGameTestTemplates {

    /** {@code notminelegacy:empty}: what {@code @GameTest(template = "empty")} resolves to here. */
    public static final ResourceLocation EMPTY = new ResourceLocation(NotMineLegacy.MODID, "empty");

    private NmlGameTestTemplates() {}

    @SubscribeEvent
    public static void onServerStarting(final ServerStartingEvent event) {
        if (!ThermalTestContent.enabled()) {
            return;
        }
        install(event.getServer());
    }

    /**
     * A {@code /reload} (GT4 runs two) ends in {@code StructureTemplateManager.onResourceManagerReload},
     * which clears every cached template, including this in-memory one; the next batch would then fail
     * with "Could not find structure file". Re-install at tick START, before the gametest ticker runs.
     * After a reload the first {@code get} caches an empty optional once; {@code getOrCreate} replaces it.
     */
    @SubscribeEvent
    public static void onServerTick(final TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.START || !ThermalTestContent.enabled()) {
            return;
        }
        MinecraftServer server = event.getServer();
        if (server != null && server.getStructureManager().get(EMPTY).isEmpty()) {
            install(server);
        }
    }

    /**
     * (Re)installs {@code notminelegacy:empty}. A test that calls {@code reloadResources} on the server
     * thread must call this before it completes: the reload blocks within the test's own tick, and the
     * next batch spawns its structures in that same tick, before {@link #onServerTick} could run.
     */
    public static void install(MinecraftServer server) {
        CompoundTag tag = new CompoundTag();

        ListTag size = new ListTag();
        for (int i = 0; i < 3; i++) {
            size.add(IntTag.valueOf(1));
        }
        tag.put("size", size);

        // No block entries: the single palette entry is never referenced, and an unlisted
        // position places nothing, which is what an "empty" template should do.
        tag.put("blocks", new ListTag());
        tag.put("entities", new ListTag());

        ListTag palette = new ListTag();
        CompoundTag air = new CompoundTag();
        air.putString("Name", "minecraft:air");
        palette.add(air);
        tag.put("palette", palette);

        NbtUtils.addCurrentDataVersion(tag);

        server.getStructureManager().getOrCreate(EMPTY)
            .load(BuiltInRegistries.BLOCK.asLookup(), tag);
    }
}
