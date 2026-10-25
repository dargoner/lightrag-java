package io.github.lightrag.storage.postgres;

import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.EdgeStatus;
import io.github.lightrag.temporal.ProjectionCapability;
import io.github.lightrag.temporal.ProjectionIncident;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.RelationProjectionStore;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;

import javax.sql.DataSource;
import java.sql.Types;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * MySQL projection read model. Writes are fenced lexicographically by
 * {@code (source_watermark, projection_version)}; deletes keep a tombstone row.
 */
public final class PostgresRelationProjectionStore implements RelationProjectionStore {

    private static final String COLUMNS =
        "workspace_id, edge_id, relation_type, directionality, src_id, tgt_id, "
            + "validity_windows_json, valid_from_ms, valid_to_ms, primary_time_kind, time_kinds_json, "
            + "time_precision, time_unknown, status, assertion_ids_json, fact_ids_json, document_scoped, "
            + "document_ids_json, ontology_version, contract_hash, confidence, attributes_json, "
            + "attribute_conflicts_json, description, keywords, weight, source_chunk_ids_json, "
            + "file_paths_json, projection_version, source_watermark, tombstone, projection_dirty, "
            + "updated_at_ms";

    private static final List<String> MUTABLE_COLUMNS = List.of(
        "relation_type", "directionality", "src_id", "tgt_id", "validity_windows_json",
        "valid_from_ms", "valid_to_ms", "primary_time_kind", "time_kinds_json",
        "time_precision", "time_unknown", "status", "assertion_ids_json", "fact_ids_json",
        "document_scoped", "document_ids_json", "ontology_version", "contract_hash",
        "confidence", "attributes_json", "attribute_conflicts_json", "description",
        "keywords", "weight", "source_chunk_ids_json", "file_paths_json",
        "projection_version", "source_watermark", "tombstone", "projection_dirty",
        "updated_at_ms");

    private static final String CONFLICT_TARGET = "(workspace_id, edge_id)";

    /** Lexicographic fence shared by conditional writes and tombstones. */
    private static final String FENCE =
        "(EXCLUDED.source_watermark, EXCLUDED.projection_version) > "
            + "(target.source_watermark, target.projection_version)";

    private static final String INSERT_COLUMNS =
        " (" + COLUMNS + ") VALUES (" + placeholders() + ")";

    private static final String DELETE_REASON =
        ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL.name();

    private static final String LEASE_LOST_REASON = ProjectionIncident.Reason.LEASE_LOST.name();

    private static final String STORED_REASON =
        "attributes_json->>'" + ProjectionIncident.REASON_ATTRIBUTE + "'";

    private static final String INCOMING_REASON =
        "EXCLUDED.attributes_json->>'" + ProjectionIncident.REASON_ATTRIBUTE + "'";

    private static final String UPSERT =
        "INSERT INTO %s AS target" + INSERT_COLUMNS + " ON CONFLICT " + CONFLICT_TARGET
            + " DO UPDATE SET " + assignments();

    /**
     * The version fence lives in the same statement as the insert. A pre-read cannot lock
     * a row that does not exist yet, so two concurrent writers could both observe "absent"
     * and the later UPSERT would resurrect a projection that a tombstone already fenced off.
     */
    private static final String UPSERT_IF_NEWER =
        "INSERT INTO %s AS target" + INSERT_COLUMNS + " ON CONFLICT " + CONFLICT_TARGET
            + " DO UPDATE SET " + conditionalAssignments() + " WHERE " + FENCE;

    /**
     * Installs the incoming business attributes instead of keeping the stale row, but carries the
     * stricter incident reason over while the row stays dirty: a rebuild must not lose its content
     * or relax the recovery requirement. A dirty row without a stored reason is treated as
     * {@code LEASE_LOST}, the stricter requirement, and so is an incoming dirty observation without
     * an explicit reason ({@link ProjectionIncident#reasonOf}). A clean incoming rebuild never
     * contributes a reason, so it cannot upgrade a stored delete incident.
     */
    private static String mergedAttributes() {
        return "CASE WHEN target.projection_dirty THEN "
            + "jsonb_set(COALESCE(EXCLUDED.attributes_json, '{}'::jsonb), "
            + "'{" + ProjectionIncident.REASON_ATTRIBUTE + "}', "
            + "to_jsonb(CASE WHEN " + effectiveReason("target." + STORED_REASON)
            + " = '" + LEASE_LOST_REASON + "'"
            + " OR (EXCLUDED.projection_dirty AND " + effectiveReason(INCOMING_REASON)
            + " = '" + LEASE_LOST_REASON + "') "
            + "THEN '" + LEASE_LOST_REASON + "' ELSE '" + DELETE_REASON + "' END)) "
            + "ELSE EXCLUDED.attributes_json END";
    }

    /**
     * {@link ProjectionIncident#reasonOf} treats only an exact delete marker as the weaker reason;
     * a missing or unrecognized value is a lost lease. Matching that rule in SQL keeps a corrupted
     * marker from relaxing the recovery requirement.
     */
    private static String effectiveReason(String reasonExpression) {
        return "(CASE WHEN COALESCE(" + reasonExpression + ", '') = '" + DELETE_REASON + "'"
            + " THEN '" + DELETE_REASON + "' ELSE '" + LEASE_LOST_REASON + "' END)";
    }

    private static String assignments() {
        return MUTABLE_COLUMNS.stream()
            .map(column -> switch (column) {
                case "attributes_json" -> column + " = " + mergedAttributes();
                case "projection_dirty" -> column
                    + " = target.projection_dirty OR EXCLUDED.projection_dirty";
                default -> column + " = EXCLUDED." + column;
            })
            .collect(Collectors.joining(", "));
    }

    /** Incident-aware conditional write: a dirty marker survives any newer conditional payload. */
    private static String conditionalAssignments() {
        return assignments();
    }

    private static String placeholders() {
        return String.join(", ", Collections.nCopies(MUTABLE_COLUMNS.size() + 2, "?"));
    }

    private static final ProjectionCapability CAPABILITY = ProjectionCapability.levelA(
        "postgres-table",
        "conditional upsert and tombstone run under one PostgreSQL transaction with FOR UPDATE"
    );

    private final JdbcConnectionAccess connectionAccess;
    private final String table;
    private final String revisionTable;

    public PostgresRelationProjectionStore(DataSource dataSource, PostgresStorageConfig config) {
        this(JdbcConnectionAccess.forDataSource(dataSource), config);
    }

    PostgresRelationProjectionStore(JdbcConnectionAccess connectionAccess, PostgresStorageConfig config) {
        var storageConfig = Objects.requireNonNull(config, "config");
        this.connectionAccess = Objects.requireNonNull(connectionAccess, "connectionAccess");
        this.table = storageConfig.qualifiedTableName("relation_edge_projection");
        this.revisionTable = storageConfig.qualifiedTableName(
            "relation_projection_quarantine_revision"
        );
    }

    @Override
    public void save(RelationEdgeProjection projection) {
        var value = Objects.requireNonNull(projection, "projection");
        connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            if (value.projectionDirty()) {
                bumpQuarantineRevision(connection, value.workspaceId());
            }
            write(connection, value);
            return null;
        }));
    }

    @Override
    public void delete(String workspaceId, String edgeId, long projectionVersion, Instant at) {
        delete(workspaceId, edgeId, null, projectionVersion, at);
    }

    @Override
    public void delete(
        String workspaceId,
        String edgeId,
        long sourceWatermark,
        long projectionVersion,
        Instant at
    ) {
        delete(workspaceId, edgeId, Long.valueOf(sourceWatermark), projectionVersion, at);
    }

    private void delete(
        String workspaceId,
        String edgeId,
        Long requestedWatermark,
        long projectionVersion,
        Instant at
    ) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(edgeId, "edgeId");
        Objects.requireNonNull(at, "at");
        connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            Current current = current(connection, workspaceId, edgeId, true);
            // The version-only overload keeps the stored watermark so the tombstone stays
            // comparable with later projections of the same edge.
            long sourceWatermark = requestedWatermark != null
                ? requestedWatermark
                : current == null ? 0L : current.sourceWatermark();
            if (current != null && !isNewer(sourceWatermark, projectionVersion, current)) {
                return null;
            }
            upsertTombstone(connection, workspaceId, edgeId, sourceWatermark, projectionVersion, at);
            return null;
        }));
    }

    @Override
    public Optional<RelationEdgeProjection> find(String workspaceId, String edgeId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(edgeId, "edgeId");
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT " + COLUMNS + " FROM " + table
                    + " WHERE workspace_id = ? AND edge_id = ? AND tombstone = FALSE"
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, edgeId);
                try (ResultSet resultSet = statement.executeQuery()) {
                    return resultSet.next() ? Optional.of(read(resultSet)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public List<RelationEdgeProjection> findAll(String workspaceId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT " + COLUMNS + " FROM " + table
                    + " WHERE workspace_id = ? AND tombstone = FALSE ORDER BY edge_id ASC"
            )) {
                statement.setString(1, workspaceId);
                try (ResultSet resultSet = statement.executeQuery()) {
                    List<RelationEdgeProjection> result = new ArrayList<>();
                    while (resultSet.next()) {
                        result.add(read(resultSet));
                    }
                    return List.copyOf(result);
                }
            }
        });
    }

    @Override
    public List<RelationEdgeProjection> findAllIncludingTombstones(String workspaceId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT " + COLUMNS + " FROM " + table
                    + " WHERE workspace_id = ? ORDER BY edge_id ASC"
            )) {
                statement.setString(1, workspaceId);
                try (ResultSet resultSet = statement.executeQuery()) {
                    List<RelationEdgeProjection> result = new ArrayList<>();
                    while (resultSet.next()) {
                        result.add(read(resultSet));
                    }
                    return List.copyOf(result);
                }
            }
        });
    }

    /**
     * Reads the registry from the dirty rows directly. Tombstone-shaped markers have no payload, so
     * materializing them as projections is both wasteful and impossible.
     */
    @Override
    public List<ProjectionIncident> projectionIncidents(String workspaceId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT edge_id, attributes_json, projection_version, source_watermark, updated_at_ms "
                    + "FROM " + table + " WHERE workspace_id = ? AND projection_dirty = TRUE "
                    + "ORDER BY edge_id ASC"
            )) {
                statement.setString(1, workspaceId);
                try (ResultSet resultSet = statement.executeQuery()) {
                    List<ProjectionIncident> incidents = new ArrayList<>();
                    while (resultSet.next()) {
                        String attributes = resultSet.getString("attributes_json");
                        incidents.add(new ProjectionIncident(
                            workspaceId,
                            resultSet.getString("edge_id"),
                            ProjectionIncident.reasonOf(
                                attributes == null || attributes.isBlank()
                                    ? Map.of()
                                    : JdbcJsonCodec.readObjectMap(attributes)
                            ),
                            resultSet.getLong("source_watermark"),
                            resultSet.getLong("projection_version"),
                            PostgresTemporalCodec.instant(resultSet, "updated_at_ms")
                        ));
                    }
                    return List.copyOf(incidents);
                }
            }
        });
    }

    @Override
    public boolean hasProjectionIncidents(String workspaceId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM " + table
                    + " WHERE workspace_id = ? AND projection_dirty = TRUE LIMIT 1"
            )) {
                statement.setString(1, workspaceId);
                try (ResultSet resultSet = statement.executeQuery()) {
                    return resultSet.next();
                }
            }
        });
    }

    @Override
    public boolean hasProjectionIncident(String workspaceId, String edgeId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(edgeId, "edgeId");
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM " + table
                    + " WHERE workspace_id = ? AND edge_id = ? AND projection_dirty = TRUE"
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, edgeId);
                try (ResultSet resultSet = statement.executeQuery()) {
                    return resultSet.next();
                }
            }
        });
    }

    /**
     * The row owns the incident (there is no separate table), so recording one must not rewrite a
     * concurrent payload with stale content: a duplicate row only raises the dirty flag and merges
     * the reason, keeping its fence and business attributes.
     */
    @Override
    public boolean recordProjectionIncident(
        String workspaceId,
        String edgeId,
        ProjectionIncident.Reason reason,
        long sourceWatermark,
        long projectionVersion,
        Instant at
    ) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(edgeId, "edgeId");
        Objects.requireNonNull(reason, "reason");
        Objects.requireNonNull(at, "at");
        connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            bumpQuarantineRevision(connection, workspaceId);
            // An edge with no row gets a tombstone-shaped marker: the incident registry outlives
            // its payload, and after a validated clear the marker must not resurface as a live
            // projection with empty endpoints.
            String sql = "INSERT INTO " + table + " AS target (workspace_id, edge_id, relation_type, "
                + "directionality, src_id, tgt_id, primary_time_kind, time_precision, status, "
                + "attributes_json, projection_version, source_watermark, tombstone, "
                + "projection_dirty, updated_at_ms) "
                + "VALUES (?, ?, '', 'DIRECTED', '', '', 'STATE', 'UNKNOWN', 'ACTIVE', ?, ?, ?, "
                + "TRUE, TRUE, ?) "
                + "ON CONFLICT " + CONFLICT_TARGET + " DO UPDATE SET "
                + "attributes_json = jsonb_set("
                + "COALESCE(target.attributes_json, '{}'::jsonb), "
                + "'{" + ProjectionIncident.REASON_ATTRIBUTE + "}', "
                + "to_jsonb(CASE WHEN (target.projection_dirty AND "
                + effectiveReason("target." + STORED_REASON) + " = '" + LEASE_LOST_REASON + "') OR "
                + effectiveReason(INCOMING_REASON) + " = '" + LEASE_LOST_REASON + "' "
                + "THEN '" + LEASE_LOST_REASON + "' ELSE '" + DELETE_REASON + "' END)), "
                + "projection_dirty = TRUE, "
                // Every observation is a distinct durable record: the observation time must move
                // forward so a validated clear cannot delete a lease loss recorded while it ran.
                + "updated_at_ms = GREATEST(target.updated_at_ms + 1, EXCLUDED.updated_at_ms)";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, workspaceId);
                statement.setString(2, edgeId);
                setJson(statement, 3, JdbcJsonCodec.writeObjectMap(
                    Map.of(ProjectionIncident.REASON_ATTRIBUTE, reason.name())
                ));
                statement.setLong(4, projectionVersion);
                statement.setLong(5, sourceWatermark);
                PostgresTemporalCodec.setInstant(statement, 6, at);
                statement.executeUpdate();
            }
            return null;
        }));
        return true;
    }

    @Override
    public boolean clearProjectionIncident(
        String workspaceId,
        String edgeId,
        ProjectionIncident expected
    ) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(edgeId, "edgeId");
        Objects.requireNonNull(expected, "expected");
        boolean cleared = connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            bumpQuarantineRevision(connection, workspaceId);
            try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE " + table + " SET projection_dirty = FALSE, "
                    + "attributes_json = COALESCE(attributes_json, '{}'::jsonb) - '"
                    + ProjectionIncident.REASON_ATTRIBUTE + "' "
                    + "WHERE workspace_id = ? AND edge_id = ? AND projection_dirty = TRUE "
                    + "AND source_watermark = ? AND projection_version = ? "
                    + "AND updated_at_ms = ? "
                    + "AND " + effectiveReason(STORED_REASON) + " = ?"
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, edgeId);
                statement.setLong(3, expected.sourceWatermark());
                statement.setLong(4, expected.projectionVersion());
                PostgresTemporalCodec.setInstant(statement, 5, expected.recordedAt());
                statement.setString(6, expected.reason().name());
                return statement.executeUpdate() > 0;
            }
        }));
        return cleared || !hasProjectionIncident(workspaceId, edgeId);
    }

    @Override
    public ProjectionWriteResult saveIfNewer(RelationEdgeProjection projection) {
        var value = Objects.requireNonNull(projection, "projection");
        return connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            if (value.projectionDirty()) {
                bumpQuarantineRevision(connection, value.workspaceId());
            }
            if (write(connection, value, true)) {
                return new ProjectionWriteResult(true, value.projectionVersion());
            }
            Current current = current(connection, value.workspaceId(), value.edgeId(), false);
            return new ProjectionWriteResult(
                false, current == null ? 0L : current.projectionVersion());
        }));
    }

    @Override
    public ProjectionCapability capability() {
        return CAPABILITY;
    }

    /**
     * Returns the capability descriptor without opening a database connection.
     *
     * @return level-A descriptor for the PostgreSQL table backend
     */
    public static ProjectionCapability capabilityDescriptor() {
        return CAPABILITY;
    }

    @Override
    public long quarantineRevision(String workspaceId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT revision FROM " + revisionTable + " WHERE workspace_id = ?"
            )) {
                statement.setString(1, workspaceId);
                try (ResultSet resultSet = statement.executeQuery()) {
                    return resultSet.next() ? resultSet.getLong(1) : 0L;
                }
            }
        });
    }

    @Override
    public Optional<StoredKey> storedKey(String workspaceId, String edgeId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(edgeId, "edgeId");
        return connectionAccess.withConnection(connection -> {
            Current current = current(connection, workspaceId, edgeId, false);
            return current == null
                ? Optional.empty()
                : Optional.of(new StoredKey(current.sourceWatermark(), current.projectionVersion()));
        });
    }

    @Override
    public Map<String, Long> versions(String workspaceId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT edge_id, projection_version FROM " + table
                    + " WHERE workspace_id = ? ORDER BY edge_id ASC"
            )) {
                statement.setString(1, workspaceId);
                try (ResultSet resultSet = statement.executeQuery()) {
                    Map<String, Long> versions = new LinkedHashMap<>();
                    while (resultSet.next()) {
                        versions.put(resultSet.getString("edge_id"), resultSet.getLong("projection_version"));
                    }
                    return Map.copyOf(versions);
                }
            }
        });
    }

    private void bumpQuarantineRevision(Connection connection, String workspaceId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "INSERT INTO " + revisionTable + " AS qr (workspace_id, revision) VALUES (?, 1) "
                + "ON CONFLICT (workspace_id) DO UPDATE SET revision = qr.revision + 1"
        )) {
            statement.setString(1, workspaceId);
            statement.executeUpdate();
        }
    }

    private boolean write(Connection connection, RelationEdgeProjection projection)
        throws SQLException {
        return write(connection, projection, false);
    }

    private boolean write(
        Connection connection,
        RelationEdgeProjection projection,
        boolean onlyIfNewer
    ) throws SQLException {
        String sql = (onlyIfNewer ? UPSERT_IF_NEWER : UPSERT).formatted(table);
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            int index = 1;
            statement.setString(index++, projection.workspaceId());
            statement.setString(index++, projection.edgeId());
            statement.setString(index++, projection.relationType());
            statement.setString(index++, projection.directionality().name());
            statement.setString(index++, projection.srcId());
            statement.setString(index++, projection.tgtId());
            setJson(statement, index++, PostgresTemporalCodec.writeIntervals(projection.validityWindows()));
            PostgresTemporalCodec.setInstant(statement, index++, projection.validFrom());
            PostgresTemporalCodec.setInstant(statement, index++, projection.validTo());
            statement.setString(index++, projection.primaryTimeKind().name());
            setJson(statement, index++, JdbcJsonCodec.writeStringList(
                projection.timeKinds().stream().map(TimeKind::name).toList()
            ));
            statement.setString(index++, projection.timePrecision().name());
            statement.setBoolean(index++, projection.timeUnknown());
            statement.setString(index++, projection.status().name());
            setJson(statement, index++, JdbcJsonCodec.writeStringList(projection.assertionIds()));
            setJson(statement, index++, null);
            statement.setBoolean(index++, projection.documentScoped());
            setJson(statement, index++, JdbcJsonCodec.writeStringList(projection.documentIds()));
            statement.setString(index++, projection.ontologyVersion());
            statement.setString(index++, projection.contractHash());
            statement.setDouble(index++, projection.confidence());
            setJson(statement, index++, JdbcJsonCodec.writeObjectMap(projection.attributes()));
            setJson(statement, index++, JdbcJsonCodec.writeStringList(projection.attributeConflicts()));
            statement.setString(index++, projection.description());
            statement.setString(index++, projection.keywords());
            statement.setDouble(index++, projection.weight());
            setJson(statement, index++, JdbcJsonCodec.writeStringList(projection.sourceChunkIds()));
            setJson(statement, index++, JdbcJsonCodec.writeStringList(projection.filePaths()));
            statement.setLong(index++, projection.projectionVersion());
            statement.setLong(index++, projection.sourceWatermark());
            statement.setBoolean(index++, projection.tombstone());
            statement.setBoolean(index++, projection.projectionDirty());
            PostgresTemporalCodec.setInstant(statement, index, projection.updatedAt());
            return statement.executeUpdate() > 0;
        }
    }

    /**
     * The tombstone is written with the same fence as a projection. A plain insert would
     * fail with a duplicate key when a projection lands between the pre-read and the write,
     * and an unconditional update would overwrite a newer tombstone.
     */
    private void upsertTombstone(
        Connection connection,
        String workspaceId,
        String edgeId,
        long sourceWatermark,
        long projectionVersion,
        Instant at
    ) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "INSERT INTO " + table + " AS target (workspace_id, edge_id, relation_type, "
                + "directionality, src_id, tgt_id, primary_time_kind, time_precision, status, "
                + "projection_version, source_watermark, tombstone, projection_dirty, updated_at_ms) "
                + "VALUES (?, ?, '', 'DIRECTED', '', '', 'STATE', 'UNKNOWN', 'ACTIVE', ?, ?, TRUE, FALSE, ?) "
                + "ON CONFLICT " + CONFLICT_TARGET + " DO UPDATE SET tombstone = TRUE, "
                + "source_watermark = EXCLUDED.source_watermark, "
                + "projection_version = EXCLUDED.projection_version, "
                // A parked incident must survive the tombstone; only an explicit recovery clears it.
                + "updated_at_ms = EXCLUDED.updated_at_ms WHERE " + FENCE
        )) {
            statement.setString(1, workspaceId);
            statement.setString(2, edgeId);
            statement.setLong(3, projectionVersion);
            statement.setLong(4, sourceWatermark);
            PostgresTemporalCodec.setInstant(statement, 5, at);
            statement.executeUpdate();
        }
    }

    private Current current(
        Connection connection,
        String workspaceId,
        String edgeId,
        boolean forUpdate
    ) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT projection_version, source_watermark FROM " + table
                + " WHERE workspace_id = ? AND edge_id = ?"
                + (forUpdate ? " FOR UPDATE" : "")
        )) {
            statement.setString(1, workspaceId);
            statement.setString(2, edgeId);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return null;
                }
                return new Current(resultSet.getLong(1), resultSet.getLong(2));
            }
        }
    }

    /**
     * A tombstone-shaped incident marker carries no payload, so every JSON column is NULL. Reading
     * it must not fail: the registry belongs to the row and the payload columns are simply empty.
     */
    private static RelationEdgeProjection read(ResultSet resultSet) throws SQLException {
        Set<TimeKind> timeKinds = new LinkedHashSet<>();
        for (String kind : readStrings(resultSet, "time_kinds_json")) {
            timeKinds.add(TimeKind.valueOf(kind));
        }
        String attributes = resultSet.getString("attributes_json");
        return new RelationEdgeProjection(
            resultSet.getString("edge_id"),
            resultSet.getString("workspace_id"),
            resultSet.getString("relation_type"),
            Directionality.valueOf(resultSet.getString("directionality")),
            resultSet.getString("src_id"),
            resultSet.getString("tgt_id"),
            PostgresTemporalCodec.readIntervals(resultSet.getString("validity_windows_json")),
            PostgresTemporalCodec.instant(resultSet, "valid_from_ms"),
            PostgresTemporalCodec.instant(resultSet, "valid_to_ms"),
            TimeKind.valueOf(resultSet.getString("primary_time_kind")),
            timeKinds,
            TimePrecision.valueOf(resultSet.getString("time_precision")),
            resultSet.getBoolean("time_unknown"),
            EdgeStatus.valueOf(resultSet.getString("status")),
            readStrings(resultSet, "assertion_ids_json"),
            resultSet.getString("ontology_version"),
            resultSet.getString("contract_hash"),
            resultSet.getDouble("confidence"),
            attributes == null || attributes.isBlank() ? Map.of() : JdbcJsonCodec.readObjectMap(attributes),
            readStrings(resultSet, "attribute_conflicts_json"),
            resultSet.getString("description"),
            resultSet.getString("keywords"),
            resultSet.getDouble("weight"),
            readStrings(resultSet, "source_chunk_ids_json"),
            readStrings(resultSet, "file_paths_json"),
            resultSet.getLong("projection_version"),
            PostgresTemporalCodec.instant(resultSet, "updated_at_ms"),
            resultSet.getLong("source_watermark"),
            resultSet.getBoolean("tombstone"),
            resultSet.getBoolean("projection_dirty"),
            resultSet.getBoolean("document_scoped"),
            readStrings(resultSet, "document_ids_json")
        );
    }

    private static List<String> readStrings(ResultSet resultSet, String column) throws SQLException {
        String value = resultSet.getString(column);
        return value == null || value.isBlank() ? List.of() : JdbcJsonCodec.readStringList(value);
    }

    private static void setJson(PreparedStatement statement, int index, String value) throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.OTHER);
        } else {
            statement.setObject(index, value, Types.OTHER);
        }
    }

    private static <T> T inTransaction(Connection connection, SqlSupplier<T> action) throws SQLException {
        if (!connection.getAutoCommit()) {
            return action.get();
        }
        connection.setAutoCommit(false);
        try {
            T result = action.get();
            connection.commit();
            return result;
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                connection.rollback();
            } catch (SQLException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            }
            throw failure;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private static boolean isNewer(long sourceWatermark, long projectionVersion, Current current) {
        return sourceWatermark > current.sourceWatermark()
            || (sourceWatermark == current.sourceWatermark()
                && projectionVersion > current.projectionVersion());
    }

    private record Current(long projectionVersion, long sourceWatermark) {
    }

    @FunctionalInterface
    private interface SqlSupplier<T> {
        T get() throws SQLException;
    }
}
