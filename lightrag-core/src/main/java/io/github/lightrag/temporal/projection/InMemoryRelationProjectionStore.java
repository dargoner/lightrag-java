package io.github.lightrag.temporal.projection;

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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * In-memory projection read model, intended for tests and demos only. Deletes keep the fencing
 * key as a tombstone so late upserts cannot resurrect removed edges.
 *
 * <p>Writes are serialized by {@code synchronized}, so the store truthfully reports level A within
 * one JVM; it is explicitly not a production capability declaration.</p>
 */
public final class InMemoryRelationProjectionStore implements RelationProjectionStore {

    private static final ProjectionCapability CAPABILITY = ProjectionCapability.levelA(
        "in-memory",
        "test/demo only: the A-level guarantee is per JVM and does not survive a restart"
    );

    private final ProjectionCapability capability;
    private final Map<String, Map<String, RelationEdgeProjection>> live = new HashMap<>();
    private final Map<String, Map<String, long[]>> keys = new HashMap<>();
    private final Map<String, Map<String, Instant>> tombstonedAt = new HashMap<>();
    /**
     * Incidents are kept apart from the projection payload so neither a conditional write nor an
     * unconditional rebuild can clear them by replacing the row content. Only
     * {@link #clearProjectionIncident} removes one, and callers reach it after the recovery barrier
     * approved the new revision.
     */
    private final Map<String, Map<String, ProjectionIncident>> incidents = new HashMap<>();
    /**
     * Monotonic quarantine transition counter. It advances whenever the set of quarantined edges
     * may change, so a read can tell whether a quarantine started and ended while it held a
     * captured payload.
     */
    private final Map<String, Long> quarantineRevisions = new HashMap<>();

    public InMemoryRelationProjectionStore() {
        this(CAPABILITY);
    }

    /**
     * Test-only constructor that lets a scenario declare the capability it exercises. The storage
     * behaviour does not change: only the reported level does, so a test can drive the
     * single-writer paths of callers that branch on the descriptor.
     */
    InMemoryRelationProjectionStore(ProjectionCapability capability) {
        this.capability = Objects.requireNonNull(capability, "capability");
    }

    @Override
    public synchronized void save(RelationEdgeProjection projection) {
        live.computeIfAbsent(projection.workspaceId(), ignored -> new HashMap<>())
            .put(projection.edgeId(), projection);
        keys.computeIfAbsent(projection.workspaceId(), ignored -> new HashMap<>())
            .put(projection.edgeId(), key(projection.sourceWatermark(), projection.projectionVersion()));
        tombstonedAt.computeIfPresent(projection.workspaceId(), (ignored, entries) -> {
            entries.remove(projection.edgeId());
            return entries;
        });
        if (projection.projectionDirty()) {
            bumpQuarantineRevision(projection.workspaceId());
            incidents.computeIfAbsent(projection.workspaceId(), ignored -> new HashMap<>())
                .merge(
                    projection.edgeId(),
                    ProjectionIncident.from(projection),
                    ProjectionIncident::stricter
                );
        }
    }

    @Override
    public synchronized ProjectionWriteResult saveIfNewer(RelationEdgeProjection projection) {
        long[] stored = storedKey0(projection.workspaceId(), projection.edgeId());
        if (!isNewer(projection.sourceWatermark(), projection.projectionVersion(), stored)) {
            return new ProjectionWriteResult(false, stored[1]);
        }
        ProjectionIncident incident = incident0(projection.workspaceId(), projection.edgeId());
        RelationEdgeProjection value = incident != null && !projection.projectionDirty()
            // A conditional write must not clear an incident: the row that caused it is still
            // untrusted until a verified recovery explicitly replaces it.
            ? ProjectionIncident.dirtyCopy(
                projection,
                incident.reason(),
                projection.sourceWatermark(),
                projection.projectionVersion()
            )
            : projection;
        save(value);
        return new ProjectionWriteResult(true, value.projectionVersion());
    }

    @Override
    public synchronized void delete(String workspaceId, String edgeId, long projectionVersion, Instant at) {
        delete(workspaceId, edgeId, 0L, projectionVersion, at);
    }

    @Override
    public synchronized void delete(
        String workspaceId,
        String edgeId,
        long sourceWatermark,
        long projectionVersion,
        Instant at
    ) {
        long[] stored = storedKey0(workspaceId, edgeId);
        if (!isNewer(sourceWatermark, projectionVersion, stored)) {
            return;
        }
        live.computeIfPresent(workspaceId, (ignored, entries) -> {
            entries.remove(edgeId);
            return entries;
        });
        keys.computeIfAbsent(workspaceId, ignored -> new HashMap<>())
            .put(edgeId, key(sourceWatermark, projectionVersion));
        tombstonedAt.computeIfAbsent(workspaceId, ignored -> new HashMap<>()).put(edgeId, at);
        // A delete never clears an incident: the edge may still receive a delayed write, so only
        // an explicit verified recovery may make it readable again.
    }

    @Override
    public synchronized Optional<RelationEdgeProjection> find(String workspaceId, String edgeId) {
        RelationEdgeProjection stored = live.getOrDefault(workspaceId, Map.of()).get(edgeId);
        return stored == null || stored.tombstone() ? Optional.empty() : Optional.of(stored);
    }

    @Override
    public synchronized List<RelationEdgeProjection> findAll(String workspaceId) {
        List<RelationEdgeProjection> result = new ArrayList<>();
        for (RelationEdgeProjection projection : live.getOrDefault(workspaceId, Map.of()).values()) {
            if (!projection.tombstone()) {
                result.add(projection);
            }
        }
        result.sort(Comparator.comparing(RelationEdgeProjection::edgeId));
        return List.copyOf(result);
    }

    /**
     * Exposes tombstones as fence-only revisions, mirroring the graph stores: a snapshot must be
     * able to restore the fence a delete actually reached instead of inferring one from an
     * incident token that may carry an older observation.
     */
    @Override
    public synchronized List<RelationEdgeProjection> findAllIncludingTombstones(String workspaceId) {
        Map<String, RelationEdgeProjection> liveEntries = live.getOrDefault(workspaceId, Map.of());
        // A restored tombstone payload lives in {@code live} and is no longer in
        // {@code tombstonedAt}, so it has to be read from there; otherwise a second capture would
        // drop the fence again and the next restore would tombstone the edge at the maximum fence.
        List<RelationEdgeProjection> result = new ArrayList<>(liveEntries.values());
        for (Map.Entry<String, Instant> entry : tombstonedAt.getOrDefault(workspaceId, Map.of()).entrySet()) {
            if (liveEntries.containsKey(entry.getKey())) {
                continue;
            }
            long[] stored = storedKey0(workspaceId, entry.getKey());
            if (stored == null) {
                continue;
            }
            result.add(tombstonePayload(
                workspaceId, entry.getKey(), stored[0], stored[1], entry.getValue()
            ));
        }
        result.sort(Comparator.comparing(RelationEdgeProjection::edgeId));
        return List.copyOf(result);
    }

    private static RelationEdgeProjection tombstonePayload(
        String workspaceId,
        String edgeId,
        long sourceWatermark,
        long projectionVersion,
        Instant at
    ) {
        return new RelationEdgeProjection(
            edgeId, workspaceId, "", Directionality.DIRECTED, "", "",
            List.of(), null, null, TimeKind.STATE, java.util.Set.of(), TimePrecision.UNKNOWN,
            false, EdgeStatus.ACTIVE, List.of(), null, null, 0.0d,
            Map.of(), List.of(), null, null, 0.0d, List.of(), List.of(),
            projectionVersion, at, sourceWatermark, true, false, false, List.of()
        );
    }

    @Override
    public synchronized Optional<StoredKey> storedKey(String workspaceId, String edgeId) {
        long[] stored = storedKey0(workspaceId, edgeId);
        return stored == null
            ? Optional.empty()
            : Optional.of(new StoredKey(stored[0], stored[1]));
    }

    @Override
    public synchronized Map<String, Long> versions(String workspaceId) {
        Map<String, Long> result = new HashMap<>();
        keys.getOrDefault(workspaceId, Map.of())
            .forEach((edgeId, stored) -> result.put(edgeId, stored[1]));
        return Map.copyOf(result);
    }

    @Override
    public synchronized List<ProjectionIncident> projectionIncidents(String workspaceId) {
        return List.copyOf(incidents.getOrDefault(workspaceId, Map.of()).values());
    }

    @Override
    public synchronized boolean hasProjectionIncidents(String workspaceId) {
        return !incidents.getOrDefault(workspaceId, Map.of()).isEmpty();
    }

    @Override
    public synchronized boolean hasProjectionIncident(String workspaceId, String edgeId) {
        return incidents.getOrDefault(workspaceId, Map.of()).containsKey(edgeId);
    }

    /**
     * Records the incident without reading and rewriting the stored payload: a racing rebuild would
     * otherwise be overwritten with the stale content of the pre-read. Every observation gets a
     * distinct time, so a recovery that validated the previous record cannot clear this one.
     */
    @Override
    public synchronized boolean recordProjectionIncident(
        String workspaceId,
        String edgeId,
        ProjectionIncident.Reason reason,
        long sourceWatermark,
        long projectionVersion,
        Instant at
    ) {
        long[] stored = storedKey0(workspaceId, edgeId);
        ProjectionIncident existing = incident0(workspaceId, edgeId);
        Instant recordedAt = at;
        if (existing != null && !recordedAt.isAfter(existing.recordedAt())) {
            recordedAt = existing.recordedAt().plusMillis(1);
        }
        bumpQuarantineRevision(workspaceId);
        ProjectionIncident incident = new ProjectionIncident(
            workspaceId,
            edgeId,
            reason,
            Math.max(sourceWatermark, stored == null ? 0L : stored[0]),
            Math.max(projectionVersion, stored == null ? 0L : stored[1]),
            recordedAt
        );
        incidents.computeIfAbsent(workspaceId, ignored -> new HashMap<>())
            .merge(edgeId, incident, ProjectionIncident::stricter);
        return true;
    }

    @Override
    public synchronized boolean clearProjectionIncident(
        String workspaceId,
        String edgeId,
        ProjectionIncident expected
    ) {
        Objects.requireNonNull(expected, "expected");
        Map<String, ProjectionIncident> entries = incidents.get(workspaceId);
        if (entries == null) {
            return true;
        }
        ProjectionIncident stored = entries.get(edgeId);
        if (stored == null) {
            return true;
        }
        if (!ProjectionIncident.matches(stored, expected)) {
            return false;
        }
        bumpQuarantineRevision(workspaceId);
        entries.remove(edgeId);
        return true;
    }

    @Override
    public synchronized long quarantineRevision(String workspaceId) {
        return quarantineRevisions.getOrDefault(workspaceId, 0L);
    }

    private void bumpQuarantineRevision(String workspaceId) {
        quarantineRevisions.merge(workspaceId, 1L, Long::sum);
    }

    @Override
    public ProjectionCapability capability() {
        return capability;
    }

    public synchronized Map<String, Instant> tombstones(String workspaceId) {
        return Map.copyOf(tombstonedAt.getOrDefault(workspaceId, Map.of()));
    }

    private long[] storedKey0(String workspaceId, String edgeId) {
        return keys.getOrDefault(workspaceId, Map.of()).get(edgeId);
    }

    private ProjectionIncident incident0(String workspaceId, String edgeId) {
        return incidents.getOrDefault(workspaceId, Map.of()).get(edgeId);
    }

    private static boolean isNewer(long watermark, long version, long[] stored) {
        if (stored == null) {
            return true;
        }
        return watermark > stored[0] || (watermark == stored[0] && version > stored[1]);
    }

    private static long[] key(long sourceWatermark, long projectionVersion) {
        return new long[]{sourceWatermark, projectionVersion};
    }
}
