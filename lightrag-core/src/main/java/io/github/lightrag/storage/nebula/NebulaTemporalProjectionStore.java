package io.github.lightrag.storage.nebula;

import com.vesoft.nebula.client.graph.SessionPool;
import com.vesoft.nebula.client.graph.data.ResultSet;
import com.vesoft.nebula.client.graph.data.ValueWrapper;
import com.vesoft.nebula.client.graph.exception.AuthFailedException;
import com.vesoft.nebula.client.graph.exception.BindSpaceFailedException;
import com.vesoft.nebula.client.graph.exception.ClientServerIncompatibleException;
import com.vesoft.nebula.client.graph.exception.IOErrorException;
import com.vesoft.nebula.client.graph.exception.InvalidValueException;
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

import java.io.UnsupportedEncodingException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Temporal projection on NebulaGraph 3.x. nGQL has no atomic conditional UPDATE, so this store
 * declares capability C: it keeps a {@code temporal_edge_version} guard vertex as a local version
 * table, rejects stale writes by read-compare-write, retains tombstones, and mirrors topology with
 * the stable {@code temporal_relation} edge type.
 *
 * <p>Only one projection writer may be active. Conditional rejection is best effort; recovery after
 * a lost writer requires the process-isolation and remote-drain proof described by the plan before
 * the projection is rebuilt and reads are re-enabled.</p>
 */
public final class NebulaTemporalProjectionStore extends AbstractTemporalProjectionStore {

    public static final String GUARD_TAG = "temporal_edge_version";
    public static final String RELATION_TYPE = "temporal_relation";
    /** Separate tag: an {@code INSERT VERTEX} rebuilds a guard wholesale and would erase it. */
    public static final String INCIDENT_TAG = "temporal_edge_incident";
    /** Durable monotonic revision of quarantine transitions; never reset by a clear. */
    public static final String QUARANTINE_REVISION_TAG = "temporal_quarantine_revision";

    private static final String INCIDENT_COLUMNS =
        "workspace_id, edge_id, scoped_id, reason, source_watermark, projection_version, recorded_at_ms";

    private static final String VERTEX_COLUMNS =
        "workspace_id, edge_id, scoped_id, relation_type, directionality, src_id, tgt_id, status, "
            + "projection_version, source_watermark, tombstone, updated_at_ms, payload";

    private static final String EDGE_COLUMNS = VERTEX_COLUMNS;

    private static final ProjectionCapability CAPABILITY = ProjectionCapability.levelC(
        "nebula",
        "nGQL has no atomic conditional UPDATE; a local guard/version vertex rejects stale writes "
            + "with a single writer, but concurrent writers and in-flight old requests are not fenced"
    );

    public static ProjectionCapability capabilityDescriptor() {
        return CAPABILITY;
    }

    private final SessionPool pool;
    private final String workspaceId;

    public NebulaTemporalProjectionStore(SessionPool pool, String workspaceId) {
        super(CAPABILITY);
        this.pool = Objects.requireNonNull(pool, "pool");
        this.workspaceId = Objects.requireNonNull(workspaceId, "workspaceId");
    }

    @Override
    protected TemporalProjectionGraphPort port() {
        return new Port();
    }

    private final class Port implements TemporalProjectionGraphPort {

        @Override
        public Optional<StoredProjection> load(String requestedWorkspaceId, String edgeId) {
            var result = execute(
                "load temporal guard",
                "MATCH (v:" + GUARD_TAG + ") WHERE id(v) == "
                    + NebulaSupport.quoted(guardVid(requestedWorkspaceId, edgeId))
                    + " RETURN properties(v) AS props;"
            );
            if (result.rowsSize() == 0) {
                return Optional.empty();
            }
            return Optional.of(toStored(
                requestedWorkspaceId, propertyMap(result.rowValues(0).get("props"))
            ));
        }

        @Override
        public List<StoredProjection> loadAll(String requestedWorkspaceId) {
            // NebulaGraph requires tag-qualified access in WHERE; an unqualified property reads
            // back NULL on 3.x even when properties(v) contains it.
            var result = execute(
                "load temporal guards",
                "MATCH (v:" + GUARD_TAG + ") WHERE v." + GUARD_TAG + ".workspace_id == "
                    + NebulaSupport.quoted(requestedWorkspaceId)
                    + " RETURN properties(v) AS props;"
            );
            List<StoredProjection> stored = new ArrayList<>(result.rowsSize());
            for (var index = 0; index < result.rowsSize(); index++) {
                stored.add(toStored(
                    requestedWorkspaceId, propertyMap(result.rowValues(index).get("props"))
                ));
            }
            return List.copyOf(stored);
        }

        @Override
        public void write(RelationEdgeProjection projection) {
            Objects.requireNonNull(projection, "projection");
            writeGuard(projection);
            if (projection.tombstone()) {
                deletePhysicalEdge(projection.workspaceId(), projection.edgeId());
            } else {
                writePhysicalEdge(projection);
            }
        }

        @Override
        public RelationProjectionStore.ProjectionWriteResult writeIfNewer(RelationEdgeProjection projection) {
            Objects.requireNonNull(projection, "projection");
            ProjectionVersionKey incoming = new ProjectionVersionKey(
                projection.sourceWatermark(), projection.projectionVersion());
            Optional<StoredProjection> current = load(projection.workspaceId(), projection.edgeId());
            if (current.isPresent() && !incoming.isNewerThan(current.get().key())) {
                return new RelationProjectionStore.ProjectionWriteResult(
                    false, current.get().key().projectionVersion());
            }
            write(projection);
            return new RelationProjectionStore.ProjectionWriteResult(
                true, projection.projectionVersion());
        }

        @Override
        public boolean tombstoneIfNewer(
            String requestedWorkspaceId,
            String edgeId,
            ProjectionVersionKey key,
            Instant at
        ) {
            Optional<StoredProjection> current = load(requestedWorkspaceId, edgeId);
            if (current.isPresent() && !key.isNewerThan(current.get().key())) {
                return false;
            }
            writeGuard(requestedWorkspaceId, edgeId, key, at);
            deletePhysicalEdge(requestedWorkspaceId, edgeId);
            return true;
        }

        /**
         * nGQL has no atomic conditional upsert, so the whole observation identity is part of the
         * vertex id: a serialized writer advances {@code recorded_at_ms} past every stored
         * observation of the edge, so its re-observation is a distinct vertex and a clear validated
         * against an older identity cannot erase it. The read-then-write bump is not a concurrency
         * primitive: this is a level-C store, two writers observing at the same time may choose the
         * same identity, and writers must be serialized. Older observations of the same edge are
         * cleaned up by the validated clear.
         */
        @Override
        public void writeIncident(ProjectionIncident incident) {
            bumpQuarantineRevision(incident.workspaceId());
            long recordedAtMs = nextObservationMillis(
                incident.workspaceId(), incident.edgeId(), incident.recordedAt().toEpochMilli());
            execute(
                "write temporal incident",
                "INSERT VERTEX IF NOT EXISTS " + INCIDENT_TAG + "(" + INCIDENT_COLUMNS + ") VALUES "
                    + NebulaSupport.quoted(incidentVid(
                        incident.workspaceId(),
                        incident.edgeId(),
                        incident.reason(),
                        incident.sourceWatermark(),
                        incident.projectionVersion(),
                        recordedAtMs
                    )) + ":"
                    + tuple(
                        incident.workspaceId(),
                        incident.edgeId(),
                        TemporalEdgeCodec.scopedId(incident.workspaceId(), incident.edgeId()),
                        incident.reason().name(),
                        incident.sourceWatermark(),
                        incident.projectionVersion(),
                        recordedAtMs
                    )
                    + ";"
            );
        }

        @Override
        public List<ProjectionIncident> loadIncidents(String requestedWorkspaceId) {
            var result = execute(
                "load temporal incidents",
                "MATCH (v:" + INCIDENT_TAG + ") WHERE v." + INCIDENT_TAG + ".workspace_id == "
                    + NebulaSupport.quoted(requestedWorkspaceId)
                    + " RETURN properties(v) AS props;"
            );
            Map<String, ProjectionIncident> strongest = new LinkedHashMap<>();
            for (var index = 0; index < result.rowsSize(); index++) {
                ProjectionIncident incident = toIncident(
                    requestedWorkspaceId, propertyMap(result.rowValues(index).get("props"))
                );
                strongest.merge(incident.edgeId(), incident, NebulaTemporalProjectionStore::stronger);
            }
            return List.copyOf(strongest.values());
        }

        @Override
        public long quarantineRevision(String requestedWorkspaceId) {
            return readQuarantineRevision(requestedWorkspaceId);
        }

        @Override
        public boolean hasIncident(String requestedWorkspaceId) {
            var result = execute(
                "find temporal incidents",
                "MATCH (v:" + INCIDENT_TAG + ") WHERE v." + INCIDENT_TAG + ".workspace_id == "
                    + NebulaSupport.quoted(requestedWorkspaceId)
                    + " RETURN id(v) AS id LIMIT 1;"
            );
            return result.rowsSize() > 0;
        }

        @Override
        public boolean hasIncident(String requestedWorkspaceId, String edgeId) {
            var result = execute(
                "find temporal incident",
                "MATCH (v:" + INCIDENT_TAG + ") WHERE v." + INCIDENT_TAG + ".workspace_id == "
                    + NebulaSupport.quoted(requestedWorkspaceId)
                    + " AND v." + INCIDENT_TAG + ".edge_id == " + NebulaSupport.quoted(edgeId)
                    + " RETURN id(v) AS id LIMIT 1;"
            );
            return result.rowsSize() > 0;
        }

        @Override
        public boolean clearIncident(
            String requestedWorkspaceId,
            String edgeId,
            ProjectionIncident expected
        ) {
            // Bump before deleting: a reader that samples the revision around a payload read must
            // never observe the unblocked edge with the pre-clear number.
            bumpQuarantineRevision(requestedWorkspaceId);
            var result = execute(
                "load temporal incidents of edge",
                "MATCH (v:" + INCIDENT_TAG + ") WHERE v." + INCIDENT_TAG + ".workspace_id == "
                    + NebulaSupport.quoted(requestedWorkspaceId)
                    + " AND v." + INCIDENT_TAG + ".edge_id == " + NebulaSupport.quoted(edgeId)
                    + " RETURN properties(v) AS props;"
            );
            for (var index = 0; index < result.rowsSize(); index++) {
                ProjectionIncident stored = toIncident(
                    requestedWorkspaceId, propertyMap(result.rowValues(index).get("props"))
                );
                if (stored.recordedAt().isAfter(expected.recordedAt())) {
                    // A later observation is a different identity that the caller did not validate,
                    // even at the same fence or reason. It needs its own recovery.
                    continue;
                }
                execute(
                    "delete temporal incident",
                    "DELETE VERTEX " + NebulaSupport.quoted(incidentVid(
                        stored.workspaceId(),
                        stored.edgeId(),
                        stored.reason(),
                        stored.sourceWatermark(),
                        stored.projectionVersion(),
                        stored.recordedAt().toEpochMilli()
                    )) + ";"
                );
            }
            // Re-read so an incident that arrived after the first listing keeps the edge blocked.
            return !hasIncident(requestedWorkspaceId, edgeId);
        }
    }

    /**
     * Merges observations of one edge into the token a recovery validates. Reason precedence mirrors
     * {@link ProjectionIncident#stricter}; the fence is the greatest observation fence, independent
     * of which reason won, so a snapshot marker never restores below a tombstone the store already
     * reached. The observation time is always the latest write, so the clear can treat every older
     * observation of the edge as covered by the validated token.
     */
    private static ProjectionIncident stronger(ProjectionIncident first, ProjectionIncident second) {
        ProjectionIncident preferred = first.reason() == ProjectionIncident.Reason.LEASE_LOST
            ? first
            : second.reason() == ProjectionIncident.Reason.LEASE_LOST ? second : first;
        ProjectionIncident fence = compareFence(first, second) >= 0 ? first : second;
        Instant recordedAt = first.recordedAt().isBefore(second.recordedAt())
            ? second.recordedAt()
            : first.recordedAt();
        return new ProjectionIncident(
            preferred.workspaceId(),
            preferred.edgeId(),
            preferred.reason(),
            fence.sourceWatermark(),
            fence.projectionVersion(),
            recordedAt
        );
    }

    private static int compareFence(ProjectionIncident first, ProjectionIncident second) {
        int watermark = Long.compare(first.sourceWatermark(), second.sourceWatermark());
        return watermark != 0
            ? watermark
            : Long.compare(first.projectionVersion(), second.projectionVersion());
    }

    private static ProjectionIncident toIncident(String requestedWorkspaceId, Map<String, Object> properties) {
        return new ProjectionIncident(
            requestedWorkspaceId,
            text(properties.get("edge_id")),
            ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL.name()
                .equals(text(properties.get("reason")))
                ? ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL
                : ProjectionIncident.Reason.LEASE_LOST,
            number(properties.get("source_watermark")),
            number(properties.get("projection_version")),
            instant(properties.get("recorded_at_ms"))
        );
    }

    private static String incidentVid(
        String workspaceId,
        String edgeId,
        ProjectionIncident.Reason reason,
        long sourceWatermark,
        long projectionVersion,
        long recordedAtMs
    ) {
        return NebulaSupport.scopedVid(
            workspaceId,
            "temporal-incident\u0000" + edgeId + '\u0000' + reason.name()
                + '\u0000' + sourceWatermark + '\u0000' + projectionVersion
                + '\u0000' + recordedAtMs
        );
    }

    /**
     * Observation times must be strictly increasing per edge so a re-observation is a new
     * identity; comparing is read-then-write because nGQL has no atomic bump.
     */
    private long nextObservationMillis(String workspaceId, String edgeId, long requested) {
        var result = execute(
            "load observation times",
            "MATCH (v:" + INCIDENT_TAG + ") WHERE v." + INCIDENT_TAG + ".workspace_id == "
                + NebulaSupport.quoted(workspaceId)
                + " AND v." + INCIDENT_TAG + ".edge_id == " + NebulaSupport.quoted(edgeId)
                + " RETURN properties(v) AS props;"
        );
        long next = requested;
        for (var index = 0; index < result.rowsSize(); index++) {
            long stored = number(
                propertyMap(result.rowValues(index).get("props")).get("recorded_at_ms"));
            if (stored >= next) {
                next = stored + 1;
            }
        }
        return next;
    }

    private long readQuarantineRevision(String requestedWorkspaceId) {
        var result = execute(
            "load temporal quarantine revision",
            "MATCH (v:" + QUARANTINE_REVISION_TAG + ") WHERE id(v) == "
                + NebulaSupport.quoted(revisionVid(requestedWorkspaceId))
                + " RETURN v." + QUARANTINE_REVISION_TAG + ".revision AS revision;"
        );
        return result.rowsSize() == 0
            ? 0L
            : NebulaSupport.integer(
                result.rowValues(0).get("revision"), "temporal quarantine revision");
    }

    /**
     * nGQL has no atomic increment. Reading the value, then overwriting the same vertex is safe for
     * the fail-closed direction (a crash in between only leaves the old revision, before the
     * transition) but two concurrent bumpers can lose one increment; level C already requires a
     * single serialized writer for every temporal write.
     */
    private void bumpQuarantineRevision(String requestedWorkspaceId) {
        long next = readQuarantineRevision(requestedWorkspaceId) + 1L;
        execute(
            "write temporal quarantine revision",
            "INSERT VERTEX " + QUARANTINE_REVISION_TAG + "(workspace_id, revision) VALUES "
                + NebulaSupport.quoted(revisionVid(requestedWorkspaceId)) + ":"
                + tuple(requestedWorkspaceId, next) + ";"
        );
    }

    private static String revisionVid(String workspaceId) {
        return NebulaSupport.scopedVid(workspaceId, "temporal-quarantine-revision");
    }

    private void writeGuard(RelationEdgeProjection projection) {
        String payload = projection.tombstone() ? "" : TemporalEdgeCodec.toJson(projection);
        insertGuard(
            projection.workspaceId(),
            projection.edgeId(),
            projection.relationType(),
            projection.directionality().name(),
            projection.srcId(),
            projection.tgtId(),
            projection.status().name(),
            new ProjectionVersionKey(projection.sourceWatermark(), projection.projectionVersion()),
            projection.tombstone(),
            projection.updatedAt(),
            payload
        );
    }

    private void writeGuard(
        String requestedWorkspaceId,
        String edgeId,
        ProjectionVersionKey key,
        Instant at
    ) {
        insertGuard(
            requestedWorkspaceId, edgeId, "", "DIRECTED", "", "", "",
            key, true, at, ""
        );
    }

    private void insertGuard(
        String requestedWorkspaceId,
        String edgeId,
        String relationType,
        String directionality,
        String srcId,
        String tgtId,
        String status,
        ProjectionVersionKey key,
        boolean tombstone,
        Instant at,
        String payload
    ) {
        execute(
            "write temporal guard",
            "INSERT VERTEX " + GUARD_TAG + "(" + VERTEX_COLUMNS + ") VALUES "
                + NebulaSupport.quoted(guardVid(requestedWorkspaceId, edgeId)) + ":"
                + tuple(
                    requestedWorkspaceId,
                    edgeId,
                    TemporalEdgeCodec.scopedId(requestedWorkspaceId, edgeId),
                    relationType,
                    directionality,
                    srcId,
                    tgtId,
                    status,
                    key.projectionVersion(),
                    key.sourceWatermark(),
                    tombstone,
                    at.toEpochMilli(),
                    payload
                )
                + ";"
        );
    }

    private void writePhysicalEdge(RelationEdgeProjection projection) {
        String srcVid = NebulaSupport.scopedVid(projection.workspaceId(), projection.srcId());
        String tgtVid = NebulaSupport.scopedVid(projection.workspaceId(), projection.tgtId());
        execute(
            "project temporal endpoints",
            "INSERT VERTEX IF NOT EXISTS entity(entity_id, workspace_id, materialized) VALUES "
                + NebulaSupport.quoted(srcVid) + ":" + tuple(projection.srcId(), projection.workspaceId(), false)
                + (srcVid.equals(tgtVid)
                    ? ""
                    : "," + NebulaSupport.quoted(tgtVid) + ":"
                        + tuple(projection.tgtId(), projection.workspaceId(), false))
                + ";"
        );
        deletePhysicalEdge(projection.workspaceId(), projection.edgeId());
        // Distinct predicates between the same endpoints need distinct ranks; Nebula defaults the
        // rank to 0 and would otherwise overwrite the earlier physical edge.
        long rank = NebulaSupport.edgeRank(
            TemporalEdgeCodec.scopedId(projection.workspaceId(), projection.edgeId()));
        execute(
            "write temporal relation",
            "INSERT EDGE " + RELATION_TYPE + "(" + EDGE_COLUMNS + ") VALUES "
                + NebulaSupport.quoted(srcVid) + "->" + NebulaSupport.quoted(tgtVid) + "@" + rank + ":"
                + tuple(
                    projection.workspaceId(),
                    projection.edgeId(),
                    TemporalEdgeCodec.scopedId(projection.workspaceId(), projection.edgeId()),
                    projection.relationType(),
                    projection.directionality().name(),
                    projection.srcId(),
                    projection.tgtId(),
                    projection.status().name(),
                    projection.projectionVersion(),
                    projection.sourceWatermark(),
                    false,
                    projection.updatedAt().toEpochMilli(),
                    TemporalEdgeCodec.toJson(projection)
                )
                + ";"
        );
    }

    private void deletePhysicalEdge(String requestedWorkspaceId, String edgeId) {
        var matches = execute(
            "find temporal relation",
            "LOOKUP ON " + RELATION_TYPE + " WHERE " + RELATION_TYPE + ".workspace_id == "
                + NebulaSupport.quoted(requestedWorkspaceId)
                + " AND " + RELATION_TYPE + ".edge_id == " + NebulaSupport.quoted(edgeId)
                + " YIELD src(edge) AS s, dst(edge) AS d, rank(edge) AS r;"
        );
        for (var index = 0; index < matches.rowsSize(); index++) {
            var row = matches.rowValues(index);
            execute(
                "delete temporal relation",
                "DELETE EDGE " + RELATION_TYPE + " "
                    + NebulaSupport.quoted(NebulaSupport.string(row.get("s"), "temporal edge source"))
                    + "->"
                    + NebulaSupport.quoted(NebulaSupport.string(row.get("d"), "temporal edge destination"))
                    + "@" + NebulaSupport.integer(row.get("r"), "temporal edge rank")
                    + ";"
            );
        }
    }

    private StoredProjection toStored(String requestedWorkspaceId, Map<String, Object> properties) {
        boolean tombstone = truthy(properties.get("tombstone"));
        long version = number(properties.get("projection_version"));
        long watermark = number(properties.get("source_watermark"));
        String edgeId = text(properties.get("edge_id"));
        Instant updatedAt = instant(properties.get("updated_at_ms"));
        ProjectionVersionKey key = new ProjectionVersionKey(
            Math.max(0L, watermark), Math.max(0L, version));
        if (tombstone) {
            return StoredProjection.tombstone(requestedWorkspaceId, edgeId, key, updatedAt);
        }
        String payload = text(properties.get("payload"));
        if (payload.isBlank()) {
            return StoredProjection.tombstone(requestedWorkspaceId, edgeId, key, updatedAt);
        }
        return StoredProjection.live(TemporalEdgeCodec.fromJson(payload));
    }

    private ResultSet execute(String description, String statement) {
        try {
            var resultSet = pool.execute(statement);
            if (resultSet == null || !resultSet.isSucceeded()) {
                throw new StorageException(
                    "NebulaGraph %s failed: %s".formatted(description, NebulaSupport.errorText(resultSet))
                );
            }
            return resultSet;
        } catch (StorageException exception) {
            throw exception;
        } catch (IOErrorException | ClientServerIncompatibleException | AuthFailedException
                 | BindSpaceFailedException exception) {
            throw new StorageException("NebulaGraph %s failed".formatted(description), exception);
        }
    }

    private static String guardVid(String workspaceId, String edgeId) {
        return NebulaSupport.scopedVid(workspaceId, "temporal-edge\u0000" + edgeId);
    }

    private static Map<String, Object> propertyMap(ValueWrapper wrapper) {
        if (wrapper == null || !wrapper.isMap()) {
            throw new StorageException("NebulaGraph returned a non-map temporal guard: " + wrapper);
        }
        try {
            Map<String, Object> properties = new LinkedHashMap<>();
            for (var entry : wrapper.asMap().entrySet()) {
                properties.put(entry.getKey(), toJavaValue(entry.getValue()));
            }
            return properties;
        } catch (InvalidValueException | UnsupportedEncodingException exception) {
            throw new StorageException("NebulaGraph temporal properties conversion failed", exception);
        }
    }

    private static Object toJavaValue(ValueWrapper wrapper) {
        try {
            if (wrapper == null || wrapper.isNull()) {
                return null;
            }
            if (wrapper.isBoolean()) {
                return wrapper.asBoolean();
            }
            if (wrapper.isLong()) {
                return wrapper.asLong();
            }
            if (wrapper.isDouble()) {
                return wrapper.asDouble();
            }
            if (wrapper.isString()) {
                return wrapper.asString();
            }
        } catch (InvalidValueException | UnsupportedEncodingException exception) {
            throw new StorageException("NebulaGraph temporal value conversion failed", exception);
        }
        throw new StorageException("NebulaGraph returned an unsupported temporal value: " + wrapper);
    }

    private static String tuple(Object... fields) {
        List<String> parts = new ArrayList<>(fields.length);
        for (Object field : fields) {
            parts.add(field instanceof String text ? NebulaSupport.quoted(text) : String.valueOf(field));
        }
        return "(" + String.join(", ", parts) + ")";
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static boolean truthy(Object value) {
        return value instanceof Boolean flag ? flag : value != null && Boolean.parseBoolean(String.valueOf(value));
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
