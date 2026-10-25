package io.github.lightrag.storage.neo4j;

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
import org.neo4j.driver.Driver;
import org.neo4j.driver.Record;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.TransactionContext;
import org.neo4j.driver.Value;
import org.neo4j.driver.Values;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Predicate-level temporal projection store on a Bolt/Cypher engine (Neo4j and Memgraph).
 *
 * <p>Every edge identity owns one {@code TemporalEdgeVersion} guard node keyed by
 * {@code workspace\u0000edgeId}. The guard holds the complete §9.3 property set and is the only
 * source of truth for reads and fencing. A stable {@code TEMPORAL_RELATION} relationship mirrors
 * the topology so graph-native traversal keeps working; it always carries {@code relationType} as a
 * property and never introduces a label per predicate.</p>
 *
 * <p>Conditional writes use one Cypher statement that merges the guard and filters on the stored
 * {@code (sourceWatermark, projectionVersion)} before applying the payload, so two concurrent
 * writers cannot both accept an outdated revision in a single transaction.</p>
 */
public final class CypherTemporalProjectionStore extends AbstractTemporalProjectionStore {

    public static final String GUARD_LABEL = "TemporalEdgeVersion";
    public static final String RELATION_TYPE = "TEMPORAL_RELATION";
    public static final String ENTITY_LABEL = "Entity";
    /** Separate namespace so guard writes and tombstones can never erase a recorded incident. */
    public static final String INCIDENT_LABEL = "TemporalEdgeIncident";

    private static final String READ_ONE =
        "MATCH (guard:" + GUARD_LABEL + " {workspaceId: $workspaceId, edgeId: $edgeId})\n"
            + "RETURN properties(guard) AS props LIMIT 1";

    private static final String READ_ALL =
        "MATCH (guard:" + GUARD_LABEL + " {workspaceId: $workspaceId})\n"
            + "RETURN properties(guard) AS props ORDER BY guard.edgeId ASC";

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
            + "SET guard = $properties\n"
            + "SET guard.scopedId = $guardScopedId\n"
            + "RETURN guard.projectionVersion AS projectionVersion";

    private static final String CURRENT_GUARD =
        "MATCH (guard:" + GUARD_LABEL + " {scopedId: $guardScopedId})\n"
            + "RETURN guard.projectionVersion AS projectionVersion";

    /**
     * Records an incident without touching the guard node. The reason is monotonic: once an edge
     * needs the full level-C barrier a later delete-downgrade may not relax it to a rebuild. The
     * observation time always moves forward, so a recovery that validated the previous record
     * cannot clear a lease loss registered while it was in flight.
     */
    private static final String WRITE_INCIDENT =
        "MERGE (incident:" + INCIDENT_LABEL + " {scopedId: $scopedId})\n"
            + "SET incident.recordedAtMs = CASE WHEN incident.recordedAtMs >= $recordedAtMs\n"
            + "        THEN incident.recordedAtMs + 1 ELSE $recordedAtMs END,\n"
            + "    incident.workspaceId = $workspaceId,\n"
            + "    incident.edgeId = $edgeId,\n"
            + "    incident.sourceWatermark = CASE\n"
            + "        WHEN incident.reason = 'LEASE_LOST' AND $reason <> 'LEASE_LOST'\n"
            + "        THEN incident.sourceWatermark ELSE $sourceWatermark END,\n"
            + "    incident.projectionVersion = CASE\n"
            + "        WHEN incident.reason = 'LEASE_LOST' AND $reason <> 'LEASE_LOST'\n"
            + "        THEN incident.projectionVersion ELSE $projectionVersion END,\n"
            + "    incident.reason = CASE WHEN incident.reason = 'LEASE_LOST'\n"
            + "        THEN incident.reason ELSE $reason END";

    private static final String READ_INCIDENTS =
        "MATCH (incident:" + INCIDENT_LABEL + " {workspaceId: $workspaceId})\n"
            + "RETURN properties(incident) AS props ORDER BY incident.edgeId ASC";

    private static final String HAS_INCIDENT =
        "MATCH (incident:" + INCIDENT_LABEL
            + " {workspaceId: $workspaceId, edgeId: $edgeId}) RETURN 1 LIMIT 1";

    private static final String HAS_ANY_INCIDENT =
        "MATCH (incident:" + INCIDENT_LABEL
            + " {workspaceId: $workspaceId}) RETURN 1 LIMIT 1";

    /**
     * Removes only the validated observation. A concurrent observation that upgraded the reason,
     * moved the fence or was recorded later keeps a different identity and survives the delete.
     */
    private static final String CLEAR_INCIDENT =
        "MATCH (incident:" + INCIDENT_LABEL + " {scopedId: $scopedId})\n"
            + "WHERE incident.reason = $reason\n"
            + "  AND incident.sourceWatermark = $sourceWatermark\n"
            + "  AND incident.projectionVersion = $projectionVersion\n"
            + "  AND incident.recordedAtMs = $recordedAtMs\n"
            + "DELETE incident";

    private static final String HAS_INCIDENT_BY_SCOPED_ID =
        "MATCH (incident:" + INCIDENT_LABEL + " {scopedId: $scopedId}) RETURN 1 LIMIT 1";

    /**
     * Monotonic quarantine transition counter. It lives in its own label so guard rewrites and
     * incident clears cannot reset it; every incident write and clear bumps it in the same write
     * transaction as the transition.
     */
    public static final String QUARANTINE_REVISION_LABEL = "LightRagTemporalQuarantineRevision";

    private static final String ENSURE_QUARANTINE_REVISION =
        "MERGE (state:" + QUARANTINE_REVISION_LABEL + " {workspaceId: $workspaceId})\n"
            + "ON CREATE SET state.revision = 0";

    /**
     * Bumps every counter node for the workspace, not just one. The uniqueness constraint makes a
     * single node the norm, but without it (an engine or bootstrap that predates the constraint)
     * concurrent first writes can leave duplicates; incrementing all of them keeps the maximum
     * monotonic so a reader sampling the maximum can never miss a transition.
     */
    private static final String BUMP_QUARANTINE_REVISION =
        "MATCH (state:" + QUARANTINE_REVISION_LABEL + " {workspaceId: $workspaceId})\n"
            + "SET state.revision = coalesce(state.revision, 0) + 1";

    private static final String READ_QUARANTINE_REVISION =
        "MATCH (state:" + QUARANTINE_REVISION_LABEL + " {workspaceId: $workspaceId})\n"
            + "RETURN max(state.revision) AS revision";

    private static final String DELETE_PHYSICAL_EDGE =
        "MATCH ()-[edge:" + RELATION_TYPE + " {scopedId: $relationScopedId}]-()\n"
            + "DELETE edge";

    private static final String MERGE_PLACEHOLDERS =
        "MERGE (source:" + ENTITY_LABEL + " {scopedId: $sourceScopedId})\n"
            + "ON CREATE SET source.workspaceId = $workspaceId,\n"
            + "              source.id = $srcId,\n"
            + "              source.materialized = false,\n"
            + "              source.name = '',\n"
            + "              source.type = '',\n"
            + "              source.description = '',\n"
            + "              source.aliases = [],\n"
            + "              source.sourceChunkIds = [],\n"
            + "              source.filePath = '',\n"
            + "              source.attributes = '{}'\n"
            + "MERGE (target:" + ENTITY_LABEL + " {scopedId: $targetScopedId})\n"
            + "ON CREATE SET target.workspaceId = $workspaceId,\n"
            + "              target.id = $tgtId,\n"
            + "              target.materialized = false,\n"
            + "              target.name = '',\n"
            + "              target.type = '',\n"
            + "              target.description = '',\n"
            + "              target.aliases = [],\n"
            + "              target.sourceChunkIds = [],\n"
            + "              target.filePath = '',\n"
            + "              target.attributes = '{}'";

    private static final String CREATE_PHYSICAL_EDGE =
        "MATCH (source:" + ENTITY_LABEL + " {scopedId: $sourceScopedId})\n"
            + "MATCH (target:" + ENTITY_LABEL + " {scopedId: $targetScopedId})\n"
            + "CREATE (source)-[edge:" + RELATION_TYPE + "]->(target)\n"
            + "SET edge = $properties\n"
            + "SET edge.scopedId = $relationScopedId";

    private static final ProjectionCapability NEO4J_CAPABILITY = ProjectionCapability.levelA(
        "neo4j",
        "guard-node fencing and tombstones run in one write transaction; physical TEMPORAL_RELATION "
            + "is a mirror, reads use the guard node"
    );

    private static final ProjectionCapability MEMGRAPH_CAPABILITY = ProjectionCapability.levelA(
        "memgraph",
        "guard-node fencing and tombstones use Memgraph transactions; Memgraph cannot enforce a "
            + "relationship uniqueness constraint, so only the guard read model is strongly fenced"
    );

    public static ProjectionCapability neo4jCapability() {
        return NEO4J_CAPABILITY;
    }

    public static ProjectionCapability memgraphCapability() {
        return MEMGRAPH_CAPABILITY;
    }

    private final Driver driver;
    private final SessionConfig sessionConfig;
    private final String workspaceId;

    public CypherTemporalProjectionStore(
        Driver driver,
        SessionConfig sessionConfig,
        String workspaceId,
        ProjectionCapability capability
    ) {
        super(capability);
        this.driver = Objects.requireNonNull(driver, "driver");
        this.sessionConfig = Objects.requireNonNull(sessionConfig, "sessionConfig");
        this.workspaceId = Objects.requireNonNull(workspaceId, "workspaceId");
    }

    @Override
    protected TemporalProjectionGraphPort port() {
        return new Port();
    }

    private final class Port implements TemporalProjectionGraphPort {

        @Override
        public Optional<StoredProjection> load(String requestedWorkspaceId, String edgeId) {
            return inReadTransaction(tx -> {
                var result = tx.run(
                    READ_ONE,
                    Values.parameters("workspaceId", requestedWorkspaceId, "edgeId", edgeId)
                );
                if (!result.hasNext()) {
                    return Optional.empty();
                }
                return Optional.of(toStored(requestedWorkspaceId, result.next()));
            });
        }

        @Override
        public List<StoredProjection> loadAll(String requestedWorkspaceId) {
            return inReadTransaction(tx -> {
                var result = tx.run(READ_ALL, Values.parameters("workspaceId", requestedWorkspaceId));
                List<StoredProjection> stored = new ArrayList<>();
                while (result.hasNext()) {
                    stored.add(toStored(requestedWorkspaceId, result.next()));
                }
                return List.copyOf(stored);
            });
        }

        @Override
        public void write(RelationEdgeProjection projection) {
            Objects.requireNonNull(projection, "projection");
            if (projection.tombstone()) {
                applyTombstone(
                    projection.workspaceId(),
                    projection.edgeId(),
                    new ProjectionVersionKey(projection.sourceWatermark(), projection.projectionVersion()),
                    projection.updatedAt(),
                    false
                );
                return;
            }
            inWriteTransaction(tx -> {
                upsertGuardUnconditionally(tx, projection);
                syncPhysicalEdge(tx, projection);
                return null;
            });
        }

        @Override
        public RelationProjectionStore.ProjectionWriteResult writeIfNewer(RelationEdgeProjection projection) {
            Objects.requireNonNull(projection, "projection");
            if (projection.tombstone()) {
                boolean accepted = applyTombstone(
                    projection.workspaceId(),
                    projection.edgeId(),
                    new ProjectionVersionKey(projection.sourceWatermark(), projection.projectionVersion()),
                    projection.updatedAt(),
                    true
                );
                return new RelationProjectionStore.ProjectionWriteResult(
                    accepted, projection.projectionVersion());
            }
            return inWriteTransaction(tx -> {
                boolean accepted = conditionalGuard(tx, projection);
                long currentVersion = accepted ? projection.projectionVersion() : currentVersion(tx, projection);
                if (accepted) {
                    syncPhysicalEdge(tx, projection);
                }
                return new RelationProjectionStore.ProjectionWriteResult(accepted, currentVersion);
            });
        }

        @Override
        public boolean tombstoneIfNewer(
            String requestedWorkspaceId,
            String edgeId,
            ProjectionVersionKey key,
            Instant at
        ) {
            return applyTombstone(requestedWorkspaceId, edgeId, key, at, true);
        }

        @Override
        public void writeIncident(ProjectionIncident incident) {
            inWriteTransaction(tx -> {
                bumpQuarantineRevision(tx, incident.workspaceId());
                tx.run(
                    WRITE_INCIDENT,
                    Values.parameters(
                        "scopedId", incidentScopedId(incident.workspaceId(), incident.edgeId()),
                        "workspaceId", incident.workspaceId(),
                        "edgeId", incident.edgeId(),
                        "reason", incident.reason().name(),
                        "sourceWatermark", incident.sourceWatermark(),
                        "projectionVersion", incident.projectionVersion(),
                        "recordedAtMs", incident.recordedAt().toEpochMilli()
                    )
                ).consume();
                return null;
            });
        }

        @Override
        public List<ProjectionIncident> loadIncidents(String requestedWorkspaceId) {
            return inReadTransaction(tx -> {
                var result = tx.run(
                    READ_INCIDENTS, Values.parameters("workspaceId", requestedWorkspaceId)
                );
                List<ProjectionIncident> incidents = new ArrayList<>();
                while (result.hasNext()) {
                    incidents.add(toIncident(requestedWorkspaceId, result.next()));
                }
                return List.copyOf(incidents);
            });
        }

        @Override
        public boolean hasIncident(String requestedWorkspaceId) {
            return exists(HAS_ANY_INCIDENT, Map.of("workspaceId", requestedWorkspaceId));
        }

        @Override
        public boolean hasIncident(String requestedWorkspaceId, String edgeId) {
            return exists(
                HAS_INCIDENT,
                Map.of("workspaceId", requestedWorkspaceId, "edgeId", edgeId)
            );
        }

        @Override
        public boolean clearIncident(
            String requestedWorkspaceId,
            String edgeId,
            ProjectionIncident expected
        ) {
            String scopedId = incidentScopedId(requestedWorkspaceId, edgeId);
            return inWriteTransaction(tx -> {
                bumpQuarantineRevision(tx, requestedWorkspaceId);
                boolean deleted = tx.run(
                    CLEAR_INCIDENT,
                    Values.parameters(
                        "scopedId", scopedId,
                        "reason", expected.reason().name(),
                        "sourceWatermark", expected.sourceWatermark(),
                        "projectionVersion", expected.projectionVersion(),
                        "recordedAtMs", expected.recordedAt().toEpochMilli()
                    )
                ).consume().counters().nodesDeleted() > 0;
                if (deleted) {
                    return true;
                }
                var remaining = tx.run(
                    HAS_INCIDENT_BY_SCOPED_ID, Values.parameters("scopedId", scopedId)
                );
                boolean exists = remaining.hasNext();
                remaining.consume();
                return !exists;
            });
        }

        @Override
        public long quarantineRevision(String requestedWorkspaceId) {
            return inReadTransaction(tx -> {
                var result = tx.run(
                    READ_QUARANTINE_REVISION, Values.parameters("workspaceId", requestedWorkspaceId)
                );
                if (!result.hasNext()) {
                    return 0L;
                }
                var revision = result.next().get("revision");
                result.consume();
                return revision.isNull() ? 0L : revision.asLong();
            });
        }
    }

    private boolean exists(String query, Map<String, Object> parameters) {
        return inReadTransaction(tx -> {
            var result = tx.run(query, parameters);
            boolean found = result.hasNext();
            result.consume();
            return found;
        });
    }

    private void bumpQuarantineRevision(TransactionContext tx, String workspaceId) {
        tx.run(ENSURE_QUARANTINE_REVISION, Values.parameters("workspaceId", workspaceId)).consume();
        tx.run(BUMP_QUARANTINE_REVISION, Values.parameters("workspaceId", workspaceId)).consume();
    }

    private ProjectionIncident toIncident(String requestedWorkspaceId, Record record) {
        Map<String, Object> properties = new LinkedHashMap<>(record.get("props").asMap());
        return new ProjectionIncident(
            requestedWorkspaceId,
            string(properties.get("edgeId"), ""),
            incidentReason(properties.get("reason")),
            number(properties.get("sourceWatermark")),
            number(properties.get("projectionVersion")),
            instant(properties.get("recordedAtMs"))
        );
    }

    private static ProjectionIncident.Reason incidentReason(Object value) {
        return ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL.name().equals(String.valueOf(value))
            ? ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL
            : ProjectionIncident.Reason.LEASE_LOST;
    }

    private static String incidentScopedId(String workspaceId, String edgeId) {
        return workspaceId + '\u0000' + edgeId + "\u0000#incident";
    }

    private void upsertGuardUnconditionally(TransactionContext tx, RelationEdgeProjection projection) {
        Map<String, Object> properties = new LinkedHashMap<>(TemporalEdgeCodec.toProperties(projection));
        properties.put("scopedId", TemporalEdgeCodec.scopedId(projection.workspaceId(), projection.edgeId()));
        tx.run(
            "MERGE (guard:" + GUARD_LABEL + " {scopedId: $scopedId})\n"
                + "SET guard = $properties",
            Values.parameters("scopedId", properties.get("scopedId"), "properties", properties)
        ).consume();
    }

    private boolean conditionalGuard(TransactionContext tx, RelationEdgeProjection projection) {
        Map<String, Object> properties = new LinkedHashMap<>(TemporalEdgeCodec.toProperties(projection));
        String guardScopedId = TemporalEdgeCodec.scopedId(projection.workspaceId(), projection.edgeId());
        properties.put("scopedId", guardScopedId);
        var result = tx.run(
            CONDITIONAL_GUARD,
            Values.parameters(
                "guardScopedId", guardScopedId,
                "workspaceId", projection.workspaceId(),
                "edgeId", projection.edgeId(),
                "sourceWatermark", projection.sourceWatermark(),
                "projectionVersion", projection.projectionVersion(),
                "properties", properties
            )
        );
        boolean accepted = result.hasNext();
        result.consume();
        return accepted;
    }

    private void syncPhysicalEdge(TransactionContext tx, RelationEdgeProjection projection) {
        String relationScopedId = TemporalEdgeCodec.scopedId(projection.workspaceId(), projection.edgeId());
        tx.run(DELETE_PHYSICAL_EDGE, Values.parameters("relationScopedId", relationScopedId)).consume();
        tx.run(
            MERGE_PLACEHOLDERS,
            Values.parameters(
                "workspaceId", projection.workspaceId(),
                "sourceScopedId", scopedEntityId(projection.workspaceId(), projection.srcId()),
                "targetScopedId", scopedEntityId(projection.workspaceId(), projection.tgtId()),
                "srcId", projection.srcId(),
                "tgtId", projection.tgtId()
            )
        ).consume();
        Map<String, Object> properties = new LinkedHashMap<>(TemporalEdgeCodec.toProperties(projection));
        tx.run(
            CREATE_PHYSICAL_EDGE,
            Values.parameters(
                "sourceScopedId", scopedEntityId(projection.workspaceId(), projection.srcId()),
                "targetScopedId", scopedEntityId(projection.workspaceId(), projection.tgtId()),
                "relationScopedId", relationScopedId,
                "properties", properties
            )
        ).consume();
    }

    private boolean applyTombstone(
        String requestedWorkspaceId,
        String edgeId,
        ProjectionVersionKey key,
        Instant at,
        boolean conditional
    ) {
        String guardScopedId = TemporalEdgeCodec.scopedId(requestedWorkspaceId, edgeId);
        String relationScopedId = guardScopedId;
        Map<String, Object> properties = new LinkedHashMap<>(
            TemporalEdgeCodec.tombstoneProperties(
                requestedWorkspaceId, edgeId, key.sourceWatermark(), key.projectionVersion(), at
            )
        );
        properties.put("scopedId", guardScopedId);
        return inWriteTransaction(tx -> {
            boolean accepted;
            if (conditional) {
                accepted = conditionalTombstoneGuard(
                    tx, requestedWorkspaceId, edgeId, key, guardScopedId, properties
                );
            } else {
                tx.run(
                    "MERGE (guard:" + GUARD_LABEL + " {scopedId: $scopedId})\n"
                        + "SET guard = $properties",
                    Values.parameters("scopedId", guardScopedId, "properties", properties)
                ).consume();
                accepted = true;
            }
            if (accepted) {
                tx.run(DELETE_PHYSICAL_EDGE, Values.parameters("relationScopedId", relationScopedId)).consume();
            }
            return accepted;
        });
    }

    private boolean conditionalTombstoneGuard(
        TransactionContext tx,
        String requestedWorkspaceId,
        String edgeId,
        ProjectionVersionKey key,
        String guardScopedId,
        Map<String, Object> properties
    ) {
        var result = tx.run(
            CONDITIONAL_GUARD,
            Values.parameters(
                "guardScopedId", guardScopedId,
                "workspaceId", requestedWorkspaceId,
                "edgeId", edgeId,
                "sourceWatermark", key.sourceWatermark(),
                "projectionVersion", key.projectionVersion(),
                "properties", properties
            )
        );
        boolean accepted = result.hasNext();
        result.consume();
        return accepted;
    }

    private long currentVersion(TransactionContext tx, RelationEdgeProjection projection) {
        var result = tx.run(
            CURRENT_GUARD,
            Values.parameters("guardScopedId", TemporalEdgeCodec.scopedId(
                projection.workspaceId(), projection.edgeId()))
        );
        if (!result.hasNext()) {
            return 0L;
        }
        long version = result.next().get("projectionVersion").asLong(0L);
        result.consume();
        return version;
    }

    private StoredProjection toStored(String requestedWorkspaceId, Record record) {
        Map<String, Object> properties = new LinkedHashMap<>(record.get("props").asMap());
        boolean tombstone = Boolean.TRUE.equals(properties.get(TemporalEdgeCodec.PROPERTY_TOMBSTONE))
            || "true".equalsIgnoreCase(String.valueOf(properties.get(TemporalEdgeCodec.PROPERTY_TOMBSTONE)));
        long watermark = number(properties.get(TemporalEdgeCodec.PROPERTY_SOURCE_WATERMARK));
        long version = number(properties.get(TemporalEdgeCodec.PROPERTY_PROJECTION_VERSION));
        Instant updatedAt = instant(properties.get(TemporalEdgeCodec.PROPERTY_UPDATED_AT_MS));
        String edgeId = string(properties.get(TemporalEdgeCodec.PROPERTY_EDGE_ID), "");
        ProjectionVersionKey key = new ProjectionVersionKey(Math.max(0L, watermark), Math.max(0L, version));
        if (tombstone) {
            return StoredProjection.tombstone(requestedWorkspaceId, edgeId, key, updatedAt);
        }
        return StoredProjection.live(TemporalEdgeCodec.fromProperties(properties));
    }

    private <T> T inReadTransaction(java.util.function.Function<TransactionContext, T> work) {
        try (var session = driver.session(sessionConfig)) {
            return session.executeRead(work::apply);
        } catch (RuntimeException exception) {
            throw new StorageException("Temporal projection read failed", exception);
        }
    }

    private <T> T inWriteTransaction(java.util.function.Function<TransactionContext, T> work) {
        try (var session = driver.session(sessionConfig)) {
            return session.executeWrite(work::apply);
        } catch (RuntimeException exception) {
            throw new StorageException("Temporal projection write failed", exception);
        }
    }

    private static String scopedEntityId(String workspaceId, String entityId) {
        return workspaceId + ":" + entityId;
    }

    private static String string(Object value, String fallback) {
        return value == null ? fallback : String.valueOf(value);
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
