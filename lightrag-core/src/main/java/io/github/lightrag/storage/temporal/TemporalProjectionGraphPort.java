package io.github.lightrag.storage.temporal;

import io.github.lightrag.temporal.ProjectionIncident;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.RelationProjectionStore;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Minimal backend-facing surface used by {@link AbstractTemporalProjectionStore}. A port owns the
 * native data model (guard node plus stable physical relation, table row, or tag/edge) and must
 * report conditional-write acceptance truthfully.
 */
public interface TemporalProjectionGraphPort {

    /** Reads one revision including tombstones, or empty when the edge was never written. */
    Optional<StoredProjection> load(String workspaceId, String edgeId);

    /** Reads every revision in the workspace, including tombstones, ordered by edge id. */
    List<StoredProjection> loadAll(String workspaceId);

    /** Unconditional write used by {@code save}; must also clear a previous tombstone. */
    void write(RelationEdgeProjection projection);

    /**
     * Conditional write keyed on {@code (sourceWatermark, projectionVersion)}. Returns whether the
     * incoming revision was persisted and the currently visible projection version.
     */
    RelationProjectionStore.ProjectionWriteResult writeIfNewer(RelationEdgeProjection projection);

    /**
     * Conditional tombstone keyed on {@code (sourceWatermark, projectionVersion)}. The guard must
     * retain the key so a late, older upsert is rejected after the physical edge is removed.
     */
    boolean tombstoneIfNewer(
        String workspaceId,
        String edgeId,
        ProjectionVersionKey key,
        Instant at
    );

    /**
     * Persists an incident in a namespace that guard writes and tombstones never touch. The write
     * must be monotonic for the edge: recording the same or an older observation may not replace a
     * stricter recovery requirement.
     */
    void writeIncident(ProjectionIncident incident);

    List<ProjectionIncident> loadIncidents(String workspaceId);

    boolean hasIncident(String workspaceId);

    boolean hasIncident(String workspaceId, String edgeId);

    /**
     * Removes the incident after an explicit verified recovery. The removal is conditional on the
     * validated token: an observation recorded after it must survive and make this call report
     * {@code false}, because it may have arrived after the caller validated. Stores that keep one
     * record per observation (NebulaGraph) remove every observation the token covers.
     *
     * @return {@code true} when no incident remains for the edge
     */
    boolean clearIncident(String workspaceId, String edgeId, ProjectionIncident expected);

    /**
     * Monotonic revision of the workspace's incident transitions. The backend must persist it
     * durably and advance it whenever the incident registry of the workspace may change, before
     * the change becomes visible. See {@code RelationProjectionStore#quarantineRevision}.
     */
    long quarantineRevision(String workspaceId);
}
