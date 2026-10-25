package io.github.lightrag.storage.temporal;

import io.github.lightrag.temporal.RelationEdgeProjection;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * One stored projection revision as read from a backend. A tombstone keeps only the fencing key;
 * {@link #projection()} is {@code null} in that case.
 */
public record StoredProjection(
    String workspaceId,
    String edgeId,
    ProjectionVersionKey key,
    boolean tombstone,
    Instant updatedAt,
    RelationEdgeProjection projection
) {
    public StoredProjection {
        workspaceId = Objects.requireNonNull(workspaceId, "workspaceId");
        edgeId = Objects.requireNonNull(edgeId, "edgeId");
        key = Objects.requireNonNull(key, "key");
        updatedAt = Objects.requireNonNull(updatedAt, "updatedAt");
        if (!tombstone && projection == null) {
            throw new IllegalArgumentException("a live projection must carry its payload");
        }
        if (projection != null && projection.tombstone() != tombstone) {
            throw new IllegalArgumentException("tombstone flag and payload disagree");
        }
    }

    public static StoredProjection live(RelationEdgeProjection projection) {
        Objects.requireNonNull(projection, "projection");
        return new StoredProjection(
            projection.workspaceId(),
            projection.edgeId(),
            new ProjectionVersionKey(projection.sourceWatermark(), projection.projectionVersion()),
            projection.tombstone(),
            projection.updatedAt(),
            projection
        );
    }

    public static StoredProjection tombstone(
        String workspaceId,
        String edgeId,
        ProjectionVersionKey key,
        Instant at
    ) {
        return new StoredProjection(workspaceId, edgeId, key, true, at, null);
    }

    /**
     * Reconstructs a revision from the unified §9.3 property map. A tombstone may carry only the
     * fencing key; a live revision is decoded through {@link TemporalEdgeCodec}.
     */
    public static StoredProjection fromProperties(String workspaceId, Map<String, Object> properties) {
        Objects.requireNonNull(properties, "properties");
        String edgeId = text(properties.get(TemporalEdgeCodec.PROPERTY_EDGE_ID));
        boolean tombstone = truthy(properties.get(TemporalEdgeCodec.PROPERTY_TOMBSTONE));
        ProjectionVersionKey key = new ProjectionVersionKey(
            Math.max(0L, number(properties.get(TemporalEdgeCodec.PROPERTY_SOURCE_WATERMARK))),
            Math.max(0L, number(properties.get(TemporalEdgeCodec.PROPERTY_PROJECTION_VERSION)))
        );
        Instant updatedAt = instant(properties.get(TemporalEdgeCodec.PROPERTY_UPDATED_AT_MS));
        if (tombstone) {
            return tombstone(workspaceId, edgeId, key, updatedAt);
        }
        RelationEdgeProjection projection = TemporalEdgeCodec.fromProperties(properties);
        if (projection == null) {
            return tombstone(workspaceId, edgeId, key, updatedAt);
        }
        return live(projection);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static boolean truthy(Object value) {
        return value instanceof Boolean flag ? flag : value != null && Boolean.parseBoolean(String.valueOf(value));
    }

    private static long number(Object value) {
        if (value instanceof Number numeric) {
            return numeric.longValue();
        }
        if (value == null) {
            return 0L;
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException exception) {
            return 0L;
        }
    }

    private static Instant instant(Object value) {
        if (value instanceof Number numeric) {
            return Instant.ofEpochMilli(numeric.longValue());
        }
        if (value == null) {
            return Instant.EPOCH;
        }
        try {
            return Instant.ofEpochMilli(Long.parseLong(String.valueOf(value)));
        } catch (NumberFormatException exception) {
            return Instant.EPOCH;
        }
    }
}
