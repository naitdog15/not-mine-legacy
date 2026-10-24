package com.temog.notminelegacy.environment.temperature.internal;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Not API. The ambient climate tables of one build (v2.1 section 3.3): per-dimension climate keyed
 * by {@code ResourceKey<Level>} (equality map) and per-biome climate keyed by {@link Biome}
 * instance (identity map, resolved from {@code server.registryAccess().registryOrThrow(BIOME)};
 * {@code ForgeRegistries.BIOMES} is not the per-world registry and is never used).
 *
 * <p>Data paths:
 * <ul>
 *   <li>{@code data/<ns>/notminelegacy/thermal/ambient/dimensions/<dim>.json}: {@code offset},
 *       {@code altitude{start,lapse_per_block}}, {@code diurnal_amplitude},
 *       {@code weather{rain,snow,thunder}}, {@code underground{temperature,start,span}}. The file id
 *       names the dimension.</li>
 *   <li>{@code .../ambient/biomes/<biome>.json}: {@code offset}, {@code diurnal_scale}; the file id
 *       names the biome, and an optional {@code "biomes": ["#tag", "id"]} list widens it.</li>
 * </ul>
 * Every number must be finite, {@code underground.span > 0} and {@code lapse_per_block >= 0}. An
 * invalid file gets one WARN and is skipped, and the shipped default stays in effect.
 *
 * <p>An unknown dimension (no JSON) gets {@link DimensionClimate#NEUTRAL}: ambient is then exactly
 * the biome's modified climate temperature plus the biome offset.
 *
 * <p>Owner: lane L2. Parsing ({@link #parseDimension}, {@link #parseBiome}) runs on the reload
 * executor from {@link ThermalReloadListener}; {@link #resolve} runs in the server-thread build.
 */
public final class ClimateTables {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** No dimension or biome entries: every lookup answers its neutral default. */
    public static final ClimateTables EMPTY = new ClimateTables(Map.of(), new Reference2ObjectOpenHashMap<>());

    private final Map<ResourceKey<Level>, DimensionClimate> dimensions;
    private final Reference2ObjectOpenHashMap<Biome, BiomeClimate> biomes;

    /** Takes ownership of both maps. */
    public ClimateTables(Map<ResourceKey<Level>, DimensionClimate> dimensions,
                         Reference2ObjectOpenHashMap<Biome, BiomeClimate> biomes) {
        this.dimensions = Objects.requireNonNull(dimensions, "dimensions");
        this.biomes = Objects.requireNonNull(biomes, "biomes");
    }

    /** The climate of a dimension; {@link DimensionClimate#NEUTRAL} when it has no entry. Never null. */
    public DimensionClimate dimension(ResourceKey<Level> dimension) {
        return dimensions.getOrDefault(dimension, DimensionClimate.NEUTRAL);
    }

    /** The climate of a biome; {@link BiomeClimate#NEUTRAL} when it has no entry. Never null. One identity probe. */
    public BiomeClimate biome(Biome biome) {
        BiomeClimate c = biomes.get(biome);
        return c != null ? c : BiomeClimate.NEUTRAL;
    }

    public int dimensionCount() {
        return dimensions.size();
    }

    public int biomeCount() {
        return biomes.size();
    }

    // ------------------------------------------------------------------ parse (reload executor) and resolve (build)

    /**
     * Parses one dimension file. Parse only: no registry access.
     *
     * <p>Absent-means-off form: an absent {@code altitude}, {@code weather} or {@code underground}
     * object switches that term off; a present object switches it on, and missing members inside it
     * take 0 (except {@code underground.temperature} and {@code underground.span}, which are required).
     * An absent {@code offset} or {@code diurnal_amplitude} is 0.
     *
     * @param dimensionId the dimension the file id names (for example {@code minecraft:overworld})
     * @return the climate, or null after one WARN when the file is invalid
     */
    @Nullable
    public static DimensionClimate parseDimension(ResourceLocation dimensionId, JsonElement json) {
        try {
            if (json == null || !json.isJsonObject()) {
                return rejectDimension(dimensionId, "not a JSON object");
            }
            JsonObject o = json.getAsJsonObject();
            float offset = num(o, "offset", 0.0F);
            float diurnal = num(o, "diurnal_amplitude", 0.0F);
            if (!Float.isFinite(offset) || !Float.isFinite(diurnal)) {
                return rejectDimension(dimensionId, "offset or diurnal_amplitude is not a finite number");
            }

            boolean altitude = false;
            float altStart = 0.0F;
            float lapse = 0.0F;
            if (o.has("altitude")) {
                JsonObject a = obj(o, "altitude");
                if (a == null) return rejectDimension(dimensionId, "altitude is not an object");
                altitude = true;
                altStart = num(a, "start", 0.0F);
                lapse = num(a, "lapse_per_block", 0.0F);
                if (!Float.isFinite(altStart) || !Float.isFinite(lapse)) {
                    return rejectDimension(dimensionId, "altitude values are not finite numbers");
                }
                if (lapse < 0.0F) {
                    return rejectDimension(dimensionId, "altitude.lapse_per_block is negative");
                }
            }

            boolean weather = false;
            float rain = 0.0F;
            float snow = 0.0F;
            float thunder = 0.0F;
            if (o.has("weather")) {
                JsonObject w = obj(o, "weather");
                if (w == null) return rejectDimension(dimensionId, "weather is not an object");
                weather = true;
                rain = num(w, "rain", 0.0F);
                snow = num(w, "snow", 0.0F);
                thunder = num(w, "thunder", 0.0F);
                if (!Float.isFinite(rain) || !Float.isFinite(snow) || !Float.isFinite(thunder)) {
                    return rejectDimension(dimensionId, "weather values are not finite numbers");
                }
            }

            boolean underground = false;
            float ugTemp = 0.0F;
            float ugStart = 0.0F;
            float ugSpan = 1.0F;
            if (o.has("underground")) {
                JsonObject u = obj(o, "underground");
                if (u == null) return rejectDimension(dimensionId, "underground is not an object");
                if (!u.has("temperature") || !u.has("span")) {
                    return rejectDimension(dimensionId, "underground needs temperature and span");
                }
                underground = true;
                ugTemp = num(u, "temperature", 0.0F);
                ugStart = num(u, "start", 0.0F);
                ugSpan = num(u, "span", 1.0F);
                if (!Float.isFinite(ugTemp) || !Float.isFinite(ugStart) || !Float.isFinite(ugSpan)) {
                    return rejectDimension(dimensionId, "underground values are not finite numbers");
                }
                if (!(ugSpan > 0.0F)) {
                    return rejectDimension(dimensionId, "underground.span must be > 0");
                }
            }

            return new DimensionClimate(offset, altitude, altStart, lapse, diurnal,
                    weather, rain, snow, thunder, underground, ugTemp, ugStart, ugSpan);
        } catch (RuntimeException e) {
            return rejectDimension(dimensionId, e.toString());
        }
    }

    /**
     * Parses one biome file. Parse only: ids and tag ids are bound in {@link #resolve}.
     *
     * @param biomeId the biome the file id names
     * @return the parsed entry, or null after one WARN when the file is invalid
     */
    @Nullable
    public static ParsedBiome parseBiome(ResourceLocation biomeId, JsonElement json) {
        try {
            if (json == null || !json.isJsonObject()) {
                return rejectBiome(biomeId, "not a JSON object");
            }
            JsonObject o = json.getAsJsonObject();
            float offset = num(o, "offset", 0.0F);
            float scale = num(o, "diurnal_scale", 1.0F);
            if (!Float.isFinite(offset) || !Float.isFinite(scale)) {
                return rejectBiome(biomeId, "offset or diurnal_scale is not a finite number");
            }
            List<ResourceLocation> ids = new ArrayList<>();
            List<ResourceLocation> tags = new ArrayList<>();
            if (o.has("biomes")) {
                JsonElement b = o.get("biomes");
                if (!b.isJsonArray()) return rejectBiome(biomeId, "biomes is not an array");
                JsonArray arr = b.getAsJsonArray();
                for (JsonElement e : arr) {
                    if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) {
                        return rejectBiome(biomeId, "biomes entries must be strings");
                    }
                    String raw = e.getAsString();
                    boolean tag = raw.startsWith("#");
                    ResourceLocation id = ResourceLocation.tryParse(tag ? raw.substring(1) : raw);
                    if (id == null) return rejectBiome(biomeId, "bad id in biomes: " + raw);
                    (tag ? tags : ids).add(id);
                }
            }
            return new ParsedBiome(biomeId, new BiomeClimate(offset, scale), List.copyOf(ids), List.copyOf(tags));
        } catch (RuntimeException e) {
            return rejectBiome(biomeId, e.toString());
        }
    }

    /**
     * Server-thread build step: binds parsed biome ids and tags against the per-world biome registry
     * and merges the parsed dimensions over the shipped defaults.
     *
     * <p>Binding order per file: the file id's biome, then the plain ids, then the tags; later files
     * in the list win over earlier ones. The {@code "biomes"} list augments the file id (it does not
     * replace it). An id or tag that does not resolve is skipped silently (DEBUG log only), because
     * a pack may name another mod's biomes.
     */
    public static ClimateTables resolve(Map<ResourceKey<Level>, DimensionClimate> dimensions,
                                        List<ParsedBiome> biomes, RegistryAccess registryAccess) {
        Registry<Biome> registry = registryAccess.registryOrThrow(Registries.BIOME);
        Reference2ObjectOpenHashMap<Biome, BiomeClimate> map = new Reference2ObjectOpenHashMap<>();
        for (ParsedBiome p : biomes) {
            BiomeClimate climate = p.climate();
            Optional<Biome> self = registry.getOptional(p.fileId());
            if (self.isPresent()) {
                map.put(self.get(), climate);
            }
            for (ResourceLocation id : p.biomeIds()) {
                Optional<Biome> b = registry.getOptional(id);
                if (b.isPresent()) {
                    map.put(b.get(), climate);
                } else {
                    LOGGER.debug("[NML/temperature] ambient biome file {} lists unknown biome {}", p.fileId(), id);
                }
            }
            for (ResourceLocation tagId : p.biomeTags()) {
                Optional<HolderSet.Named<Biome>> tag = registry.getTag(TagKey.create(Registries.BIOME, tagId));
                if (tag.isPresent()) {
                    for (Holder<Biome> h : tag.get()) {
                        map.put(h.value(), climate);
                    }
                } else {
                    LOGGER.debug("[NML/temperature] ambient biome file {} lists unknown tag #{}", p.fileId(), tagId);
                }
            }
        }
        return new ClimateTables(new HashMap<>(dimensions), map);
    }

    // ------------------------------------------------------------------ parse helpers

    /** Member as a number: {@code def} when absent, NaN when present but not a number. */
    private static float num(JsonObject o, String key, float def) {
        JsonElement e = o.get(key);
        if (e == null) return def;
        if (!e.isJsonPrimitive()) return Float.NaN;
        JsonPrimitive p = e.getAsJsonPrimitive();
        if (!p.isNumber()) return Float.NaN;
        return p.getAsFloat();
    }

    @Nullable
    private static JsonObject obj(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
    }

    @Nullable
    private static DimensionClimate rejectDimension(ResourceLocation id, String why) {
        LOGGER.warn("[NML/temperature] ambient dimension file {} skipped: {}", id, why);
        if (TemperatureCounters.COUNTERS) TemperatureCounters.validationRejects++;
        return null;
    }

    @Nullable
    private static ParsedBiome rejectBiome(ResourceLocation id, String why) {
        LOGGER.warn("[NML/temperature] ambient biome file {} skipped: {}", id, why);
        if (TemperatureCounters.COUNTERS) TemperatureCounters.validationRejects++;
        return null;
    }

    // ------------------------------------------------------------------ records

    /**
     * One dimension's climate model parameters (v2.1 section 3.3).
     *
     * @param offset                 added to the biome climate temperature
     * @param altitude               whether the altitude lapse applies
     * @param altitudeStart          y above which the lapse starts (placeholder overworld 80)
     * @param lapsePerBlock          TU lost per block above {@code altitudeStart} ({@code >= 0}; placeholder 0.00125)
     * @param diurnalAmplitude       peak day/night swing (placeholder 0.10); skipped in fixed-time dimensions
     * @param weather                whether the weather term applies
     * @param rain                   rain offset (placeholder -0.15), scaled by {@code getRainLevel}
     * @param snow                   snow offset (placeholder -0.25), when {@code coldEnoughToSnow}
     * @param thunder                extra thunder offset (placeholder -0.05)
     * @param underground            whether the underground blend applies
     * @param undergroundTemperature the blend target (placeholder overworld 0.6)
     * @param undergroundStart       solid-roof depth where the blend starts (placeholder 8)
     * @param undergroundSpan        depth over which it reaches the target ({@code > 0}; placeholder 12)
     */
    public record DimensionClimate(float offset,
                                   boolean altitude, float altitudeStart, float lapsePerBlock,
                                   float diurnalAmplitude,
                                   boolean weather, float rain, float snow, float thunder,
                                   boolean underground, float undergroundTemperature,
                                   float undergroundStart, float undergroundSpan) {

        /** Unknown dimensions: offset 0, no altitude, diurnal, weather or underground term. */
        public static final DimensionClimate NEUTRAL =
                new DimensionClimate(0.0F, false, 0.0F, 0.0F, 0.0F, false, 0.0F, 0.0F, 0.0F, false, 0.0F, 0.0F, 1.0F);
    }

    /**
     * One biome's climate adjustments.
     *
     * @param offset       added to the biome climate temperature
     * @param diurnalScale multiplies the dimension's diurnal amplitude
     */
    public record BiomeClimate(float offset, float diurnalScale) {

        /** No entry: offset 0, diurnal scale 1. */
        public static final BiomeClimate NEUTRAL = new BiomeClimate(0.0F, 1.0F);
    }

    /**
     * A parsed, unbound biome file.
     *
     * @param fileId    the biome the file id names (always a target)
     * @param climate   the parsed values
     * @param biomeIds  extra plain biome ids from the {@code "biomes"} list
     * @param biomeTags {@code #tag} ids from the {@code "biomes"} list
     */
    public record ParsedBiome(ResourceLocation fileId, BiomeClimate climate,
                              List<ResourceLocation> biomeIds, List<ResourceLocation> biomeTags) {
    }
}
