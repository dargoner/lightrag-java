package io.github.lightrag.temporal.projection;

import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.RelationProjectionStore;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * In-memory projection read model. Deletes keep the version key as a tombstone so late upserts
 * cannot resurrect removed edges.
 */
public final class InMemoryRelationProjectionStore implements RelationProjectionStore {

    private final Map<String, Map<String, RelationEdgeProjection>> live = new HashMap<>();
    private final Map<String, Map<String, Long>> versions = new HashMap<>();
    private final Map<String, Map<String, Instant>> tombstonedAt = new HashMap<>();

    @Override
    public synchronized void save(RelationEdgeProjection projection) {
        live.computeIfAbsent(projection.workspaceId(), ignored -> new HashMap<>())
            .put(projection.edgeId(), projection);
        versions.computeIfAbsent(projection.workspaceId(), ignored -> new HashMap<>())
            .put(projection.edgeId(), projection.projectionVersion());
    }

    @Override
    public synchronized ProjectionWriteResult saveIfNewer(RelationEdgeProjection projection) {
        long stored = storedVersion(projection.workspaceId(), projection.edgeId());
        if (projection.projectionVersion() <= stored) {
            return new ProjectionWriteResult(false, stored);
        }
        live.computeIfAbsent(projection.workspaceId(), ignored -> new HashMap<>())
            .put(projection.edgeId(), projection);
        versions.computeIfAbsent(projection.workspaceId(), ignored -> new HashMap<>())
            .put(projection.edgeId(), projection.projectionVersion());
        tombstonedAt.computeIfPresent(projection.workspaceId(), (ignored, entries) -> {
            entries.remove(projection.edgeId());
            return entries;
        });
        return new ProjectionWriteResult(true, projection.projectionVersion());
    }

    @Override
    public synchronized void delete(String workspaceId, String edgeId, long projectionVersion, Instant at) {
        long stored = storedVersion(workspaceId, edgeId);
        if (projectionVersion <= stored) {
            return;
        }
        live.computeIfPresent(workspaceId, (ignored, entries) -> {
            entries.remove(edgeId);
            return entries;
        });
        versions.computeIfAbsent(workspaceId, ignored -> new HashMap<>()).put(edgeId, projectionVersion);
        tombstonedAt.computeIfAbsent(workspaceId, ignored -> new HashMap<>()).put(edgeId, at);
    }

    @Override
    public synchronized Optional<RelationEdgeProjection> find(String workspaceId, String edgeId) {
        return Optional.ofNullable(live.getOrDefault(workspaceId, Map.of()).get(edgeId));
    }

    @Override
    public synchronized List<RelationEdgeProjection> findAll(String workspaceId) {
        List<RelationEdgeProjection> result = new ArrayList<>(live.getOrDefault(workspaceId, Map.of()).values());
        result.sort(Comparator.comparing(RelationEdgeProjection::edgeId));
        return List.copyOf(result);
    }

    @Override
    public synchronized Map<String, Long> versions(String workspaceId) {
        return Map.copyOf(versions.getOrDefault(workspaceId, Map.of()));
    }

    public synchronized Map<String, Instant> tombstones(String workspaceId) {
        return Map.copyOf(tombstonedAt.getOrDefault(workspaceId, Map.of()));
    }

    private long storedVersion(String workspaceId, String edgeId) {
        return versions.getOrDefault(workspaceId, Map.of()).getOrDefault(edgeId, 0L);
    }
}
