package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Durable "do not read this edge" record. An incident outlives the projection payload it was
 * discovered on: ordinary conditional writes preserve it, and only an explicit verified recovery
 * (or an unconditional recovery write) may remove it.
 */
public record ProjectionIncident(
    String workspaceId,
    String edgeId,
    Reason reason,
    long sourceWatermark,
    long projectionVersion,
    Instant recordedAt
) {

    /** Attribute used by the projection row to carry the reason across a restart. */
    public static final String REASON_ATTRIBUTE = "__projectionIncidentReason";

    public enum Reason {
        /** A level-B store had to delete an edge it can no longer fence. */
        DELETE_ON_UNSAFE_LEVEL,
        /** A single-writer store lost its writer lease. */
        LEASE_LOST
    }

    public ProjectionIncident {
        workspaceId = Objects.requireNonNull(workspaceId, "workspaceId");
        edgeId = Objects.requireNonNull(edgeId, "edgeId");
        reason = Objects.requireNonNull(reason, "reason");
        recordedAt = Objects.requireNonNull(recordedAt, "recordedAt");
    }

    /**
     * Reads the reason from a dirty row. A marker without an explicit reason is treated as a lost
     * lease: relaxing it to the level-B path would require less evidence than was recorded.
     */
    public static ProjectionIncident from(RelationEdgeProjection projection) {
        Objects.requireNonNull(projection, "projection");
        return new ProjectionIncident(
            projection.workspaceId(),
            projection.edgeId(),
            reasonOf(projection),
            projection.sourceWatermark(),
            projection.projectionVersion(),
            projection.updatedAt()
        );
    }

    public static Reason reasonOf(RelationEdgeProjection projection) {
        return reasonOf(projection.attributes());
    }

    public static Reason reasonOf(Map<String, Object> attributes) {
        Object stored = attributes == null ? null : attributes.get(REASON_ATTRIBUTE);
        return Reason.DELETE_ON_UNSAFE_LEVEL.name().equals(stored)
            ? Reason.DELETE_ON_UNSAFE_LEVEL
            : Reason.LEASE_LOST;
    }

    /**
     * Merges two observations of the same edge. {@link Reason#LEASE_LOST} needs the full isolation
     * and drain barrier, so a later delete-downgrade must never relax it. The observation time is
     * the latest write: every observation has to stay distinguishable from the record a recovery
     * validated, otherwise a clear could erase a lease loss registered while it was in flight.
     */
    public static ProjectionIncident stricter(ProjectionIncident current, ProjectionIncident candidate) {
        if (current == null) {
            return candidate;
        }
        if (candidate == null) {
            return current;
        }
        ProjectionIncident stronger = current.reason() == Reason.LEASE_LOST
            ? current
            : candidate.reason() == Reason.LEASE_LOST ? candidate : current;
        Instant recordedAt = candidate.recordedAt().isAfter(current.recordedAt())
            ? candidate.recordedAt()
            : current.recordedAt();
        return new ProjectionIncident(
            stronger.workspaceId(),
            stronger.edgeId(),
            stronger.reason(),
            stronger.sourceWatermark(),
            stronger.projectionVersion(),
            recordedAt
        );
    }

    /**
     * A clear removes only the exact observation it validated. {@code recordedAt} is part of the
     * identity because it tells a later observation of the same fence apart: recovery reads the
     * record, validates it, and must not erase a lease loss registered while it was in flight.
     */
    public static boolean matches(ProjectionIncident stored, ProjectionIncident expected) {
        return stored != null
            && expected != null
            && stored.workspaceId().equals(expected.workspaceId())
            && stored.edgeId().equals(expected.edgeId())
            && stored.reason() == expected.reason()
            && stored.sourceWatermark() == expected.sourceWatermark()
            && stored.projectionVersion() == expected.projectionVersion()
            && stored.recordedAt().equals(expected.recordedAt());
    }

    /**
     * Returns a copy that carries the incident. Used when a conditional write could otherwise clear
     * the marker with a newer, but equally untrusted, payload.
     */
    public static RelationEdgeProjection dirtyCopy(
        RelationEdgeProjection source,
        Reason reason,
        long sourceWatermark,
        long projectionVersion
    ) {
        Objects.requireNonNull(source, "source");
        Map<String, Object> attributes = new LinkedHashMap<>(source.attributes());
        attributes.put(REASON_ATTRIBUTE, Objects.requireNonNull(reason, "reason").name());
        return new RelationEdgeProjection(
            source.edgeId(), source.workspaceId(), source.relationType(), source.directionality(),
            source.srcId(), source.tgtId(), source.validityWindows(), source.validFrom(),
            source.validTo(), source.primaryTimeKind(), source.timeKinds(), source.timePrecision(),
            source.timeUnknown(), source.status(), source.assertionIds(),
            source.ontologyVersion(), source.contractHash(), source.confidence(),
            attributes, source.attributeConflicts(), source.description(),
            source.keywords(), source.weight(), source.sourceChunkIds(),
            source.filePaths(), projectionVersion, source.updatedAt(), sourceWatermark,
            source.tombstone(), true, source.documentScoped(), source.documentIds()
        );
    }

    /**
     * Minimal payload used when the edge has no stored projection to park. The row is a normal
     * projection shape so every backend can persist it, but it is never readable: the dirty flag
     * makes readers bypass it.
     */
    public static RelationEdgeProjection marker(
        String workspaceId,
        String edgeId,
        Reason reason,
        long sourceWatermark,
        long projectionVersion,
        Instant at
    ) {
        return payloadFreeMarker(workspaceId, edgeId, reason, sourceWatermark, projectionVersion, at, false);
    }

    /**
     * Tombstone-shaped marker used to restore an incident-only edge at its captured fence. A live
     * shape would resurface through {@code find}/{@code findAll} as an edge with empty endpoints
     * once the incident is cleared.
     */
    public static RelationEdgeProjection tombstoneMarker(
        String workspaceId,
        String edgeId,
        Reason reason,
        long sourceWatermark,
        long projectionVersion,
        Instant at
    ) {
        return payloadFreeMarker(workspaceId, edgeId, reason, sourceWatermark, projectionVersion, at, true);
    }

    private static RelationEdgeProjection payloadFreeMarker(
        String workspaceId,
        String edgeId,
        Reason reason,
        long sourceWatermark,
        long projectionVersion,
        Instant at,
        boolean tombstone
    ) {
        return new RelationEdgeProjection(
            edgeId, workspaceId, "", Directionality.DIRECTED, "", "",
            List.of(), null, null, TimeKind.STATE, java.util.Set.of(), TimePrecision.UNKNOWN,
            false, EdgeStatus.ACTIVE, List.of(), null, null, 0.0d,
            Map.of(REASON_ATTRIBUTE, Objects.requireNonNull(reason, "reason").name()),
            List.of(), null, null, 0.0d, List.of(), List.of(),
            projectionVersion, Objects.requireNonNull(at, "at"), sourceWatermark,
            tombstone, true, false, List.of()
        );
    }
}
