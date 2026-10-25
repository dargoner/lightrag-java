package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Current read model for one predicate-level edge. Cached summary fields are not authoritative.
 */
public record RelationEdgeProjection(
    String edgeId,
    String workspaceId,
    String relationType,
    Directionality directionality,
    String srcId,
    String tgtId,
    List<TimeInterval> validityWindows,
    Instant validFrom,
    Instant validTo,
    TimeKind primaryTimeKind,
    Set<TimeKind> timeKinds,
    TimePrecision timePrecision,
    boolean timeUnknown,
    EdgeStatus status,
    List<String> assertionIds,
    String ontologyVersion,
    String contractHash,
    double confidence,
    Map<String, Object> attributes,
    List<String> attributeConflicts,
    String description,
    String keywords,
    double weight,
    List<String> sourceChunkIds,
    List<String> filePaths,
    long projectionVersion,
    Instant updatedAt,
    long sourceWatermark,
    boolean tombstone,
    boolean projectionDirty,
    boolean documentScoped,
    List<String> documentIds
) {
    public RelationEdgeProjection {
        edgeId = java.util.Objects.requireNonNull(edgeId, "edgeId");
        workspaceId = java.util.Objects.requireNonNull(workspaceId, "workspaceId");
        relationType = java.util.Objects.requireNonNull(relationType, "relationType");
        directionality = directionality == null ? Directionality.DIRECTED : directionality;
        srcId = java.util.Objects.requireNonNull(srcId, "srcId");
        tgtId = java.util.Objects.requireNonNull(tgtId, "tgtId");
        validityWindows = TemporalIntervals.merge(validityWindows);
        timeKinds = timeKinds == null ? Set.of() : Set.copyOf(timeKinds);
        primaryTimeKind = primaryTimeKind == null ? TimeKind.STATE : primaryTimeKind;
        timePrecision = timePrecision == null ? TimePrecision.UNKNOWN : timePrecision;
        status = status == null ? EdgeStatus.ACTIVE : status;
        assertionIds = assertionIds == null ? List.of() : List.copyOf(assertionIds);
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
        attributeConflicts = attributeConflicts == null ? List.of() : List.copyOf(attributeConflicts);
        sourceChunkIds = sourceChunkIds == null ? List.of() : List.copyOf(sourceChunkIds);
        filePaths = filePaths == null ? List.of() : List.copyOf(filePaths);
        updatedAt = java.util.Objects.requireNonNull(updatedAt, "updatedAt");
        documentIds = documentIds == null ? List.of() : List.copyOf(documentIds);
        if (sourceWatermark < 0) {
            throw new IllegalArgumentException("sourceWatermark must be non-negative");
        }
    }

    /**
     * Backwards-compatible constructor for callers that do not track the projection fencing
     * fields yet. Fencing defaults mean "legacy projection, not deleted, eligible to be read".
     */
    public RelationEdgeProjection(
        String edgeId,
        String workspaceId,
        String relationType,
        Directionality directionality,
        String srcId,
        String tgtId,
        List<TimeInterval> validityWindows,
        Instant validFrom,
        Instant validTo,
        TimeKind primaryTimeKind,
        Set<TimeKind> timeKinds,
        TimePrecision timePrecision,
        boolean timeUnknown,
        EdgeStatus status,
        List<String> assertionIds,
        String ontologyVersion,
        String contractHash,
        double confidence,
        Map<String, Object> attributes,
        List<String> attributeConflicts,
        String description,
        String keywords,
        double weight,
        List<String> sourceChunkIds,
        List<String> filePaths,
        long projectionVersion,
        Instant updatedAt
    ) {
        this(
            edgeId, workspaceId, relationType, directionality, srcId, tgtId, validityWindows,
            validFrom, validTo, primaryTimeKind, timeKinds, timePrecision, timeUnknown, status,
            assertionIds, ontologyVersion, contractHash, confidence, attributes, attributeConflicts,
            description, keywords, weight, sourceChunkIds, filePaths, projectionVersion, updatedAt,
            0L, false, false, false, List.of()
        );
    }

    public boolean activeAt(Instant instant) {
        return TemporalIntervals.anyContains(validityWindows, instant);
    }
}
