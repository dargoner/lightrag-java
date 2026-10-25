package io.github.lightrag.storage.falkordb;

import com.falkordb.Graph;
import com.falkordb.graph_entities.GraphEntity;
import com.falkordb.graph_entities.Node;
import io.github.lightrag.exception.StorageException;
import io.github.lightrag.storage.temporal.AbstractTemporalProjectionStore;
import io.github.lightrag.storage.temporal.ProjectionVersionKey;
import io.github.lightrag.storage.temporal.StoredProjection;
import io.github.lightrag.storage.temporal.TemporalEdgeCodec;
import io.github.lightrag.storage.temporal.TemporalProjectionGraphPort;
import io.github.lightrag.temporal.ProjectionCapability;
import io.github.lightrag.temporal.ProjectionIncident;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.RelationProjectionStore;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Temporal projection on FalkorDB. The guard node owns the complete §9.3 payload and the stable
 * {@code TEMPORAL_RELATION} edge mirrors topology between the existing {@code base} vertices.
 *
 * <p>The conditional guard query rejects older revisions and tombstones retain the fencing key, so
 * this store declares capability A. FalkorDB has no cross-statement transaction, which means the
 * guard and the topology mirror can diverge on failure; the guard remains the authoritative read
 * model and a single projection writer is still recommended.</p>
 */
public final class FalkorDbTemporalProjectionStore extends AbstractTemporalProjectionStore {

    public static final String GUARD_LABEL = "TemporalEdgeVersion";
    public static final String RELATION_TYPE = "TEMPORAL_RELATION";
    /** Separate namespace so a guard overwrite or tombstone cannot erase a recorded incident. */
    public static final String INCIDENT_LABEL = "TemporalEdgeIncident";

    private static final String CONDITIONAL_GUARD =
        "MERGE (guard:" + GUARD_LABEL + " {scopedId: $guardScopedId})\n"
            + "ON CREATE SET guard.workspaceId = $workspaceId,\n"
            + "              guard.edgeId = $edgeId,\n"
            + "              guard.sourceWatermark = -1,\n"
            + "              guard.projectionVersion = -1\n"
            + "WITH guard\n"
            + "WHERE guard.sourceWatermark < $sourceWatermark\n"
            + "   OR (guard.sourceWatermark = $sourceWatermark\n"
            + "       AND guard.projectionVersion < $projectionVersion)\n"
            + "SET guard += $properties\n"
            + "RETURN guard.projectionVersion AS projectionVersion";

    /**
     * One statement so two concurrent observations cannot both read the old reason and let the
     * later delete-downgrade overwrite a lost-lease requirement. Cypher evaluates the fence cases
     * before the reason is replaced. Equal reasons keep the stored fence, matching
     * {@link ProjectionIncident#stricter}, while the observation time always moves forward so a
     * clear validated against the previous record fails.
     */
    private static final String WRITE_INCIDENT =
        "MERGE (incident:" + INCIDENT_LABEL + " {scopedId: $scopedId})\n"
            + "SET incident.recordedAtMs = CASE WHEN incident.recordedAtMs >= $recordedAtMs\n"
            + "        THEN incident.recordedAtMs + 1 ELSE $recordedAtMs END,\n"
            + "    incident.workspaceId = $workspaceId,\n"
            + "    incident.edgeId = $edgeId,\n"
            + "    incident.sourceWatermark = CASE\n"
            + "        WHEN incident.reason = $reason THEN incident.sourceWatermark\n"
            + "        WHEN incident.reason = 'LEASE_LOST' THEN incident.sourceWatermark\n"
            + "        ELSE $sourceWatermark END,\n"
            + "    incident.projectionVersion = CASE\n"
            + "        WHEN incident.reason = $reason THEN incident.projectionVersion\n"
            + "        WHEN incident.reason = 'LEASE_LOST' THEN incident.projectionVersion\n"
            + "        ELSE $projectionVersion END,\n"
            + "    incident.reason = CASE WHEN incident.reason = 'LEASE_LOST'\n"
            + "        THEN incident.reason ELSE $reason END";

    /** Removes only the validated identity so a concurrent stricter record survives. */
    private static final String CLEAR_INCIDENT =
        "MATCH (incident:" + INCIDENT_LABEL + " {scopedId: $scopedId})\n"
            + "WHERE incident.reason = $reason\n"
            + "  AND incident.sourceWatermark = $sourceWatermark\n"
            + "  AND incident.projectionVersion = $projectionVersion\n"
            + "  AND incident.recordedAtMs = $recordedAtMs\n"
            + "DELETE incident";

    private static final String HAS_INCIDENT_BY_SCOPED_ID =
        "MATCH (incident:" + INCIDENT_LABEL + " {scopedId: $scopedId}) RETURN incident LIMIT 1";

    /**
     * Monotonic quarantine transition counter. FalkorDB has no cross-statement transaction, so the
     * bump is issued before the incident write or clear: over-invalidation is harmless, while a
     * missed bump would let a full quarantine cycle hide inside one read.
     */
    public static final String QUARANTINE_REVISION_LABEL = "TemporalQuarantineRevision";

    private static final String ENSURE_QUARANTINE_REVISION =
        "MERGE (state:" + QUARANTINE_REVISION_LABEL + " {workspaceId: $workspaceId})\n"
            + "ON CREATE SET state.revision = 0";

    /**
     * FalkorDB rejects uniqueness constraints, so a duplicate counter cannot be ruled out by the
     * schema. The server serializes queries, and bumping every matching node keeps the maximum
     * monotonic even if one already exists; the reader samples that maximum.
     */
    private static final String BUMP_QUARANTINE_REVISION =
        "MATCH (state:" + QUARANTINE_REVISION_LABEL + " {workspaceId: $workspaceId})\n"
            + "SET state.revision = coalesce(state.revision, 0) + 1";

    private static final String READ_QUARANTINE_REVISION =
        "MATCH (state:" + QUARANTINE_REVISION_LABEL + " {workspaceId: $workspaceId})\n"
            + "RETURN max(state.revision)";

    private static final ProjectionCapability CAPABILITY = ProjectionCapability.levelA(
        "falkordb",
        "conditional guard and retained tombstone; FalkorDB has no cross-statement transaction, so "
            + "the guard and the TEMPORAL_RELATION mirror may diverge on failure"
    );

    public static ProjectionCapability capabilityDescriptor() {
        return CAPABILITY;
    }

    private final Graph graph;
    private final String workspaceId;

    public FalkorDbTemporalProjectionStore(Graph graph, String workspaceId) {
        super(CAPABILITY);
        this.graph = Objects.requireNonNull(graph, "graph");
        this.workspaceId = Objects.requireNonNull(workspaceId, "workspaceId");
    }

    @Override
    protected TemporalProjectionGraphPort port() {
        return new Port();
    }

    private final class Port implements TemporalProjectionGraphPort {

        @Override
        public Optional<StoredProjection> load(String requestedWorkspaceId, String edgeId) {
            var result = query(
                "MATCH (guard:" + GUARD_LABEL + " {workspaceId: $workspaceId, edgeId: $edgeId})\n"
                    + "RETURN guard LIMIT 1",
                Map.of("workspaceId", requestedWorkspaceId, "edgeId", edgeId)
            );
            var records = result.iterator();
            if (!records.hasNext()) {
                return Optional.empty();
            }
            return Optional.of(StoredProjection.fromProperties(
                requestedWorkspaceId, nodeProperties(records.next().getValue(0))
            ));
        }

        @Override
        public List<StoredProjection> loadAll(String requestedWorkspaceId) {
            var result = query(
                "MATCH (guard:" + GUARD_LABEL + " {workspaceId: $workspaceId}) RETURN guard",
                Map.of("workspaceId", requestedWorkspaceId)
            );
            List<StoredProjection> stored = new ArrayList<>();
            for (var record : result) {
                stored.add(StoredProjection.fromProperties(
                    requestedWorkspaceId, nodeProperties(record.getValue(0))
                ));
            }
            return List.copyOf(stored);
        }

        @Override
        public void write(RelationEdgeProjection projection) {
            Objects.requireNonNull(projection, "projection");
            if (projection.tombstone()) {
                applyUnconditionalTombstone(
                    projection.workspaceId(),
                    projection.edgeId(),
                    new ProjectionVersionKey(projection.sourceWatermark(), projection.projectionVersion()),
                    projection.updatedAt()
                );
                return;
            }
            Map<String, Object> properties = properties(projection);
            query(
                "MERGE (guard:" + GUARD_LABEL + " {scopedId: $guardScopedId})\n"
                    + "SET guard += $properties",
                Map.of("guardScopedId", guardScopedId(projection.workspaceId(), projection.edgeId()),
                    "properties", properties)
            );
            syncPhysicalEdge(projection);
        }

        @Override
        public RelationProjectionStore.ProjectionWriteResult writeIfNewer(RelationEdgeProjection projection) {
            Objects.requireNonNull(projection, "projection");
            if (projection.tombstone()) {
                boolean accepted = applyTombstone(
                    projection.workspaceId(),
                    projection.edgeId(),
                    new ProjectionVersionKey(projection.sourceWatermark(), projection.projectionVersion()),
                    projection.updatedAt()
                );
                return new RelationProjectionStore.ProjectionWriteResult(
                    accepted, projection.projectionVersion());
            }
            var result = query(
                CONDITIONAL_GUARD,
                Map.of(
                    "guardScopedId", guardScopedId(projection.workspaceId(), projection.edgeId()),
                    "workspaceId", projection.workspaceId(),
                    "edgeId", projection.edgeId(),
                    "sourceWatermark", projection.sourceWatermark(),
                    "projectionVersion", projection.projectionVersion(),
                    "properties", properties(projection)
                )
            );
            boolean accepted = result.size() > 0;
            if (accepted) {
                syncPhysicalEdge(projection);
            }
            long current = accepted ? projection.projectionVersion() : currentVersion(projection);
            return new RelationProjectionStore.ProjectionWriteResult(accepted, current);
        }

        @Override
        public boolean tombstoneIfNewer(
            String requestedWorkspaceId,
            String edgeId,
            ProjectionVersionKey key,
            Instant at
        ) {
            return applyTombstone(requestedWorkspaceId, edgeId, key, at);
        }

        @Override
        public void writeIncident(ProjectionIncident incident) {
            bumpQuarantineRevision(incident.workspaceId());
            query(
                WRITE_INCIDENT,
                Map.of(
                    "scopedId", incidentScopedId(incident.workspaceId(), incident.edgeId()),
                    "workspaceId", incident.workspaceId(),
                    "edgeId", incident.edgeId(),
                    "reason", incident.reason().name(),
                    "sourceWatermark", incident.sourceWatermark(),
                    "projectionVersion", incident.projectionVersion(),
                    "recordedAtMs", incident.recordedAt().toEpochMilli()
                )
            );
        }

        @Override
        public List<ProjectionIncident> loadIncidents(String requestedWorkspaceId) {
            var result = query(
                "MATCH (incident:" + INCIDENT_LABEL + " {workspaceId: $workspaceId}) RETURN incident",
                Map.of("workspaceId", requestedWorkspaceId)
            );
            List<ProjectionIncident> incidents = new ArrayList<>();
            for (var record : result) {
                Map<String, Object> properties = nodeProperties(record.getValue(0));
                incidents.add(new ProjectionIncident(
                    requestedWorkspaceId,
                    text(properties.get("edgeId")),
                    ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL.name()
                        .equals(String.valueOf(properties.get("reason")))
                        ? ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL
                        : ProjectionIncident.Reason.LEASE_LOST,
                    number(properties.get("sourceWatermark")),
                    number(properties.get("projectionVersion")),
                    Instant.ofEpochMilli(number(properties.get("recordedAtMs")))
                ));
            }
            return List.copyOf(incidents);
        }

        @Override
        public boolean hasIncident(String requestedWorkspaceId) {
            return query(
                "MATCH (incident:" + INCIDENT_LABEL + " {workspaceId: $workspaceId}) "
                    + "RETURN incident LIMIT 1",
                Map.of("workspaceId", requestedWorkspaceId)
            ).size() > 0;
        }

        @Override
        public boolean hasIncident(String requestedWorkspaceId, String edgeId) {
            return query(
                "MATCH (incident:" + INCIDENT_LABEL
                    + " {workspaceId: $workspaceId, edgeId: $edgeId}) RETURN incident LIMIT 1",
                Map.of("workspaceId", requestedWorkspaceId, "edgeId", edgeId)
            ).size() > 0;
        }

        @Override
        public boolean clearIncident(
            String requestedWorkspaceId,
            String edgeId,
            ProjectionIncident expected
        ) {
            String scopedId = incidentScopedId(requestedWorkspaceId, edgeId);
            bumpQuarantineRevision(requestedWorkspaceId);
            query(
                CLEAR_INCIDENT,
                Map.of(
                    "scopedId", scopedId,
                    "reason", expected.reason().name(),
                    "sourceWatermark", expected.sourceWatermark(),
                    "projectionVersion", expected.projectionVersion(),
                    "recordedAtMs", expected.recordedAt().toEpochMilli()
                )
            );
            // FalkorDB has no transactional delete-with-result; a concurrent stricter record has a
            // different identity, so reporting what remains keeps the caller fail-closed.
            return query(HAS_INCIDENT_BY_SCOPED_ID, Map.of("scopedId", scopedId)).size() == 0;
        }

        @Override
        public long quarantineRevision(String requestedWorkspaceId) {
            var result = query(
                READ_QUARANTINE_REVISION,
                Map.of("workspaceId", requestedWorkspaceId)
            );
            for (var record : result) {
                return number(record.getValue(0));
            }
            return 0L;
        }
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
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

    private static String incidentScopedId(String workspaceId, String edgeId) {
        return workspaceId + '\u0000' + edgeId + "\u0000#incident";
    }

    private boolean applyTombstone(
        String requestedWorkspaceId,
        String edgeId,
        ProjectionVersionKey key,
        Instant at
    ) {
        Map<String, Object> properties = new LinkedHashMap<>(
            TemporalEdgeCodec.tombstoneProperties(
                requestedWorkspaceId, edgeId, key.sourceWatermark(), key.projectionVersion(), at
            )
        );
        String guardScopedId = guardScopedId(requestedWorkspaceId, edgeId);
        properties.put("scopedId", guardScopedId);
        var result = query(
            CONDITIONAL_GUARD,
            Map.of(
                "guardScopedId", guardScopedId,
                "workspaceId", requestedWorkspaceId,
                "edgeId", edgeId,
                "sourceWatermark", key.sourceWatermark(),
                "projectionVersion", key.projectionVersion(),
                "properties", properties
            )
        );
        if (result.size() == 0) {
            return false;
        }
        query(
            "MATCH ()-[edge:" + RELATION_TYPE + " {scopedId: $scopedId}]-() DELETE edge",
            Map.of("scopedId", guardScopedId)
        );
        return true;
    }

    /**
     * Restore replays tombstones unconditionally: the marker was captured at the snapshot's fence
     * and must replace whatever a populated store holds, including a newer live revision.
     */
    private void applyUnconditionalTombstone(
        String requestedWorkspaceId,
        String edgeId,
        ProjectionVersionKey key,
        Instant at
    ) {
        Map<String, Object> properties = new LinkedHashMap<>(
            TemporalEdgeCodec.tombstoneProperties(
                requestedWorkspaceId, edgeId, key.sourceWatermark(), key.projectionVersion(), at
            )
        );
        String guardScopedId = guardScopedId(requestedWorkspaceId, edgeId);
        properties.put("scopedId", guardScopedId);
        query(
            "MERGE (guard:" + GUARD_LABEL + " {scopedId: $guardScopedId})\n"
                + "SET guard += $properties",
            Map.of("guardScopedId", guardScopedId, "properties", properties)
        );
        query(
            "MATCH ()-[edge:" + RELATION_TYPE + " {scopedId: $scopedId}]-() DELETE edge",
            Map.of("scopedId", guardScopedId)
        );
    }

    private void syncPhysicalEdge(RelationEdgeProjection projection) {
        String relationScopedId = guardScopedId(projection.workspaceId(), projection.edgeId());
        query(
            "MATCH ()-[edge:" + RELATION_TYPE + " {scopedId: $scopedId}]-() DELETE edge",
            Map.of("scopedId", relationScopedId)
        );
        var result = query(
            "MERGE (source:base {entity_id: $srcId})\n"
                + "MERGE (target:base {entity_id: $tgtId})\n"
                + "CREATE (source)-[edge:" + RELATION_TYPE + "]->(target)\n"
                + "SET edge += $properties\n"
                + "SET edge.scopedId = $scopedId\n"
                + "RETURN edge",
            Map.of(
                "srcId", projection.srcId(),
                "tgtId", projection.tgtId(),
                "scopedId", relationScopedId,
                "properties", properties(projection)
            )
        );
        if (result.size() == 0) {
            throw new StorageException("FalkorDB temporal edge mirror write produced no relationship");
        }
    }

    private long currentVersion(RelationEdgeProjection projection) {
        var result = query(
            "MATCH (guard:" + GUARD_LABEL + " {scopedId: $scopedId}) "
                + "RETURN guard.projectionVersion AS projectionVersion",
            Map.of("scopedId", guardScopedId(projection.workspaceId(), projection.edgeId()))
        );
        var records = result.iterator();
        if (!records.hasNext()) {
            return 0L;
        }
        Object value = records.next().getValue(0);
        return value instanceof Number number ? number.longValue() : 0L;
    }

    private Map<String, Object> properties(RelationEdgeProjection projection) {
        Map<String, Object> properties = new LinkedHashMap<>(TemporalEdgeCodec.toProperties(projection));
        properties.put("scopedId", guardScopedId(projection.workspaceId(), projection.edgeId()));
        return properties;
    }

    private com.falkordb.ResultSet query(String cypher, Map<String, Object> parameters) {
        try {
            return graph.query(cypher, parameters);
        } catch (RuntimeException exception) {
            throw new StorageException("FalkorDB temporal projection query failed: " + workspaceId, exception);
        }
    }

    private void bumpQuarantineRevision(String requestedWorkspaceId) {
        query(ENSURE_QUARANTINE_REVISION, Map.of("workspaceId", requestedWorkspaceId));
        query(BUMP_QUARANTINE_REVISION, Map.of("workspaceId", requestedWorkspaceId));
    }

    private static String guardScopedId(String workspaceId, String edgeId) {
        return TemporalEdgeCodec.scopedId(workspaceId, edgeId);
    }

    private static Map<String, Object> nodeProperties(Object value) {
        if (!(value instanceof Node node)) {
            throw new StorageException("FalkorDB returned a non-node temporal guard: " + value);
        }
        Map<String, Object> properties = new LinkedHashMap<>();
        for (String name : ((GraphEntity) node).getEntityPropertyNames()) {
            var property = ((GraphEntity) node).getProperty(name);
            properties.put(name, property == null ? null : property.getValue());
        }
        return properties;
    }
}
