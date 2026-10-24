package com.temog.notminelegacy.environment.temperature.internal;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSyntaxException;
import com.mojang.logging.LogUtils;
import com.temog.notminelegacy.environment.temperature.ThermalSource;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.SimpleJsonResourceReloadListener;
import net.minecraft.util.GsonHelper;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.level.Level;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Not API. The one reload listener over {@code data/<ns>/notminelegacy/thermal/}, dispatching by
 * sub-path:
 * <ul>
 *   <li>{@code sources/blocks/}, {@code sources/fluids/}, {@code sources/entities/}: source entries
 *       (parsed here, lane L3);</li>
 *   <li>{@code ambient/dimensions/}, {@code ambient/biomes/}: climate files, parsed by
 *       {@link ClimateTables#parseDimension} and {@link ClimateTables#parseBiome} (lane L2).</li>
 * </ul>
 * {@link #apply} <b>only parses</b>: it runs on the reload executor and touches no registry, tag
 * or level. A malformed file gets one WARN and is skipped (per-file try/catch).
 *
 * <p>Source file keys: {@code targets} (required, ids or {@code #tags}), {@code strength}
 * (required), {@code range} (default 0), {@code emit_faces} (default all six; an empty list is
 * invalid), {@code properties} (blocks only; string values), {@code scale_with_fluid_amount}
 * (default false; only fluid-derived states are scaled), {@code priority} (default 0). A number
 * may also be given as a string ({@code "NaN"}), so that non-finite values reach the
 * {@link ThermalSource.Builder} validation and are rejected there. Every skipped file or entry logs
 * exactly one WARN and counts one {@code validationRejects}.
 *
 * <p>Owner: lane L3.
 */
public final class ThermalReloadListener extends SimpleJsonResourceReloadListener {

    /** Data directory under each namespace. */
    public static final String DIRECTORY = "notminelegacy/thermal";

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final Gson GSON = new GsonBuilder().create();

    private static final String BLOCKS = "sources/blocks/";
    private static final String FLUIDS = "sources/fluids/";
    private static final String ENTITIES = "sources/entities/";
    private static final String DIMENSIONS = "ambient/dimensions/";
    private static final String BIOMES = "ambient/biomes/";

    public ThermalReloadListener() {
        super(GSON, DIRECTORY);
    }

    @Override
    protected void apply(Map<ResourceLocation, JsonElement> files, ResourceManager resourceManager, ProfilerFiller profiler) {
        ThermalRegistry.acceptParse(parse(files));
    }

    /**
     * Parses every file into one immutable result. Static and side-effect free apart from WARN
     * logging, so gametests (GT14) can feed it JSON directly.
     *
     * @param files file id (path relative to {@link #DIRECTORY}, without {@code .json}) to JSON
     */
    public static ThermalParseResult parse(Map<ResourceLocation, JsonElement> files) {
        List<ThermalParseResult.SourceEntry> blocks = new ArrayList<>();
        List<ThermalParseResult.SourceEntry> fluids = new ArrayList<>();
        List<ThermalParseResult.SourceEntry> entities = new ArrayList<>();
        Map<ResourceKey<Level>, ClimateTables.DimensionClimate> dimensions = new HashMap<>();
        List<ClimateTables.ParsedBiome> biomes = new ArrayList<>();

        List<ResourceLocation> ids = new ArrayList<>(files.keySet());
        Collections.sort(ids);
        for (ResourceLocation fileId : ids) {
            JsonElement json = files.get(fileId);
            String path = fileId.getPath();
            try {
                if (path.startsWith(BLOCKS)) {
                    addIfValid(blocks, parseSource(fileId, strip(fileId, BLOCKS), json, true));
                } else if (path.startsWith(FLUIDS)) {
                    addIfValid(fluids, parseSource(fileId, strip(fileId, FLUIDS), json, false));
                } else if (path.startsWith(ENTITIES)) {
                    addIfValid(entities, parseSource(fileId, strip(fileId, ENTITIES), json, false));
                } else if (path.startsWith(DIMENSIONS)) {
                    ResourceLocation dimensionId = strip(fileId, DIMENSIONS);
                    ClimateTables.DimensionClimate climate = ClimateTables.parseDimension(dimensionId, json);
                    if (climate != null) dimensions.put(ResourceKey.create(Registries.DIMENSION, dimensionId), climate);
                } else if (path.startsWith(BIOMES)) {
                    ClimateTables.ParsedBiome biome = ClimateTables.parseBiome(strip(fileId, BIOMES), json);
                    if (biome != null) biomes.add(biome);
                } else {
                    reject(fileId, "unknown sub-path (expected sources/{blocks,fluids,entities}/ or ambient/{dimensions,biomes}/)");
                }
            } catch (RuntimeException e) {
                reject(fileId, "malformed: " + e.getMessage());
            }
        }
        return new ThermalParseResult(List.copyOf(blocks), List.copyOf(fluids), List.copyOf(entities),
                Map.copyOf(dimensions), List.copyOf(biomes));
    }

    private static void addIfValid(List<ThermalParseResult.SourceEntry> list, @Nullable ThermalParseResult.SourceEntry entry) {
        if (entry != null) list.add(entry);
    }

    /** {@code ns:sources/blocks/fire} with prefix {@code sources/blocks/} gives {@code ns:fire}. */
    private static ResourceLocation strip(ResourceLocation fileId, String prefix) {
        return new ResourceLocation(fileId.getNamespace(), fileId.getPath().substring(prefix.length()));
    }

    /**
     * Parses one source file. Returns null after one WARN when the entry is invalid; structural
     * errors throw and are caught (one WARN) by {@link #parse}.
     *
     * @param fileId  the full file id, for messages
     * @param entryId the id under {@code sources/<kind>/}: the entry's file id and its source id
     */
    @Nullable
    private static ThermalParseResult.SourceEntry parseSource(ResourceLocation fileId, ResourceLocation entryId,
                                                              JsonElement json, boolean blockKind) {
        JsonObject o = GsonHelper.convertToJsonObject(json, "thermal source");

        JsonArray targetsJson = GsonHelper.getAsJsonArray(o, "targets");
        List<ResourceLocation> ids = new ArrayList<>();
        List<ResourceLocation> tags = new ArrayList<>();
        for (JsonElement t : targetsJson) {
            String s = GsonHelper.convertToString(t, "target").trim();
            if (s.startsWith("#")) {
                tags.add(new ResourceLocation(s.substring(1)));
            } else {
                ids.add(new ResourceLocation(s));
            }
        }
        if (ids.isEmpty() && tags.isEmpty()) {
            reject(fileId, "'targets' is empty");
            return null;
        }

        Map<String, String> properties = Map.of();
        if (o.has("properties")) {
            if (blockKind) {
                JsonObject po = GsonHelper.getAsJsonObject(o, "properties");
                Map<String, String> map = new LinkedHashMap<>();
                for (Map.Entry<String, JsonElement> pe : po.entrySet()) {
                    JsonElement v = pe.getValue();
                    if (!v.isJsonPrimitive()) throw new JsonSyntaxException("property '" + pe.getKey() + "' must be a string");
                    map.put(pe.getKey(), v.getAsString());
                }
                properties = Collections.unmodifiableMap(map);
            } else {
                LOGGER.warn("[NML/temperature] {}: 'properties' applies to block sources only; ignored", fileId);
            }
        }

        float strength = readFloat(o, "strength");
        int range = o.has("range") ? readInt(o, "range") : 0;
        int priority = o.has("priority") ? readInt(o, "priority") : 0;
        boolean scale = GsonHelper.getAsBoolean(o, "scale_with_fluid_amount", false);

        ThermalSource.Builder builder = ThermalSource.builder(entryId)
                .strength(strength)
                .range(range)
                .flags(scale ? ThermalSource.FLAG_SCALE_WITH_FLUID_AMOUNT : 0);
        if (o.has("emit_faces")) {
            JsonArray faces = GsonHelper.getAsJsonArray(o, "emit_faces");
            Direction[] directions = new Direction[faces.size()];
            for (int i = 0; i < directions.length; i++) {
                String name = GsonHelper.convertToString(faces.get(i), "emit_faces entry");
                Direction d = Direction.byName(name.trim().toLowerCase(Locale.ROOT));
                if (d == null) {
                    reject(fileId, "unknown face '" + name + "' in 'emit_faces'");
                    return null;
                }
                directions[i] = d;
            }
            builder.emitFaces(directions);
        }

        ThermalSource source;
        try {
            source = builder.build();
        } catch (IllegalArgumentException e) {
            reject(fileId, e.getMessage());
            return null;
        }
        return new ThermalParseResult.SourceEntry(entryId, List.copyOf(ids), List.copyOf(tags), properties, source, priority);
    }

    /** A number, or a numeric string (so {@code "NaN"} reaches the builder's finite check). */
    private static float readFloat(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive()) throw new JsonSyntaxException("missing or non-numeric '" + key + "'");
        JsonPrimitive p = e.getAsJsonPrimitive();
        if (p.isNumber()) return p.getAsNumber().floatValue();
        if (p.isString()) return Float.parseFloat(p.getAsString().trim());
        throw new JsonSyntaxException("'" + key + "' must be a number");
    }

    /** A whole number in int range. */
    private static int readInt(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) {
            throw new JsonSyntaxException("missing or non-numeric '" + key + "'");
        }
        double d = e.getAsDouble();
        if (!Double.isFinite(d) || d != Math.rint(d) || d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) {
            throw new JsonSyntaxException("'" + key + "' must be a whole number, got " + e);
        }
        return (int) d;
    }

    private static void reject(ResourceLocation fileId, String reason) {
        LOGGER.warn("[NML/temperature] Skipped thermal file {}: {}", fileId, reason);
        if (TemperatureCounters.COUNTERS) TemperatureCounters.validationRejects++;
    }
}
