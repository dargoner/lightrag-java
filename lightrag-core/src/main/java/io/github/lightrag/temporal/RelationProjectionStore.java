package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Read model access used by the projector and graph view.
 */
public interface RelationProjectionStore {

    void save(RelationEdgeProjection projection);

    void delete(String workspaceId, String edgeId, long projectionVersion, Instant at);

    java.util.Optional<RelationEdgeProjection> find(String workspaceId, String edgeId);

    List<RelationEdgeProjection> findAll(String workspaceId);

    record ProjectionWriteResult(boolean accepted, long currentProjectionVersion) {
    }

    /**
     * Conditional write: implementations must persist only when the incoming version is newer and
     * report acceptance truthfully. Inheriting a no-op acceptance would let the projector retire an
     * outbox event whose payload was never applied.
     */
    ProjectionWriteResult saveIfNewer(RelationEdgeProjection projection);

    Map<String, Long> versions(String workspaceId);
}
