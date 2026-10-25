package io.github.lightrag.storage;

import java.util.Objects;

/**
 * Version key for conditional vector writes. Ordering is lexicographic on
 * {@code (sourceWatermark, projectionVersion)}.
 */
public record VectorVersionKey(long sourceWatermark, long projectionVersion)
    implements Comparable<VectorVersionKey> {

    public VectorVersionKey {
        if (sourceWatermark < 0) {
            throw new IllegalArgumentException("sourceWatermark must be non-negative");
        }
        if (projectionVersion < 0) {
            throw new IllegalArgumentException("projectionVersion must be non-negative");
        }
    }

    @Override
    public int compareTo(VectorVersionKey other) {
        Objects.requireNonNull(other, "other");
        var watermarkOrder = Long.compare(sourceWatermark, other.sourceWatermark);
        return watermarkOrder != 0 ? watermarkOrder : Long.compare(projectionVersion, other.projectionVersion);
    }
}
