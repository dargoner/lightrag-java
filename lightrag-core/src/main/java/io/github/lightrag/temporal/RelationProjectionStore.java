package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Read model access used by the projector and graph view.
 */
public interface RelationProjectionStore {

    void save(RelationEdgeProjection projection);

    /**
     * Deletes with the full fencing key. Implementations that can compare both components must
     * override this method; the default keeps source-compatibility for stores that only fence by
     * {@code projectionVersion}.
     */
    default void delete(
        String workspaceId,
        String edgeId,
        long sourceWatermark,
        long projectionVersion,
        Instant at
    ) {
        delete(workspaceId, edgeId, projectionVersion, at);
    }

    void delete(String workspaceId, String edgeId, long projectionVersion, Instant at);

    java.util.Optional<RelationEdgeProjection> find(String workspaceId, String edgeId);

    List<RelationEdgeProjection> findAll(String workspaceId);

    /**
     * Reads every stored revision, including tombstones. Stores that retain a tombstone payload
     * override this so an incident parked on a deleted edge is still discoverable after a restart.
     */
    default List<RelationEdgeProjection> findAllIncludingTombstones(String workspaceId) {
        return findAll(workspaceId);
    }

    /**
     * Returns the durable incidents of a workspace. The default derives them from dirty rows,
     * including tombstone payloads when the store exposes them; stores with a dedicated incident
     * record should override it.
     */
    default List<ProjectionIncident> projectionIncidents(String workspaceId) {
        java.util.List<ProjectionIncident> incidents = new java.util.ArrayList<>();
        for (RelationEdgeProjection projection : findAllIncludingTombstones(workspaceId)) {
            if (projection.projectionDirty()) {
                incidents.add(ProjectionIncident.from(projection));
            }
        }
        return java.util.List.copyOf(incidents);
    }

    /**
     * Cheap check used on the read path. Implementations should override it with an existence
     * query: materializing every incident would make each graph read scan the whole workspace.
     */
    default boolean hasProjectionIncidents(String workspaceId) {
        return !projectionIncidents(workspaceId).isEmpty();
    }

    /**
     * Exact-row check used by {@code edgeView}: the edge may be served from a projection that is
     * clean in its payload while an incident recorded separately still forbids reading it.
     */
    default boolean hasProjectionIncident(String workspaceId, String edgeId) {
        for (ProjectionIncident incident : projectionIncidents(workspaceId)) {
            if (incident.edgeId().equals(edgeId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Removes the durable incident after an explicit, verified recovery approved by
     * {@code ProjectionRecoveryBarrier}. Ordinary saves, conditional writes and deletes must never
     * clear an incident.
     *
     * <p>The removal is conditional on the validated identity: a concurrent observation may upgrade
     * the reason or move the fence, and that newer record must survive a clear approved for the
     * older one. Implementations must compare the stored reason and fence atomically with the
     * delete.</p>
     *
     * @return {@code true} when no incident remains for the edge; {@code false} when a mismatching
     *     incident survived and the edge must stay blocked
     */
    boolean clearProjectionIncident(String workspaceId, String edgeId, ProjectionIncident expected);

    /**
     * Durably marks an edge as untrusted even when no projection row exists. The default parks a
     * payload-free marker at the supplied fence, raising it above a stored tombstone so the marker
     * does not regress the delete fence.
     *
     * @return {@code false} when the store cannot persist an incident without a projection payload
     */
    default boolean recordProjectionIncident(
        String workspaceId,
        String edgeId,
        ProjectionIncident.Reason reason,
        long sourceWatermark,
        long projectionVersion,
        Instant at
    ) {
        java.util.Objects.requireNonNull(workspaceId, "workspaceId");
        java.util.Objects.requireNonNull(edgeId, "edgeId");
        java.util.Objects.requireNonNull(reason, "reason");
        java.util.Objects.requireNonNull(at, "at");
        java.util.Optional<RelationEdgeProjection> existing = find(workspaceId, edgeId);
        java.util.Optional<StoredKey> stored = storedKey(workspaceId, edgeId);
        long watermark = Math.max(
            sourceWatermark,
            existing.map(RelationEdgeProjection::sourceWatermark)
                .or(() -> stored.map(StoredKey::sourceWatermark))
                .orElse(0L)
        );
        long version = Math.max(
            projectionVersion,
            existing.map(RelationEdgeProjection::projectionVersion)
                .or(() -> stored.map(StoredKey::projectionVersion))
                .orElse(0L)
        );
        RelationEdgeProjection marker = existing
            .map(projection -> ProjectionIncident.dirtyCopy(projection, reason, watermark, version))
            .orElseGet(() -> ProjectionIncident.marker(workspaceId, edgeId, reason, watermark, version, at));
        save(marker);
        return true;
    }

    /**
     * Replaces the durable incident registry with the captured one. Restoring a workspace must not
     * leave an incident that the snapshot did not contain, and incidents of edges without a live
     * projection row still have to be restored.
     */
    default void replaceIncidents(String workspaceId, List<ProjectionIncident> incidents) {
        java.util.Objects.requireNonNull(workspaceId, "workspaceId");
        java.util.Objects.requireNonNull(incidents, "incidents");
        for (ProjectionIncident incident : incidents) {
            if (!workspaceId.equals(incident.workspaceId())) {
                throw new IllegalArgumentException(
                    "incident workspace '" + incident.workspaceId()
                        + "' does not match restore workspace '" + workspaceId + "'"
                );
            }
        }
        for (ProjectionIncident existing : projectionIncidents(workspaceId)) {
            clearProjectionIncident(workspaceId, existing.edgeId(), existing);
        }
        for (ProjectionIncident incident : incidents) {
            recordProjectionIncident(
                workspaceId,
                incident.edgeId(),
                incident.reason(),
                incident.sourceWatermark(),
                incident.projectionVersion(),
                incident.recordedAt()
            );
        }
    }

    /**
     * Replaces the workspace read model with captured projections. Edges that are present in the
     * store but absent from the snapshot are tombstoned with the maximum fence so a later replay
     * cannot resurrect them.
     */
    default void replaceAll(String workspaceId, List<RelationEdgeProjection> projections) {
        java.util.Set<String> captured = new java.util.HashSet<>();
        for (RelationEdgeProjection projection : projections) {
            captured.add(projection.edgeId());
            save(projection);
        }
        Instant now = Instant.now();
        for (Map.Entry<String, Long> entry : versions(workspaceId).entrySet()) {
            if (captured.contains(entry.getKey())) {
                continue;
            }
            delete(workspaceId, entry.getKey(), Long.MAX_VALUE, Long.MAX_VALUE, now);
        }
    }

    record ProjectionWriteResult(boolean accepted, long currentProjectionVersion) {
    }

    /**
     * Conditional write: implementations must persist only when the incoming version is newer and
     * report acceptance truthfully. Inheriting a no-op acceptance would let the projector retire an
     * outbox event whose payload was never applied.
     */
    ProjectionWriteResult saveIfNewer(RelationEdgeProjection projection);

    Map<String, Long> versions(String workspaceId);

    /** Full conditional-write fence, including tombstoned edges. */
    record StoredKey(long sourceWatermark, long projectionVersion) {
    }

    /**
     * Returns the stored fence for an edge, including tombstones. Callers must not infer the
     * watermark from the projection version: they are independent counters.
     */
    default java.util.Optional<StoredKey> storedKey(String workspaceId, String edgeId) {
        return find(workspaceId, edgeId)
            .map(projection -> new StoredKey(
                projection.sourceWatermark(), projection.projectionVersion()));
    }

    /**
     * Monotonic revision of this store's quarantine transitions: recording or clearing an
     * incident, and importing a dirty payload.
     *
     * <p>Readers bracket a payload read with two samples and only trust the captured payload when
     * the revision did not move. The value must be durable and visible to every process: a
     * quarantine that starts and ends entirely between two samples is otherwise invisible, and a
     * payload captured inside that window was never validated. Implementations must advance the
     * revision in the same atomic write as the transition, or at the latest before it becomes
     * visible, so a clear can never be observed ahead of its revision bump.</p>
     */
    long quarantineRevision(String workspaceId);

    /**
     * Declares the remote write guarantees of this store. The conservative default is level C so a
     * new adapter never silently inherits a promise it has not implemented.
     */
    default ProjectionCapability capability() {
        return ProjectionCapability.levelC(
            getClass().getSimpleName(),
            "store did not declare a projection capability; assuming single-writer-only semantics"
        );
    }
}
