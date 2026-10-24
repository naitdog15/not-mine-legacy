package com.temog.notminelegacy.environment.temperature;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;

import java.util.function.Predicate;

/**
 * The one code path for registering thermal sources. Register with
 * {@code ThermalSources.registerContributor(c)} from mod construction until the first table
 * build; a duplicate id, or a later call, WARNs once and is ignored.
 *
 * <p>Order is deterministic: highest {@link #priority()} first, then ascending {@link #id()}.
 * Registration order is never used. Datapack JSON always beats contributors, and the internal
 * FluidType fallback (priority {@link Integer#MIN_VALUE}) runs last.
 *
 * <p>{@code RegistryObject}s resolve naturally, because {@link #contribute} runs at build.
 */
public interface ThermalSourceContributor {

    ResourceLocation id();

    default int priority() {
        return 0;
    }

    /** Called once per build, on the SERVER THREAD, never per query. */
    void contribute(Builder b);

    /**
     * Build-time sink. Each add only fills states still empty and returns false if it was
     * skipped (everything it covers already had an entry from a higher tier).
     */
    interface Builder {

        /** Every state of {@code block}. */
        boolean block(Block block, ThermalSource s);

        /** The states of {@code block} that {@code match} accepts (evaluated once per state at build). */
        boolean blockStates(Block block, Predicate<BlockState> match, ThermalSource s);

        /** Every state of every block in the tag; the tag is bound here, at build. */
        boolean blockTag(TagKey<Block> tag, ThermalSource s);

        /** Expands to every registered fluid sharing {@code fluid}'s {@code FluidType}, like JSON. */
        boolean fluid(Fluid fluid, ThermalSource s);

        boolean entity(EntityType<?> type, ThermalSource s);

        /** Whether {@code state} already has an entry from this or an earlier tier. */
        boolean hasEntry(BlockState state);
    }
}
