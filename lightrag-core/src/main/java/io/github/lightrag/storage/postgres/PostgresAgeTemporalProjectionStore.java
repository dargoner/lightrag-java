package io.github.lightrag.storage.postgres;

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

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Temporal projection for the Apache AGE backend.
 *
 * <p>AGE's Cypher dialect cannot update relationship properties atomically and does not expose a
 * conditional edge update. The authoritative guard therefore lives in a plain PostgreSQL table in
 * the workspace graph's schema, where {@code INSERT ... ON CONFLICT ... WHERE (watermark, version)}
 * gives level-A fencing and a durable tombstone. The stable {@code TEMPORAL_RELATION} AGE edge is a
 * topology mirror; reads never depend on it.</p>
 */
public final class PostgresAgeTemporalProjectionStore extends AbstractTemporalProjectionStore {

    public static final String RELATION_TYPE = "TEMPORAL_RELATION";

    private static final String COLUMNS =
        "workspace_id, edge_id, source_watermark, projection_version, tombstone, updated_at_ms, payload_json";

    private static final String TOMBSTONE_INSERT =
        "INSERT INTO %s (%s) VALUES (?, ?, ?, ?, TRUE, ?, NULL) "
            + "ON CONFLICT (workspace_id, edge_id) DO UPDATE SET "
            + "source_watermark = EXCLUDED.source_watermark, "
            + "projection_version = EXCLUDED.projection_version, "
            + "tombstone = TRUE, updated_at_ms = EXCLUDED.updated_at_ms, payload_json = NULL";

    private static final ProjectionCapability CAPABILITY = ProjectionCapability.levelA(
        "apache-age",
        "guard/tombstone are a PostgreSQL table with an atomic ON CONFLICT fence; the "
            + "TEMPORAL_RELATION AGE edge is a best-effort topology mirror"
    );

    public static ProjectionCapability capabilityDescriptor() {
        return CAPABILITY;
    }

    private final DataSource dataSource;
    private final String workspaceId;
    private final String schema;
    private final String table;
    private final String incidentTable;
    private final String revisionTable;
    private final String tombstoneInsert;

    public PostgresAgeTemporalProjectionStore(DataSource dataSource, String workspaceId) {
        super(CAPABILITY);
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.workspaceId = Objects.requireNonNull(workspaceId, "workspaceId");
        this.schema = PostgresAgeSupport.graphName(workspaceId);
        this.table = quote(schema) + "." + quote("temporal_edge_projection");
        this.incidentTable = quote(schema) + "." + quote("temporal_edge_incident");
        this.revisionTable = quote(schema) + "." + quote("temporal_quarantine_revision");
        this.tombstoneInsert = String.format(TOMBSTONE_INSERT, this.table, COLUMNS);
        ensureTable();
    }

    @Override
    protected TemporalProjectionGraphPort port() {
        return new Port();
    }

    private final class Port implements TemporalProjectionGraphPort {

        @Override
        public Optional<StoredProjection> load(String requestedWorkspaceId, String edgeId) {
            return withConnection(connection -> {
                try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM " + table
                        + " WHERE workspace_id = ? AND edge_id = ?"
                )) {
                    statement.setString(1, requestedWorkspaceId);
                    statement.setString(2, edgeId);
                    try (ResultSet resultSet = statement.executeQuery()) {
                        return resultSet.next()
                            ? Optional.of(toStored(requestedWorkspaceId, resultSet))
                            : Optional.empty();
                    }
                }
            });
        }

        @Override
        public List<StoredProjection> loadAll(String requestedWorkspaceId) {
            return withConnection(connection -> {
                try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM " + table
                        + " WHERE workspace_id = ? ORDER BY edge_id ASC"
                )) {
                    statement.setString(1, requestedWorkspaceId);
                    try (ResultSet resultSet = statement.executeQuery()) {
                        List<StoredProjection> stored = new ArrayList<>();
                        while (resultSet.next()) {
                            stored.add(toStored(requestedWorkspaceId, resultSet));
                        }
                        return List.copyOf(stored);
                    }
                }
            });
        }

        @Override
        public void write(RelationEdgeProjection projection) {
            Objects.requireNonNull(projection, "projection");
            writeRow(projection, false);
            if (projection.tombstone()) {
                deletePhysicalEdge(projection.workspaceId(), projection.edgeId());
            } else {
                writePhysicalEdge(projection);
            }
        }

        @Override
        public RelationProjectionStore.ProjectionWriteResult writeIfNewer(RelationEdgeProjection projection) {
            Objects.requireNonNull(projection, "projection");
            if (projection.tombstone()) {
                boolean accepted = tombstoneIfNewer(
                    projection.workspaceId(),
                    projection.edgeId(),
                    new ProjectionVersionKey(projection.sourceWatermark(), projection.projectionVersion()),
                    projection.updatedAt()
                );
                return new RelationProjectionStore.ProjectionWriteResult(
                    accepted, projection.projectionVersion());
            }
            return withConnection(connection -> {
                boolean accepted = executeConditional(connection, projection);
                long current = accepted ? projection.projectionVersion()
                    : currentVersion(connection, projection.workspaceId(), projection.edgeId());
                if (accepted) {
                    writePhysicalEdge(projection);
                }
                return new RelationProjectionStore.ProjectionWriteResult(accepted, current);
            });
        }

        @Override
        public boolean tombstoneIfNewer(
            String requestedWorkspaceId,
            String edgeId,
            ProjectionVersionKey key,
            Instant at
        ) {
            return withConnection(connection -> {
                boolean accepted = executeConditionalTombstone(connection, requestedWorkspaceId, edgeId, key, at);
                if (accepted) {
                    deletePhysicalEdge(requestedWorkspaceId, edgeId);
                }
                return accepted;
            });
        }

        @Override
        public void writeIncident(ProjectionIncident incident) {
            withConnection(connection -> {
                bumpQuarantineRevision(connection, incident.workspaceId());
                String sql = "INSERT INTO " + incidentTable
                    + " (workspace_id, edge_id, reason, source_watermark, projection_version, recorded_at_ms) "
                    + "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (workspace_id, edge_id) DO UPDATE SET "
                    + "reason = CASE WHEN " + incidentTable + ".reason = 'LEASE_LOST' "
                    + "THEN " + incidentTable + ".reason ELSE EXCLUDED.reason END, "
                    + "source_watermark = CASE WHEN " + incidentTable + ".reason = 'LEASE_LOST' "
                    + "AND EXCLUDED.reason <> 'LEASE_LOST' "
                    + "THEN " + incidentTable + ".source_watermark ELSE EXCLUDED.source_watermark END, "
                    + "projection_version = CASE WHEN " + incidentTable + ".reason = 'LEASE_LOST' "
                    + "AND EXCLUDED.reason <> 'LEASE_LOST' "
                    + "THEN " + incidentTable + ".projection_version ELSE EXCLUDED.projection_version END, "
                    // Every observation is a distinct durable record: a validated clear must not
                    // erase a lease loss registered while it was in flight.
                    + "recorded_at_ms = GREATEST(" + incidentTable + ".recorded_at_ms + 1, "
                    + "EXCLUDED.recorded_at_ms)";
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.setString(1, incident.workspaceId());
                    statement.setString(2, incident.edgeId());
                    statement.setString(3, incident.reason().name());
                    statement.setLong(4, incident.sourceWatermark());
                    statement.setLong(5, incident.projectionVersion());
                    statement.setLong(6, incident.recordedAt().toEpochMilli());
                    statement.executeUpdate();
                }
                return null;
            });
        }

        @Override
        public List<ProjectionIncident> loadIncidents(String requestedWorkspaceId) {
            return withConnection(connection -> {
                try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT edge_id, reason, source_watermark, projection_version, recorded_at_ms FROM "
                        + incidentTable + " WHERE workspace_id = ? ORDER BY edge_id ASC"
                )) {
                    statement.setString(1, requestedWorkspaceId);
                    try (ResultSet resultSet = statement.executeQuery()) {
                        List<ProjectionIncident> incidents = new ArrayList<>();
                        while (resultSet.next()) {
                            incidents.add(new ProjectionIncident(
                                requestedWorkspaceId,
                                resultSet.getString("edge_id"),
                                ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL.name()
                                    .equals(resultSet.getString("reason"))
                                    ? ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL
                                    : ProjectionIncident.Reason.LEASE_LOST,
                                resultSet.getLong("source_watermark"),
                                resultSet.getLong("projection_version"),
                                Instant.ofEpochMilli(resultSet.getLong("recorded_at_ms"))
                            ));
                        }
                        return List.copyOf(incidents);
                    }
                }
            });
        }

        @Override
        public boolean hasIncident(String requestedWorkspaceId) {
            return hasIncident(requestedWorkspaceId, null);
        }

        @Override
        public boolean hasIncident(String requestedWorkspaceId, String edgeId) {
            return withConnection(connection -> hasIncident(connection, requestedWorkspaceId, edgeId));
        }

        @Override
        public boolean clearIncident(
            String requestedWorkspaceId,
            String edgeId,
            ProjectionIncident expected
        ) {
            return withConnection(connection -> {
                bumpQuarantineRevision(connection, requestedWorkspaceId);
                int deleted;
                try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM " + incidentTable + " WHERE workspace_id = ? AND edge_id = ?"
                        + " AND reason = ? AND source_watermark = ? AND projection_version = ?"
                        + " AND recorded_at_ms = ?"
                )) {
                    statement.setString(1, requestedWorkspaceId);
                    statement.setString(2, edgeId);
                    statement.setString(3, expected.reason().name());
                    statement.setLong(4, expected.sourceWatermark());
                    statement.setLong(5, expected.projectionVersion());
                    statement.setLong(6, expected.recordedAt().toEpochMilli());
                    deleted = statement.executeUpdate();
                }
                // A concurrent stricter or newer record keeps its identity and must survive, so
                // only report success when the edge has no incident left at all.
                return deleted > 0
                    || !hasIncident(connection, requestedWorkspaceId, edgeId);
            });
        }

        /** Existence check on an open connection; {@code edgeId == null} means any incident. */
        private boolean hasIncident(Connection connection, String requestedWorkspaceId, String edgeId)
            throws SQLException {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM " + incidentTable + " WHERE workspace_id = ?"
                    + (edgeId == null ? "" : " AND edge_id = ?")
                    + " LIMIT 1"
            )) {
                statement.setString(1, requestedWorkspaceId);
                if (edgeId != null) {
                    statement.setString(2, edgeId);
                }
                try (ResultSet resultSet = statement.executeQuery()) {
                    return resultSet.next();
                }
            }
        }

        @Override
        public long quarantineRevision(String requestedWorkspaceId) {
            return withConnection(connection -> {
                try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT revision FROM " + revisionTable + " WHERE workspace_id = ?"
                )) {
                    statement.setString(1, requestedWorkspaceId);
                    try (ResultSet resultSet = statement.executeQuery()) {
                        return resultSet.next() ? resultSet.getLong(1) : 0L;
                    }
                }
            });
        }
    }

    /**
     * Auto-commit on this connection: the bump is committed before the incident write or clear, so
     * a reader can never observe a transition ahead of its revision.
     */
    private void bumpQuarantineRevision(Connection connection, String requestedWorkspaceId)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "INSERT INTO " + revisionTable + " (workspace_id, revision) VALUES (?, 1) "
                + "ON CONFLICT (workspace_id) DO UPDATE SET revision = "
                + quote("temporal_quarantine_revision") + ".revision + 1"
        )) {
            statement.setString(1, requestedWorkspaceId);
            statement.executeUpdate();
        }
    }

    private void writeRow(RelationEdgeProjection projection, boolean conditional) {
        withConnection(connection -> {
            if (projection.tombstone()) {
                if (conditional) {
                    executeConditionalTombstone(
                        connection,
                        projection.workspaceId(),
                        projection.edgeId(),
                        new ProjectionVersionKey(
                            projection.sourceWatermark(), projection.projectionVersion()),
                        projection.updatedAt()
                    );
                } else {
                    // An unconditional write replaces the stored row, including a maximum-fence
                    // tombstone: restore must be able to materialize the captured state.
                    executeUnconditionalTombstone(connection, projection);
                }
            } else if (conditional) {
                executeConditional(connection, projection);
            } else {
                executeUnconditional(connection, projection);
            }
            return null;
        });
    }

    private boolean executeUnconditional(Connection connection, RelationEdgeProjection projection)
        throws SQLException {
        String sql = "INSERT INTO " + table + " (" + COLUMNS + ") VALUES (?, ?, ?, ?, FALSE, ?, ?) "
            + "ON CONFLICT (workspace_id, edge_id) DO UPDATE SET "
            + "source_watermark = EXCLUDED.source_watermark, projection_version = EXCLUDED.projection_version, "
            + "tombstone = FALSE, updated_at_ms = EXCLUDED.updated_at_ms, payload_json = EXCLUDED.payload_json";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bindLive(statement, projection);
            statement.executeUpdate();
            return true;
        }
    }

    private boolean executeConditional(Connection connection, RelationEdgeProjection projection)
        throws SQLException {
        String sql = "INSERT INTO " + table + " (" + COLUMNS + ") VALUES (?, ?, ?, ?, FALSE, ?, ?) "
            + "ON CONFLICT (workspace_id, edge_id) DO UPDATE SET "
            + "source_watermark = EXCLUDED.source_watermark, projection_version = EXCLUDED.projection_version, "
            + "tombstone = FALSE, updated_at_ms = EXCLUDED.updated_at_ms, payload_json = EXCLUDED.payload_json "
            + "WHERE (EXCLUDED.source_watermark, EXCLUDED.projection_version) > "
            + "(temporal_edge_projection.source_watermark, temporal_edge_projection.projection_version) "
            + "RETURNING projection_version";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bindLive(statement, projection);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private boolean executeConditionalTombstone(
        Connection connection,
        String requestedWorkspaceId,
        String edgeId,
        ProjectionVersionKey key,
        Instant at
    ) throws SQLException {
        String sql = tombstoneInsert
            + " WHERE (EXCLUDED.source_watermark, EXCLUDED.projection_version) > "
            + "(temporal_edge_projection.source_watermark, temporal_edge_projection.projection_version) "
            + "RETURNING projection_version";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, requestedWorkspaceId);
            statement.setString(2, edgeId);
            statement.setLong(3, key.sourceWatermark());
            statement.setLong(4, key.projectionVersion());
            statement.setLong(5, at.toEpochMilli());
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private boolean executeUnconditionalTombstone(
        Connection connection,
        RelationEdgeProjection projection
    ) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(tombstoneInsert)) {
            statement.setString(1, projection.workspaceId());
            statement.setString(2, projection.edgeId());
            statement.setLong(3, projection.sourceWatermark());
            statement.setLong(4, projection.projectionVersion());
            statement.setLong(5, projection.updatedAt().toEpochMilli());
            statement.executeUpdate();
            return true;
        }
    }

    private void bindLive(PreparedStatement statement, RelationEdgeProjection projection)
        throws SQLException {
        statement.setString(1, projection.workspaceId());
        statement.setString(2, projection.edgeId());
        statement.setLong(3, projection.sourceWatermark());
        statement.setLong(4, projection.projectionVersion());
        statement.setLong(5, projection.updatedAt().toEpochMilli());
        statement.setString(6, TemporalEdgeCodec.toJson(projection));
    }

    private long currentVersion(Connection connection, String requestedWorkspaceId, String edgeId)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT projection_version FROM " + table + " WHERE workspace_id = ? AND edge_id = ?"
        )) {
            statement.setString(1, requestedWorkspaceId);
            statement.setString(2, edgeId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getLong(1) : 0L;
            }
        }
    }

    private void writePhysicalEdge(RelationEdgeProjection projection) {
        withConnection(connection -> {
            deletePhysicalEdge(connection, projection.edgeId());
            String cypher = "MERGE (source:base {entity_id: " + quoteString(projection.srcId()) + "})\n"
                + "MERGE (target:base {entity_id: " + quoteString(projection.tgtId()) + "})\n"
                + "CREATE (source)-[edge:" + RELATION_TYPE + " "
                + PostgresAgeSupport.formatProperties(TemporalEdgeCodec.toProperties(projection)) + "]->(target)\n"
                + "RETURN edge";
            executeCypher(connection, cypher);
            return null;
        });
    }

    private void deletePhysicalEdge(String requestedWorkspaceId, String edgeId) {
        withConnection(connection -> {
            deletePhysicalEdge(connection, edgeId);
            return null;
        });
    }

    private void deletePhysicalEdge(Connection connection, String edgeId) throws SQLException {
        executeCypher(
            connection,
            "MATCH ()-[edge:" + RELATION_TYPE + "]->() WHERE edge.edgeId = "
                + quoteString(edgeId) + " DELETE edge"
        );
    }

    private void executeCypher(Connection connection, String cypher) throws SQLException {
        // AGE's MERGE rewrite resolves its helper operators through search_path, so the session
        // needs ag_catalog on it (same reason PostgresAgeGraphStore wraps every Cypher call).
        // SET LOCAL reverts at commit/rollback and must run inside a transaction block.
        boolean ownsTransaction = connection.getAutoCommit();
        if (ownsTransaction) {
            connection.setAutoCommit(false);
        }
        try {
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET LOCAL search_path = ag_catalog, \"$user\", public");
            }
            String sql = "SELECT * FROM ag_catalog.cypher("
                + PostgresAgeSupport.dollarQuote(schema) + "::name, "
                + PostgresAgeSupport.dollarQuote(cypher) + "::cstring"
                + ") AS (value ag_catalog.agtype)";
            try (Statement statement = connection.createStatement();
                 ResultSet ignored = statement.executeQuery(sql)) {
                // Consume the full result so a server-side error is surfaced before the transaction commits.
                while (ignored.next()) {
                    // no row payload is needed
                }
            }
            if (ownsTransaction) {
                connection.commit();
            }
        } catch (SQLException failure) {
            if (ownsTransaction) {
                connection.rollback();
            }
            throw failure;
        } finally {
            if (ownsTransaction) {
                connection.setAutoCommit(true);
            }
        }
    }

    private StoredProjection toStored(String requestedWorkspaceId, ResultSet resultSet) throws SQLException {
        String edgeId = resultSet.getString("edge_id");
        long watermark = resultSet.getLong("source_watermark");
        long version = resultSet.getLong("projection_version");
        Instant updatedAt = Instant.ofEpochMilli(resultSet.getLong("updated_at_ms"));
        ProjectionVersionKey key = new ProjectionVersionKey(
            Math.max(0L, watermark), Math.max(0L, version));
        boolean tombstone = resultSet.getBoolean("tombstone");
        String payload = resultSet.getString("payload_json");
        if (tombstone || payload == null || payload.isBlank()) {
            return StoredProjection.tombstone(requestedWorkspaceId, edgeId, key, updatedAt);
        }
        RelationEdgeProjection projection = TemporalEdgeCodec.fromJson(payload);
        if (projection == null) {
            return StoredProjection.tombstone(requestedWorkspaceId, edgeId, key, updatedAt);
        }
        return StoredProjection.live(projection);
    }

    private void ensureTable() {
        withConnection(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute(
                    "CREATE TABLE IF NOT EXISTS " + table + " ("
                        + "workspace_id TEXT NOT NULL, edge_id TEXT NOT NULL, "
                        + "source_watermark BIGINT NOT NULL, projection_version BIGINT NOT NULL, "
                        + "tombstone BOOLEAN NOT NULL DEFAULT FALSE, updated_at_ms BIGINT NOT NULL, "
                        + "payload_json TEXT, PRIMARY KEY (workspace_id, edge_id))"
                );
                statement.execute(
                    "CREATE INDEX IF NOT EXISTS " + quote("temporal_edge_projection_fence_idx")
                        + " ON " + table + " (workspace_id, source_watermark, projection_version)"
                );
                // Incidents live in their own table: an unconditional guard write or tombstone
                // replaces the whole projection row/payload and must not erase them.
                statement.execute(
                    "CREATE TABLE IF NOT EXISTS " + incidentTable + " ("
                        + "workspace_id TEXT NOT NULL, edge_id TEXT NOT NULL, reason TEXT NOT NULL, "
                        + "source_watermark BIGINT NOT NULL, projection_version BIGINT NOT NULL, "
                        + "recorded_at_ms BIGINT NOT NULL, PRIMARY KEY (workspace_id, edge_id))"
                );
                // Monotonic quarantine transition counter; read by the graph view to detect a
                // quarantine that starts and ends inside one read.
                statement.execute(
                    "CREATE TABLE IF NOT EXISTS " + revisionTable + " ("
                        + "workspace_id TEXT NOT NULL PRIMARY KEY, revision BIGINT NOT NULL)"
                );
            }
            return null;
        });
    }

    private <T> T withConnection(SqlWork<T> work) {
        try (Connection connection = dataSource.getConnection()) {
            return work.run(connection);
        } catch (SQLException exception) {
            throw new StorageException(
                "Apache AGE temporal projection failed for workspace '%s'".formatted(workspaceId),
                exception
            );
        }
    }

    private static String quote(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    private static String quoteString(String value) {
        return PostgresAgeSupport.jsonString(value == null ? "" : value);
    }

    @FunctionalInterface
    private interface SqlWork<T> {
        T run(Connection connection) throws SQLException;
    }
}
