package com.temog.notminelegacy.api.thermal;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/**
 * An optional source of candidate positions for NML's ranged temperature scan. When a locator is
 * registered through {@link ThermalLocators}, the ranged part of a scan asks it which positions of
 * the scan cube might hold a thermal source, instead of reading every cell of the cube.
 *
 * <p><b>Contract.</b> The locator is only a hint about <i>where to look</i>. NML still reads each
 * returned position's block state live from the loaded chunk, applies its own source table, its own
 * range and falloff rules, calls emitters itself and keeps its own tie order. A returned position
 * whose state is not a source costs one read and changes nothing. A source position that is
 * <b>missing</b> from a result would change the temperature, so a result must be complete:
 * <ul>
 *   <li>it holds every position inside {@code inclusiveBox}, in a chunk that is currently loaded
 *       (FULL), whose block state at the time of the call is a wake-set or ranged-set state
 *       ({@code ThermalSources.isWakeState});</li>
 *   <li>positions in chunks that are not loaded are never required (NML skips such columns
 *       without loading them), and any extra position is harmless;</li>
 *   <li>the result is built for exactly {@code sourcesGeneration}
 *       ({@code ThermalSources.generation()}); a locator whose own data belongs to another
 *       generation answers {@link CandidateResult#UNAVAILABLE} (or a result stamped with its own
 *       generation, which NML rejects).</li>
 * </ul>
 * Order and duplicates do not matter: NML sorts and de-duplicates what it receives.
 *
 * <p>Called on the server thread only, from inside a scan: it must be fast, must not load chunks,
 * must not change blocks and must not call back into {@code NmlTemperature}. A locator that throws
 * is logged once and not consulted again until it is registered anew.
 */
@FunctionalInterface
public interface ThermalCandidateLocator {

    /**
     * @param level             the server level being scanned
     * @param inclusiveBox      the scan cube, already clamped to the build height; both corners are inside it
     * @param sourcesGeneration the {@code ThermalSources.generation()} NML is scanning with
     * @return the candidates, or {@link CandidateResult#UNAVAILABLE} to make NML walk the cube itself
     */
    CandidateResult locate(ServerLevel level, BoundingBox inclusiveBox, long sourcesGeneration);
}
