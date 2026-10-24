package com.temog.notminelegacy.environment.temperature.internal;

import com.temog.notminelegacy.environment.temperature.ThermalSource;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;

import java.util.List;
import java.util.Map;

/**
 * Not API. The immutable output of one {@link ThermalReloadListener#apply} pass: parsed ids, tag
 * ids, property maps and validated sources, with nothing bound to a registry, tag or level. The
 * build ({@link ThermalTableBuilder}) resolves it on the server thread.
 *
 * <p>Owner: lane L3 (the ambient element types belong to L2's {@link ClimateTables}).
 *
 * @param blocks     parsed {@code sources/blocks/*.json} entries
 * @param fluids     parsed {@code sources/fluids/*.json} entries
 * @param entities   parsed {@code sources/entities/*.json} entries
 * @param dimensions parsed {@code ambient/dimensions/*.json}, keyed by the dimension the file id names
 * @param biomes     parsed {@code ambient/biomes/*.json}
 */
public record ThermalParseResult(List<SourceEntry> blocks,
                                 List<SourceEntry> fluids,
                                 List<SourceEntry> entities,
                                 Map<ResourceKey<Level>, ClimateTables.DimensionClimate> dimensions,
                                 List<ClimateTables.ParsedBiome> biomes) {

    /** Nothing parsed (before the first reload, or for tests). */
    public static final ThermalParseResult EMPTY = new ThermalParseResult(List.of(), List.of(), List.of(), Map.of(), List.of());

    /**
     * One source JSON file.
     *
     * @param fileId     the file id (namespace + path under {@code sources/<kind>/}); sort key for ties
     * @param ids        plain target ids (unknown ids are skipped at build with one DEBUG line)
     * @param tags       {@code #tag} target ids, bound at build against the matching registry
     * @param properties block-state property filter (blocks only; empty = every state)
     * @param source     the validated source; its {@code id()} is {@code fileId}. Strength 0 is an
     *                   explicit "no source" entry ({@link #removes()})
     * @param priority   higher wins within the JSON tier
     */
    public record SourceEntry(ResourceLocation fileId,
                              List<ResourceLocation> ids,
                              List<ResourceLocation> tags,
                              Map<String, String> properties,
                              ThermalSource source,
                              int priority) {

        /** {@code "strength": 0}: blocks lower tiers for every covered variant, then is dropped at freeze. */
        public boolean removes() {
            return source.strength() == 0.0F;
        }
    }
}
