package io.github.lightrag.storage.temporal;

import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.EdgeStatus;
import io.github.lightrag.temporal.ProjectionCapability;
import io.github.lightrag.temporal.ProjectionIncident;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.RelationProjectionStore;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Storage-independent implementation of the projection read model. The port supplies the native
 * conditional write; this class applies the shared rules: tombstones are invisible to reads,
 * version maps include tombstones, and every write is fenced by the lexicographic
 * {@code (sourceWatermark, projectionVersion)} key.
 */
public abstract class AbstractTemporalProjectionStore implements RelationProjectionStore {

    private final ProjectionCapability capability;

    protected AbstractTemporalProjectionStore(ProjectionCapability capability) {
        this.capability = Objects.requireNonNull(capability, "capability");
    }

    protected abstract TemporalProjectionGraphPort port();

    @Override
    public final ProjectionCapability capability() {
        return capability;
    }

    @Override
    public final void save(RelationEdgeProjection projection) {
        Objects.requireNonNull(projection, "projection");
        quarantineDirtyPayload(projection);
        port().write(projection);
    }

    @Override
    public final ProjectionWriteResult saveIfNewer(RelationEdgeProjection projection) {
        Objects.requireNonNull(projection, "projection");
        // Incidents live outside the projection payload, so a conditional write never has to
        // re-read and re-apply an incident the statement cannot see atomically.
        quarantineDirtyPayload(projection);
        return port().writeIfNewer(projection);
    }

    /**
     * A dirty payload carries an untrusted observation, and the payload write may replace or
     * tombstone a row that still held the evidence. Register the incident first so importing a
     * dirty projection cannot leave the edge readable once a later clean write replaces it.
     */
    private void quarantineDirtyPayload(RelationEdgeProjection projection) {
        if (projection.projectionDirty()) {
            port().writeIncident(ProjectionIncident.from(projection));
        }
    }

    @Override
    public final void delete(String workspaceId, String edgeId, long projectionVersion, Instant at) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(edgeId, "edgeId");
        Objects.requireNonNull(at, "at");
        // Version-only fencing: keep the stored watermark so the tombstone stays comparable with
        // later projections of the same edge instead of losing against a higher watermark.
        long sourceWatermark = port().load(workspaceId, edgeId)
            .map(StoredProjection::key)
            .map(ProjectionVersionKey::sourceWatermark)
            .orElse(0L);
        delete(workspaceId, edgeId, sourceWatermark, projectionVersion, at);
    }

    @Override
    public final void delete(
        String workspaceId,
        String edgeId,
        long sourceWatermark,
        long projectionVersion,
        Instant at
    ) {
        port().tombstoneIfNewer(
            Objects.requireNonNull(workspaceId, "workspaceId"),
            Objects.requireNonNull(edgeId, "edgeId"),
            new ProjectionVersionKey(sourceWatermark, projectionVersion),
            Objects.requireNonNull(at, "at")
        );
    }

    @Override
    public final Optional<RelationEdgeProjection> find(String workspaceId, String edgeId) {
        return port().load(
                Objects.requireNonNull(workspaceId, "workspaceId"),
                Objects.requireNonNull(edgeId, "edgeId")
            )
            .filter(stored -> !stored.tombstone())
            .map(StoredProjection::projection);
    }

    @Override
    public final List<RelationEdgeProjection> findAll(String workspaceId) {
        List<RelationEdgeProjection> result = new ArrayList<>();
        for (StoredProjection stored : port().loadAll(Objects.requireNonNull(workspaceId, "workspaceId"))) {
            if (!stored.tombstone()) {
                result.add(stored.projection());
            }
        }
        result.sort(Comparator.comparing(RelationEdgeProjection::edgeId));
        return List.copyOf(result);
    }

    @Override
    public final List<RelationEdgeProjection> findAllIncludingTombstones(String workspaceId) {
        List<RelationEdgeProjection> result = new ArrayList<>();
        for (StoredProjection stored : port().loadAll(Objects.requireNonNull(workspaceId, "workspaceId"))) {
            // Graph tombstones keep only the fence; expose it as a tombstone revision so callers can
            // see the edge without resurrecting it.
            result.add(stored.tombstone() ? tombstonePayload(workspaceId, stored) : stored.projection());
        }
        result.sort(Comparator.comparing(RelationEdgeProjection::edgeId));
        return List.copyOf(result);
    }

    /*
     * Incidents are stored by the port in their own namespace (dedicated node/tag/table) instead of
     * inside the guard payload. A conditional write, an unconditional rebuild and a tombstone all
     * replace the guard wholesale, so parking the incident there would let any of them erase a
     * concurrent incident; only clearProjectionIncident may remove one.
     */
    @Override
    public final List<ProjectionIncident> projectionIncidents(String workspaceId) {
        return port().loadIncidents(Objects.requireNonNull(workspaceId, "workspaceId"));
    }

    @Override
    public final boolean hasProjectionIncidents(String workspaceId) {
        return port().hasIncident(Objects.requireNonNull(workspaceId, "workspaceId"));
    }

    @Override
    public final boolean hasProjectionIncident(String workspaceId, String edgeId) {
        return port().hasIncident(
            Objects.requireNonNull(workspaceId, "workspaceId"),
            Objects.requireNonNull(edgeId, "edgeId")
        );
    }

    @Override
    public final long quarantineRevision(String workspaceId) {
        return port().quarantineRevision(Objects.requireNonNull(workspaceId, "workspaceId"));
    }

    @Override
    public final boolean recordProjectionIncident(
        String workspaceId,
        String edgeId,
        ProjectionIncident.Reason reason,
        long sourceWatermark,
        long projectionVersion,
        Instant at
    ) {
        port().writeIncident(new ProjectionIncident(
            Objects.requireNonNull(workspaceId, "workspaceId"),
            Objects.requireNonNull(edgeId, "edgeId"),
            Objects.requireNonNull(reason, "reason"),
            sourceWatermark,
            projectionVersion,
            Objects.requireNonNull(at, "at")
        ));
        return true;
    }

    @Override
    public final boolean clearProjectionIncident(
        String workspaceId,
        String edgeId,
        ProjectionIncident expected
    ) {
        return port().clearIncident(
            Objects.requireNonNull(workspaceId, "workspaceId"),
            Objects.requireNonNull(edgeId, "edgeId"),
            Objects.requireNonNull(expected, "expected")
        );
    }

    @Override
    public final Optional<StoredKey> storedKey(String workspaceId, String edgeId) {
        return port().load(
                Objects.requireNonNull(workspaceId, "workspaceId"),
                Objects.requireNonNull(edgeId, "edgeId")
            )
            .map(stored -> new StoredKey(
                stored.key().sourceWatermark(), stored.key().projectionVersion()));
    }

    @Override
    public final Map<String, Long> versions(String workspaceId) {
        Map<String, Long> versions = new LinkedHashMap<>();
        for (StoredProjection stored : port().loadAll(Objects.requireNonNull(workspaceId, "workspaceId"))) {
            versions.put(stored.edgeId(), stored.key().projectionVersion());
        }
        return Map.copyOf(versions);
    }

    /** Shared write result helper: the currently visible version is 0 when nothing is stored. */
    protected static ProjectionWriteResult accepted(RelationEdgeProjection projection) {
        return new ProjectionWriteResult(true, projection.projectionVersion());
    }

    protected static ProjectionWriteResult rejected(long currentProjectionVersion) {
        return new ProjectionWriteResult(false, currentProjectionVersion);
    }

    private static RelationEdgeProjection tombstonePayload(String workspaceId, StoredProjection stored) {
        return new RelationEdgeProjection(
            stored.edgeId(), workspaceId, "", Directionality.DIRECTED, "", "",
            List.of(), null, null, TimeKind.STATE, java.util.Set.of(), TimePrecision.UNKNOWN,
            false, EdgeStatus.ACTIVE, List.of(), null, null, 0.0d,
            Map.of(), List.of(), null, null, 0.0d, List.of(), List.of(),
            stored.key().projectionVersion(), stored.updatedAt(), stored.key().sourceWatermark(),
            true, false, false, List.of()
        );
    }
}
