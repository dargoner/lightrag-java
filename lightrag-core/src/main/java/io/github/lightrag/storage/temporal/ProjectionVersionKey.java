package io.github.lightrag.storage.temporal;

/**
 * Lexicographic fencing key for a remote projection write. {@code sourceWatermark} is compared
 * first, then {@code projectionVersion}; equality means "not newer".
 */
public record ProjectionVersionKey(long sourceWatermark, long projectionVersion)
    implements Comparable<ProjectionVersionKey> {

    public ProjectionVersionKey {
        if (sourceWatermark < 0) {
            throw new IllegalArgumentException("sourceWatermark must be non-negative");
        }
        if (projectionVersion < 0) {
            throw new IllegalArgumentException("projectionVersion must be non-negative");
        }
    }

    @Override
    public int compareTo(ProjectionVersionKey other) {
        int watermark = Long.compare(sourceWatermark, other.sourceWatermark);
        return watermark != 0 ? watermark : Long.compare(projectionVersion, other.projectionVersion);
    }

    public boolean isNewerThan(ProjectionVersionKey other) {
        return compareTo(other) > 0;
    }
}
