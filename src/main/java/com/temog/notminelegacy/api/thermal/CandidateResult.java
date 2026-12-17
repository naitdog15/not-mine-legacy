package com.temog.notminelegacy.api.thermal;

/**
 * The answer of a {@link ThermalCandidateLocator}: either {@link #UNAVAILABLE}, or an immutable
 * list of packed block positions ({@code BlockPos.asLong}) stamped with the sources generation it
 * was computed for. The positions are copied on creation, so the caller may reuse its array.
 */
public final class CandidateResult {

    private static final long[] NONE = new long[0];

    /** "I cannot answer": NML walks the cube itself. */
    public static final CandidateResult UNAVAILABLE = new CandidateResult(false, 0L, NONE);

    private final boolean available;
    private final long generation;
    private final long[] positions;

    private CandidateResult(boolean available, long generation, long[] positions) {
        this.available = available;
        this.generation = generation;
        this.positions = positions;
    }

    /**
     * An available result.
     *
     * @param sourcesGeneration the {@code ThermalSources.generation()} the positions were computed for
     * @param packedPositions   {@code BlockPos.asLong} values; copied
     */
    public static CandidateResult of(long sourcesGeneration, long[] packedPositions) {
        return new CandidateResult(true, sourcesGeneration, packedPositions.clone());
    }

    /** True for a real answer, false for {@link #UNAVAILABLE}. */
    public boolean isAvailable() {
        return available;
    }

    /** The generation the positions were computed for; 0 for {@link #UNAVAILABLE}. */
    public long generation() {
        return generation;
    }

    /** Number of positions; 0 for {@link #UNAVAILABLE}. */
    public int size() {
        return positions.length;
    }

    /** The {@code i}-th position as {@code BlockPos.asLong}. */
    public long positionAt(int i) {
        return positions[i];
    }
}
