package com.temog.notminelegacy.environment.temperature.internal;

import com.mojang.logging.LogUtils;
import com.temog.notminelegacy.environment.temperature.ThermalContactReceiver;
import com.temog.notminelegacy.environment.temperature.ThermalEmitter;
import com.temog.notminelegacy.environment.temperature.ThermalSource;
import com.temog.notminelegacy.environment.temperature.ThermalSourceContributor;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraftforge.common.ForgeMod;
import net.minecraftforge.fluids.FluidType;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Not API. The table build (v2.1 sections 5.1, 6.2, 6.3), server thread only:
 * <ol>
 *   <li>resolve tags and biomes through {@code server.registryAccess()};</li>
 *   <li>apply datapack entries (highest priority, then sorted file id; WARN on a tie), then the
 *       contributors in deterministic order (highest priority, then ascending id), then
 *       {@link FluidTypeFallbackContributor} last; each tier fills only states still empty, and a
 *       strength-0 JSON entry blocks lower tiers then is dropped at freeze;</li>
 *   <li>expand fluid targets by {@code FluidType}, pre-apply {@code scale_with_fluid_amount};</li>
 *   <li>walk {@code Block.BLOCK_STATE_REGISTRY} once, resolving every state to STATIC, EMITTER
 *       ({@code mayEmit} evaluated once per state) or absent, and fill the wake, ranged and
 *       receiver sets;</li>
 *   <li>fill the fluid and entity maps, {@code maxRange} and the climate tables
 *       ({@link ClimateTables#resolve}).</li>
 * </ol>
 * The {@link ThermalSourceContributor.Builder} implementation handed to contributors lives here.
 *
 * <p>Resolution details fixed by this implementation:
 * <ul>
 *   <li><b>Per-state precedence:</b> a {@link ThermalEmitter} block answers for itself (EMITTER when
 *       {@code mayEmit(state)}, otherwise absent, whatever the table data says); else the
 *       block-state entry; else the entry of the state's fluid. A strength-0 block-state entry is
 *       dropped at freeze, so the state falls through to its fluid entry.</li>
 *   <li><b>Fluid targets:</b> within one JSON priority, fluids named directly (ids and tag
 *       members) are filled first, then the FluidType expansion of the named ids. So an explicit
 *       single-variant entry beats another entry's expansion at the same or lower priority. Tag
 *       members are not expanded.</li>
 *   <li><b>Properties:</b> every target block of an entry must have every named property and
 *       value. Otherwise the whole entry is skipped with one WARN (counted in
 *       {@code validationRejects}).</li>
 *   <li><b>Ties:</b> two JSON files of the same priority covering the same key in the same pass
 *       log one WARN per file pair; the lower file id wins. Ties are not rejections.</li>
 * </ul>
 *
 * <p>{@link #build} does not publish: {@link ThermalRegistry} does, so a gametest (GT14) can build a
 * private table without touching the live one.
 *
 * <p>Owner: lane L3.
 */
public final class ThermalTableBuilder {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** Highest priority first, then ascending id. */
    private static final Comparator<ThermalSourceContributor> CONTRIBUTOR_ORDER = (a, b) -> {
        int c = Integer.compare(b.priority(), a.priority());
        return c != 0 ? c : a.id().compareTo(b.id());
    };

    /** Highest priority first, then ascending file id. */
    private static final Comparator<ThermalParseResult.SourceEntry> JSON_ORDER = (a, b) -> {
        int c = Integer.compare(b.priority(), a.priority());
        return c != 0 ? c : a.fileId().compareTo(b.fileId());
    };

    private ThermalTableBuilder() {}

    /**
     * Builds one snapshot. Asserts {@code server.isSameThread()}.
     *
     * @param contributors the registered contributors, in any order (sorted here); the FluidType
     *                     fallback is added internally
     * @param generation   the generation to stamp on the result
     * @return the new snapshot (never null once implemented; nullable in the signature for L1)
     */
    @Nullable
    public static ThermalSnapshot build(MinecraftServer server, ThermalParseResult parsed,
                                        List<ThermalSourceContributor> contributors, long generation) {
        if (!server.isSameThread()) {
            TemperatureGate.warnOnce("builder.offThread", "Thermal table build running off the server thread ({})",
                    Thread.currentThread().getName());
        }
        ThermalParseResult input = parsed == null ? ThermalParseResult.EMPTY : parsed;
        RegistryAccess access = server.registryAccess();
        Sink sink = new Sink(access);

        // Tier 1: datapack JSON.
        sink.applyJsonBlocks(input.blocks());
        sink.applyJsonFluids(input.fluids());
        sink.applyJsonEntities(input.entities());

        // Tier 2: code contributors, deterministic order.
        List<ThermalSourceContributor> ordered = new ArrayList<>(contributors.size());
        for (ThermalSourceContributor c : contributors) {
            if (c != null && c.id() != null && c != FluidTypeFallbackContributor.INSTANCE) ordered.add(c);
        }
        ordered.sort(CONTRIBUTOR_ORDER);
        for (ThermalSourceContributor c : ordered) {
            runContributor(sink, c);
        }

        // Tier 3: the FluidType fallback, always last.
        runContributor(sink, FluidTypeFallbackContributor.INSTANCE);

        ClimateTables climate;
        try {
            climate = ClimateTables.resolve(input.dimensions(), input.biomes(), access);
        } catch (RuntimeException e) {
            LOGGER.error("[NML/temperature] Climate table resolve failed; using neutral climate", e);
            climate = null;
        }
        if (climate == null) climate = ClimateTables.EMPTY;

        return sink.freeze(generation, climate);
    }

    private static void runContributor(Sink sink, ThermalSourceContributor c) {
        try {
            c.contribute(sink);
        } catch (RuntimeException e) {
            LOGGER.warn("[NML/temperature] Thermal source contributor {} threw during the build; its remaining entries are skipped", c.id(), e);
        }
    }

    // ------------------------------------------------------------------ build state + contributor sink

    /**
     * The mutable build state and the {@link ThermalSourceContributor.Builder} handed to
     * contributors. Package-private: {@link FluidTypeFallbackContributor} uses the per-type helpers.
     * Closed after {@link #freeze}; a contributor that keeps the reference gets an
     * {@link IllegalStateException}.
     */
    static final class Sink implements ThermalSourceContributor.Builder {

        private static final int PASS_DIRECT = 0;
        private static final int PASS_EXPANDED = 1;

        private final Registry<Block> blockRegistry;
        private final Registry<Fluid> fluidRegistry;
        private final Registry<EntityType<?>> entityRegistry;
        private final FluidType emptyType;

        /** Block-state entries of every tier so far (strength-0 removal entries included). */
        private final Reference2ObjectOpenHashMap<BlockState, ThermalSource> blockEntries = new Reference2ObjectOpenHashMap<>();
        /** Fluid entries of every tier so far (unscaled; removal entries included). */
        private final Reference2ObjectOpenHashMap<Fluid, ThermalSource> fluidEntries = new Reference2ObjectOpenHashMap<>();
        private final Reference2ObjectOpenHashMap<EntityType<?>, ThermalSource> entityEntries = new Reference2ObjectOpenHashMap<>();

        /** Which JSON entry filled a key (state, fluid or entity type), for the tie WARN. */
        private final Reference2ObjectOpenHashMap<Object, JsonOwner> jsonOwners = new Reference2ObjectOpenHashMap<>();
        private final Set<String> warnedTies = new HashSet<>();

        /** Registered fluids grouped by FluidType, in registry order. */
        private final Reference2ObjectOpenHashMap<FluidType, List<Fluid>> fluidsByType = new Reference2ObjectOpenHashMap<>();
        private final List<FluidType> fluidTypeOrder = new ObjectArrayList<>();

        private boolean closed;

        Sink(RegistryAccess access) {
            this.blockRegistry = access.registryOrThrow(Registries.BLOCK);
            this.fluidRegistry = access.registryOrThrow(Registries.FLUID);
            this.entityRegistry = access.registryOrThrow(Registries.ENTITY_TYPE);
            this.emptyType = ForgeMod.EMPTY_TYPE.get();
            for (Fluid fluid : fluidRegistry) {
                FluidType type = fluid.getFluidType();
                List<Fluid> list = fluidsByType.get(type);
                if (list == null) {
                    list = new ObjectArrayList<>(2);
                    fluidsByType.put(type, list);
                    fluidTypeOrder.add(type);
                }
                list.add(fluid);
            }
        }

        // -------------------------------------------------------------- fallback helpers

        /** Every FluidType that has at least one registered fluid, in registry order. */
        List<FluidType> fluidTypes() {
            return fluidTypeOrder;
        }

        /** The registered fluids of {@code type} (empty when none). */
        List<Fluid> fluidsOf(FluidType type) {
            List<Fluid> list = fluidsByType.get(type);
            return list == null ? List.of() : list;
        }

        /** Whether any fluid of {@code type} already has an entry (removal entries count). */
        boolean fluidTypeHasEntry(FluidType type) {
            for (Fluid f : fluidsOf(type)) {
                if (fluidEntries.containsKey(f)) return true;
            }
            return false;
        }

        // -------------------------------------------------------------- JSON tier

        void applyJsonBlocks(List<ThermalParseResult.SourceEntry> entries) {
            for (ThermalParseResult.SourceEntry e : sorted(entries)) {
                List<Block> targets = resolveTargets(blockRegistry, e, "block");
                if (targets.isEmpty()) continue;
                Reference2ObjectOpenHashMap<Block, StateFilter> filters = null;
                if (!e.properties().isEmpty()) {
                    filters = compileFilters(e, targets);
                    if (filters == null) continue; // one WARN + reject already counted
                }
                JsonOwner owner = new JsonOwner(e, PASS_DIRECT);
                for (Block block : targets) {
                    StateFilter filter = filters == null ? null : filters.get(block);
                    for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                        if (filter == null || filter.matches(state)) putJson(blockEntries, state, owner);
                    }
                }
            }
        }

        void applyJsonFluids(List<ThermalParseResult.SourceEntry> entries) {
            List<ThermalParseResult.SourceEntry> sorted = sorted(entries);
            int i = 0;
            while (i < sorted.size()) {
                int priority = sorted.get(i).priority();
                int j = i;
                while (j < sorted.size() && sorted.get(j).priority() == priority) j++;
                List<ThermalParseResult.SourceEntry> group = sorted.subList(i, j);

                // Resolve once per entry: the directly named fluids (ids + tag members), and the ids to expand.
                List<List<Fluid>> direct = new ArrayList<>(group.size());
                List<List<Fluid>> expandFrom = new ArrayList<>(group.size());
                for (ThermalParseResult.SourceEntry e : group) {
                    ReferenceLinkedOpenHashSet<Fluid> named = new ReferenceLinkedOpenHashSet<>();
                    List<Fluid> fromIds = new ArrayList<>();
                    for (ResourceLocation id : e.ids()) {
                        Optional<Fluid> f = fluidRegistry.getOptional(id);
                        if (f.isEmpty()) {
                            LOGGER.debug("[NML/temperature] {}: unknown fluid id {}; skipped", e.fileId(), id);
                            continue;
                        }
                        named.add(f.get());
                        fromIds.add(f.get());
                    }
                    addTagMembers(fluidRegistry, e, named, "fluid");
                    direct.add(new ArrayList<>(named));
                    expandFrom.add(fromIds);
                }

                // Pass 1: direct names.
                for (int k = 0; k < group.size(); k++) {
                    JsonOwner owner = new JsonOwner(group.get(k), PASS_DIRECT);
                    for (Fluid f : direct.get(k)) {
                        if (f.getFluidType() != emptyType) putJson(fluidEntries, f, owner);
                    }
                }
                // Pass 2: FluidType expansion of the named ids.
                for (int k = 0; k < group.size(); k++) {
                    JsonOwner owner = new JsonOwner(group.get(k), PASS_EXPANDED);
                    for (Fluid f : expandFrom.get(k)) {
                        FluidType type = f.getFluidType();
                        if (type == emptyType) continue;
                        for (Fluid sibling : fluidsOf(type)) putJson(fluidEntries, sibling, owner);
                    }
                }
                i = j;
            }
        }

        void applyJsonEntities(List<ThermalParseResult.SourceEntry> entries) {
            for (ThermalParseResult.SourceEntry e : sorted(entries)) {
                JsonOwner owner = new JsonOwner(e, PASS_DIRECT);
                for (EntityType<?> type : resolveTargets(entityRegistry, e, "entity type")) {
                    putJson(entityEntries, type, owner);
                }
            }
        }

        private static List<ThermalParseResult.SourceEntry> sorted(List<ThermalParseResult.SourceEntry> entries) {
            List<ThermalParseResult.SourceEntry> list = new ArrayList<>(entries);
            list.sort(JSON_ORDER);
            return list;
        }

        /** Ids then tag members, de-duplicated, in order. Unknown ids and tags give one DEBUG line each. */
        private static <T> List<T> resolveTargets(Registry<T> registry, ThermalParseResult.SourceEntry e, String kind) {
            ReferenceLinkedOpenHashSet<T> out = new ReferenceLinkedOpenHashSet<>();
            for (ResourceLocation id : e.ids()) {
                Optional<T> value = registry.getOptional(id);
                if (value.isPresent()) {
                    out.add(value.get());
                } else {
                    LOGGER.debug("[NML/temperature] {}: unknown {} id {}; skipped", e.fileId(), kind, id);
                }
            }
            addTagMembers(registry, e, out, kind);
            return new ArrayList<>(out);
        }

        private static <T> void addTagMembers(Registry<T> registry, ThermalParseResult.SourceEntry e,
                                              ReferenceLinkedOpenHashSet<T> out, String kind) {
            for (ResourceLocation tagId : e.tags()) {
                Optional<HolderSet.Named<T>> tag = registry.getTag(TagKey.create(registry.key(), tagId));
                if (tag.isEmpty()) {
                    LOGGER.debug("[NML/temperature] {}: unknown {} tag #{}; skipped", e.fileId(), kind, tagId);
                    continue;
                }
                for (Holder<T> holder : tag.get()) {
                    out.add(holder.value());
                }
            }
        }

        /**
         * Binds the entry's property filter against every target block. Returns null after one WARN
         * (and one {@code validationRejects}) when any target lacks a named property or value.
         */
        @Nullable
        private Reference2ObjectOpenHashMap<Block, StateFilter> compileFilters(ThermalParseResult.SourceEntry e, List<Block> targets) {
            Reference2ObjectOpenHashMap<Block, StateFilter> out = new Reference2ObjectOpenHashMap<>(targets.size());
            int n = e.properties().size();
            for (Block block : targets) {
                Property<?>[] props = new Property<?>[n];
                Object[] values = new Object[n];
                int i = 0;
                for (Map.Entry<String, String> pe : e.properties().entrySet()) {
                    Property<?> property = block.getStateDefinition().getProperty(pe.getKey());
                    if (property == null) {
                        rejectEntry(e, "block " + blockRegistry.getKey(block) + " has no property '" + pe.getKey() + "'");
                        return null;
                    }
                    Optional<?> value = property.getValue(pe.getValue());
                    if (value.isEmpty()) {
                        rejectEntry(e, "property '" + pe.getKey() + "' of block " + blockRegistry.getKey(block)
                                + " has no value '" + pe.getValue() + "'");
                        return null;
                    }
                    props[i] = property;
                    values[i] = value.get();
                    i++;
                }
                out.put(block, new StateFilter(props, values));
            }
            return out;
        }

        private static void rejectEntry(ThermalParseResult.SourceEntry e, String reason) {
            LOGGER.warn("[NML/temperature] Skipped thermal source {}: {}", e.fileId(), reason);
            if (TemperatureCounters.COUNTERS) TemperatureCounters.validationRejects++;
        }

        private <K> void putJson(Reference2ObjectOpenHashMap<K, ThermalSource> map, K key, JsonOwner owner) {
            if (map.containsKey(key)) {
                JsonOwner previous = jsonOwners.get(key);
                if (previous != null && previous.pass == owner.pass && previous.entry != owner.entry
                        && previous.entry.priority() == owner.entry.priority()
                        && !previous.entry.fileId().equals(owner.entry.fileId())) {
                    String pair = previous.entry.fileId() + "|" + owner.entry.fileId();
                    if (warnedTies.add(pair)) {
                        LOGGER.warn("[NML/temperature] Thermal sources {} and {} have the same priority {} and overlap; {} wins (sorted file id)",
                                previous.entry.fileId(), owner.entry.fileId(), owner.entry.priority(), previous.entry.fileId());
                    }
                }
                return;
            }
            map.put(key, owner.entry.source());
            jsonOwners.put(key, owner);
        }

        // -------------------------------------------------------------- contributor tier (ThermalSourceContributor.Builder)

        private void checkOpen() {
            if (closed) throw new IllegalStateException("ThermalSourceContributor.Builder used after the build finished");
        }

        private static <K> boolean putIfAbsent(Reference2ObjectOpenHashMap<K, ThermalSource> map, K key, ThermalSource s) {
            if (map.containsKey(key)) return false;
            map.put(key, s);
            return true;
        }

        @Override
        public boolean block(Block block, ThermalSource s) {
            checkOpen();
            Objects.requireNonNull(block, "block");
            Objects.requireNonNull(s, "source");
            boolean any = false;
            for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                any |= putIfAbsent(blockEntries, state, s);
            }
            return any;
        }

        @Override
        public boolean blockStates(Block block, Predicate<BlockState> match, ThermalSource s) {
            checkOpen();
            Objects.requireNonNull(block, "block");
            Objects.requireNonNull(match, "match");
            Objects.requireNonNull(s, "source");
            boolean any = false;
            for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                if (match.test(state)) any |= putIfAbsent(blockEntries, state, s);
            }
            return any;
        }

        @Override
        public boolean blockTag(TagKey<Block> tag, ThermalSource s) {
            checkOpen();
            Objects.requireNonNull(tag, "tag");
            Objects.requireNonNull(s, "source");
            boolean any = false;
            for (Holder<Block> holder : blockRegistry.getTagOrEmpty(tag)) {
                for (BlockState state : holder.value().getStateDefinition().getPossibleStates()) {
                    any |= putIfAbsent(blockEntries, state, s);
                }
            }
            return any;
        }

        @Override
        public boolean fluid(Fluid fluid, ThermalSource s) {
            checkOpen();
            Objects.requireNonNull(fluid, "fluid");
            Objects.requireNonNull(s, "source");
            FluidType type = fluid.getFluidType();
            if (type == emptyType) return false;
            List<Fluid> siblings = fluidsByType.get(type);
            if (siblings == null) return putIfAbsent(fluidEntries, fluid, s);
            boolean any = false;
            for (Fluid f : siblings) {
                any |= putIfAbsent(fluidEntries, f, s);
            }
            return any;
        }

        @Override
        public boolean entity(EntityType<?> type, ThermalSource s) {
            checkOpen();
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(s, "source");
            return putIfAbsent(entityEntries, type, s);
        }

        @Override
        public boolean hasEntry(BlockState state) {
            checkOpen();
            return blockEntries.containsKey(state);
        }

        // -------------------------------------------------------------- freeze

        ThermalSnapshot freeze(long generation, ClimateTables climate) {
            closed = true;

            // Removal entries (strength 0) blocked lower tiers; drop them now.
            Reference2ObjectOpenHashMap<Fluid, ThermalSource> fluids = new Reference2ObjectOpenHashMap<>(fluidEntries.size());
            fluidEntries.forEach((f, s) -> {
                if (s.strength() != 0.0F) fluids.put(f, s);
            });
            Reference2ObjectOpenHashMap<EntityType<?>, ThermalSource> entities = new Reference2ObjectOpenHashMap<>(entityEntries.size());
            entityEntries.forEach((t, s) -> {
                if (s.strength() != 0.0F) entities.put(t, s);
            });

            Reference2ObjectOpenHashMap<BlockState, Object> table = new Reference2ObjectOpenHashMap<>();
            ReferenceOpenHashSet<BlockState> rangedSet = new ReferenceOpenHashSet<>();
            ReferenceOpenHashSet<BlockState> receiverSet = new ReferenceOpenHashSet<>();
            Reference2ObjectOpenHashMap<ThermalSource, ThermalSource[]> scaledCache = new Reference2ObjectOpenHashMap<>();
            ReferenceOpenHashSet<Block> faultyEmitters = new ReferenceOpenHashSet<>();
            int maxRange = 0;
            boolean anyEmitter = false;

            for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
                Block block = state.getBlock();
                if (block instanceof ThermalContactReceiver) receiverSet.add(state);

                if (block instanceof ThermalEmitter emitter) {
                    boolean mayEmit;
                    try {
                        mayEmit = emitter.mayEmit(state);
                    } catch (RuntimeException e) {
                        mayEmit = false;
                        if (faultyEmitters.add(block)) {
                            LOGGER.warn("[NML/temperature] ThermalEmitter.mayEmit threw for {}; its throwing states are left out of the table",
                                    blockRegistry.getKey(block), e);
                        }
                    }
                    if (mayEmit) {
                        table.put(state, emitter);
                        rangedSet.add(state);
                        anyEmitter = true;
                    }
                    continue; // an emitter answers for itself: no table or fluid data for its states
                }

                ThermalSource source = blockEntries.get(state);
                if (source != null && source.strength() == 0.0F) source = null; // removal entry: fall through to the fluid
                if (source == null) {
                    FluidState fluidState = state.getFluidState();
                    if (!fluidState.isEmpty()) {
                        ThermalSource fluidSource = fluids.get(fluidState.getType());
                        if (fluidSource != null) source = scaled(scaledCache, fluidSource, fluidState.getAmount());
                    }
                }
                if (source != null) {
                    table.put(state, source);
                    if (source.range() >= 1) rangedSet.add(state);
                    if (source.range() > maxRange) maxRange = source.range();
                }
            }

            // Emitter reach is unknown at build: count it as the maximum (ThermalSnapshot contract).
            if (anyEmitter) maxRange = ThermalSource.MAX_RANGE;

            return new ThermalSnapshot(generation, table, rangedSet, receiverSet, fluids, entities, maxRange, climate);
        }

        /** One shared instance per (source, amount); full amount and unflagged sources are the source itself. */
        private static ThermalSource scaled(Reference2ObjectOpenHashMap<ThermalSource, ThermalSource[]> cache,
                                            ThermalSource source, int amount) {
            if ((source.flags() & ThermalSource.FLAG_SCALE_WITH_FLUID_AMOUNT) == 0
                    || amount >= FluidState.AMOUNT_FULL || amount <= 0) {
                return source;
            }
            ThermalSource[] byAmount = cache.get(source);
            if (byAmount == null) {
                byAmount = new ThermalSource[FluidState.AMOUNT_FULL];
                cache.put(source, byAmount);
            }
            ThermalSource s = byAmount[amount];
            if (s == null) {
                s = ThermalSource.builder(source.id())
                        .strength(source.strength() * amount / FluidState.AMOUNT_FULL)
                        .range(source.range())
                        .emitFaces(facesOf(source.faceMask()))
                        .flags(source.flags())
                        .build();
                byAmount[amount] = s;
            }
            return s;
        }

        private static Direction[] facesOf(int mask) {
            Direction[] all = Direction.values();
            int count = Integer.bitCount(mask & ThermalSource.ALL_FACES);
            Direction[] out = new Direction[count];
            int i = 0;
            for (Direction d : all) {
                if ((mask & ThermalSource.bit(d)) != 0) out[i++] = d;
            }
            return out;
        }
    }

    /** Which JSON entry filled a key, and in which pass (direct or FluidType expansion). */
    private record JsonOwner(ThermalParseResult.SourceEntry entry, int pass) {
    }

    /** A bound property filter for one block: every property must equal its value. */
    private record StateFilter(Property<?>[] properties, Object[] values) {

        boolean matches(BlockState state) {
            for (int i = 0; i < properties.length; i++) {
                if (!state.getValue(properties[i]).equals(values[i])) return false;
            }
            return true;
        }
    }
}
