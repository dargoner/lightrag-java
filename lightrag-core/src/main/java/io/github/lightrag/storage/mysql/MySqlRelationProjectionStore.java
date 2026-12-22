package io.github.lightrag.storage.mysql;

import io.github.lightrag.storage.jdbc.JdbcDialect;
import io.github.lightrag.storage.jdbc.JdbcStatements;
import io.github.lightrag.storage.jdbc.SqlStorageConfig;

import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.EdgeStatus;
import io.github.lightrag.temporal.ProjectionCapability;
import io.github.lightrag.temporal.ProjectionIncident;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.RelationProjectionStore;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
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
public final class MySqlRelationProjectionStore implements RelationProjectionStore {

    private static final String COLUMNS =
        "workspace_id, edge_id, relation_type, directionality, src_id, tgt_id, "
            + "validity_windows_json, valid_from_ms, valid_to_ms, primary_time_kind, time_kinds_json, "
            + "time_precision, time_unknown, status, assertion_ids_json, fact_ids_json, document_scoped, "
            + "document_ids_json, ontology_version, contract_hash, confidence, attributes_json, "
            + "attribute_conflicts_json, description, keywords, weight, source_chunk_ids_json, "
            + "file_paths_json, projection_version, source_watermark, tombstone, projection_dirty, "
            + "updated_at_ms";

    /**
     * The fence components are assigned last: MySQL evaluates {@code ON DUPLICATE KEY UPDATE}
     * assignments left to right, so every preceding guard still compares against the stored row.
     */
    private static final List<String> MUTABLE_COLUMNS = List.of(
        "relation_type", "directionality", "src_id", "tgt_id", "validity_windows_json",
        "valid_from_ms", "valid_to_ms", "primary_time_kind", "time_kinds_json",
        "time_precision", "time_unknown", "status", "assertion_ids_json", "fact_ids_json",
        "document_scoped", "document_ids_json", "ontology_version", "contract_hash",
        "confidence", "attributes_json", "attribute_conflicts_json", "description",
        "keywords", "weight", "source_chunk_ids_json", "file_paths_json", "tombstone",
        "projection_dirty", "updated_at_ms", "projection_version", "source_watermark");

    /** Same lexicographic rule as the Java stores, expressed over VALUES() and the stored row. */
    private static final String NEWER =
        "(VALUES(source_watermark) > source_watermark OR "
            + "(VALUES(source_watermark) = source_watermark "
            + "AND VALUES(projection_version) > projection_version))";

    private static final String INSERT_COLUMNS =
        " (" + COLUMNS + ") VALUES (" + placeholders() + ")";

    private static final String DELETE_REASON =
        ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL.name();

    private static final String LEASE_LOST_REASON = ProjectionIncident.Reason.LEASE_LOST.name();

    private static final String STORED_REASON =
        "JSON_UNQUOTE(JSON_EXTRACT(attributes_json, '$.\"" + ProjectionIncident.REASON_ATTRIBUTE + "\"'))";

    private static final String INCOMING_REASON =
        "JSON_UNQUOTE(JSON_EXTRACT(VALUES(attributes_json), '$.\""
            + ProjectionIncident.REASON_ATTRIBUTE + "\"'))";

    /**
     * {@link ProjectionIncident#reasonOf} treats only an exact delete marker as the weaker reason;
     * a missing or unrecognized value is a lost lease. Matching that rule in SQL keeps a corrupted
     * marker from relaxing the recovery requirement. The comparison is forced to binary because
     * {@code utf8mb4_bin} is a PAD SPACE collation: without the cast a value with a trailing space
     * would compare equal to the delete marker although Java reads it as a lost lease.
     */
    private static String isDeleteReason(String reasonExpression) {
        return "CAST(COALESCE(" + reasonExpression + ", '') AS BINARY) = CAST('"
            + DELETE_REASON + "' AS BINARY)";
    }

    private static final String STORED_EFFECTIVE_REASON =
        "CASE WHEN " + isDeleteReason(STORED_REASON)
            + " THEN '" + DELETE_REASON + "' ELSE '" + LEASE_LOST_REASON + "' END";

    private static final String INCOMING_EFFECTIVE_REASON =
        "CASE WHEN " + isDeleteReason(INCOMING_REASON)
            + " THEN '" + DELETE_REASON + "' ELSE '" + LEASE_LOST_REASON + "' END";

    private static final String UPSERT =
        "INSERT INTO %s" + INSERT_COLUMNS + " ON DUPLICATE KEY UPDATE " + assignments();

    /**
     * The fence is part of the same statement. A pre-read cannot lock a row that does not
     * exist yet, so two concurrent writers could both observe "absent" and the later write
     * would resurrect a projection that a tombstone already fenced off.
     *
     * <p>Two assignments are incident-aware: a dirty flag survives any conditional write, and
     * the marker attributes are retained while the row stays dirty. MySQL evaluates assignments
     * left to right, and {@code attributes_json} precedes {@code projection_dirty}, so both
     * expressions still see the stored row.</p>
     */
    private static final String UPSERT_IF_NEWER =
        "INSERT INTO %s" + INSERT_COLUMNS + " ON DUPLICATE KEY UPDATE " + conditionalAssignments();

    /**
     * Installs the incoming business attributes instead of keeping the stale row, but carries the
     * stricter incident reason over while the row stays dirty: a rebuild must not lose its content
     * or relax the recovery requirement. A dirty row without a stored reason is treated as
     * {@code LEASE_LOST}, the stricter requirement, and so is an incoming dirty observation without
     * an explicit reason ({@link ProjectionIncident#reasonOf}). A clean incoming rebuild never
     * contributes a reason, so it cannot upgrade a stored delete incident.
     */
    private static String mergedAttributes() {
        return "IF(projection_dirty, "
            + "JSON_SET(COALESCE(VALUES(attributes_json), JSON_OBJECT()), '$.\""
            + ProjectionIncident.REASON_ATTRIBUTE + "\"', "
            + "CASE WHEN " + STORED_EFFECTIVE_REASON + " = '" + LEASE_LOST_REASON + "'"
            + " OR (VALUES(projection_dirty) AND " + INCOMING_EFFECTIVE_REASON
            + " = '" + LEASE_LOST_REASON + "') "
            + "THEN '" + LEASE_LOST_REASON + "' ELSE '" + DELETE_REASON + "' END), "
            + "VALUES(attributes_json))";
    }

    private static String conditionalAssignments() {
        return MUTABLE_COLUMNS.stream()
            .map(column -> switch (column) {
                case "attributes_json" ->
                    column + " = IF(" + NEWER + ", " + mergedAttributes() + ", attributes_json)";
                case "projection_dirty" ->
                    column + " = IF(" + NEWER
                        + ", projection_dirty OR VALUES(projection_dirty), projection_dirty)";
                default -> column + " = IF(" + NEWER + ", VALUES(" + column + "), " + column + ")";
            })
            .collect(Collectors.joining(", "));
    }

    /**
     * Unconditional writes (rebuilds and explicit recovery snapshots) must not clear an incident:
     * only {@link #clearProjectionIncident} may. Content still follows the incoming revision, but
     * the dirty flag and its reason survive until a verified recovery removes them. MySQL evaluates
     * assignments left to right and {@code attributes_json} precedes {@code projection_dirty}, so
     * both expressions read the stored row.
     */
    private static String assignments() {
        return MUTABLE_COLUMNS.stream()
            .map(column -> switch (column) {
                case "attributes_json" -> column + " = " + mergedAttributes();
                case "projection_dirty" ->
                    column + " = projection_dirty OR VALUES(projection_dirty)";
                default -> column + " = VALUES(" + column + ")";
            })
            .collect(Collectors.joining(", "));
    }

    private static String placeholders() {
        return String.join(", ", Collections.nCopies(MUTABLE_COLUMNS.size() + 2, "?"));
    }

    private static final ProjectionCapability CAPABILITY = ProjectionCapability.levelA(
        "mysql-table",
        "conditional upsert and tombstone run under one InnoDB transaction with FOR UPDATE"
    );

    private final MySqlJdbcConnectionAccess connectionAccess;
    private final String table;
    private final String revisionTable;
    private final JdbcDialect dialect;
    private final String trueLiteral;
    private final String falseLiteral;

    public MySqlRelationProjectionStore(DataSource dataSource, SqlStorageConfig config) {
        this(MySqlJdbcConnectionAccess.forDataSource(dataSource), config);
    }

    MySqlRelationProjectionStore(MySqlJdbcConnectionAccess connectionAccess, SqlStorageConfig config) {
        var storageConfig = Objects.requireNonNull(config, "config");
        this.connectionAccess = Objects.requireNonNull(connectionAccess, "connectionAccess");
        this.table = storageConfig.qualifiedTableName("relation_edge_projection");
        this.revisionTable = storageConfig.qualifiedTableName(
            "relation_projection_quarantine_revision"
        );
        this.dialect = storageConfig.dialect();
        this.trueLiteral = dialect.booleanLiteral(true);
        this.falseLiteral = dialect.booleanLiteral(false);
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
                    + " WHERE workspace_id = ? AND edge_id = ? AND tombstone = " + falseLiteral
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
                    + " WHERE workspace_id = ? AND tombstone = " + falseLiteral + " ORDER BY edge_id ASC"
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
                    + "FROM " + table + " WHERE workspace_id = ? AND projection_dirty = " + trueLiteral
                    + " ORDER BY edge_id ASC"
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
                                    : MySqlJsonCodec.readObjectMap(attributes)
                            ),
                            resultSet.getLong("source_watermark"),
                            resultSet.getLong("projection_version"),
                            MySqlTemporalCodec.instant(resultSet, "updated_at_ms")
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
                    + " WHERE workspace_id = ? AND projection_dirty = " + trueLiteral
                    + dialect.limitClause(1)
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
                    + " WHERE workspace_id = ? AND edge_id = ? AND projection_dirty = " + trueLiteral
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
            if (dialect == JdbcDialect.ORACLE) {
                oracleRecordProjectionIncident(connection, workspaceId, edgeId, reason, sourceWatermark,
                    projectionVersion, at);
                return null;
            }
            // attributes_json precedes projection_dirty so the merge still sees the stored flag.
            // An edge with no row gets a tombstone-shaped marker: the incident registry outlives
            // its payload, and after a validated clear the marker must not resurface as a live
            // projection with empty endpoints.
            String sql = "INSERT INTO " + table + " (workspace_id, edge_id, relation_type, "
                + "directionality, src_id, tgt_id, primary_time_kind, time_precision, status, "
                + "attributes_json, projection_version, source_watermark, tombstone, "
                + "projection_dirty, updated_at_ms) "
                + "VALUES (?, ?, '', 'DIRECTED', '', '', 'STATE', 'UNKNOWN', 'ACTIVE', ?, ?, ?, "
                + "TRUE, TRUE, ?) "
                + "ON DUPLICATE KEY UPDATE "
                + "attributes_json = JSON_SET(COALESCE(attributes_json, JSON_OBJECT()), "
                + "'$.\"" + ProjectionIncident.REASON_ATTRIBUTE + "\"', "
                + "CASE WHEN (projection_dirty AND " + STORED_EFFECTIVE_REASON
                + " = '" + LEASE_LOST_REASON + "') OR ? = '" + LEASE_LOST_REASON + "' "
                + "THEN '" + LEASE_LOST_REASON + "' ELSE '" + DELETE_REASON + "' END), "
                + "projection_dirty = TRUE, "
                // Every observation is a distinct durable record: the observation time must move
                // forward so a validated clear cannot delete a lease loss recorded while it ran.
                + "updated_at_ms = GREATEST(updated_at_ms + 1, VALUES(updated_at_ms))";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, workspaceId);
                statement.setString(2, edgeId);
                statement.setString(3, MySqlJsonCodec.writeObjectMap(
                    Map.of(ProjectionIncident.REASON_ATTRIBUTE, reason.name())
                ));
                statement.setLong(4, projectionVersion);
                statement.setLong(5, sourceWatermark);
                MySqlTemporalCodec.setInstant(statement, 6, at);
                statement.setString(7, reason.name());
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
            if (dialect == JdbcDialect.ORACLE) {
                return oracleClearProjectionIncident(connection, workspaceId, edgeId, expected);
            }
            try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE " + table + " SET projection_dirty = " + falseLiteral + ", "
                    + "attributes_json = JSON_REMOVE(COALESCE(attributes_json, JSON_OBJECT()), "
                    + "'$.\"" + ProjectionIncident.REASON_ATTRIBUTE + "\"') "
                    + "WHERE workspace_id = ? AND edge_id = ? AND projection_dirty = " + trueLiteral + " "
                    + "AND source_watermark = ? AND projection_version = ? "
                    + "AND updated_at_ms = ? "
                    + "AND " + STORED_EFFECTIVE_REASON + " = ?"
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, edgeId);
                statement.setLong(3, expected.sourceWatermark());
                statement.setLong(4, expected.projectionVersion());
                MySqlTemporalCodec.setInstant(statement, 5, expected.recordedAt());
                statement.setString(6, expected.reason().name());
                return statement.executeUpdate() > 0;
            }
        }));
        // A concurrent stricter reason or a newer fence keeps a mismatching identity; report
        // failure so the caller keeps the barrier in place.
        return cleared || !hasProjectionIncident(workspaceId, edgeId);
    }

    @Override
    public ProjectionWriteResult saveIfNewer(RelationEdgeProjection projection) {
        var value = Objects.requireNonNull(projection, "projection");
        return connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            if (value.projectionDirty()) {
                bumpQuarantineRevision(connection, value.workspaceId());
            }
            if (dialect == JdbcDialect.ORACLE) {
                return oracleSaveIfNewer(connection, value);
            }
            Current current = current(connection, value.workspaceId(), value.edgeId(), true);
            if (current != null) {
                return applyIfNewer(connection, value, current);
            }
            // FOR UPDATE cannot lock an absent row, so two writers may both observe "absent".
            // A plain INSERT lets the primary key decide: only the writer whose row survives
            // reports acceptance. The loser re-reads under the lock and applies the fence,
            // so an equal-fence concurrent write is rejected instead of merely "matched".
            try {
                insert(connection, value);
                return new ProjectionWriteResult(true, value.projectionVersion());
            } catch (SQLIntegrityConstraintViolationException duplicate) {
                Current after = current(connection, value.workspaceId(), value.edgeId(), true);
                if (after == null) {
                    throw duplicate;
                }
                return applyIfNewer(connection, value, after);
            }
        }));
    }

    private ProjectionWriteResult applyIfNewer(
        Connection connection,
        RelationEdgeProjection value,
        Current current
    ) throws SQLException {
        if (!isNewer(value.sourceWatermark(), value.projectionVersion(), current)) {
            return new ProjectionWriteResult(false, current.projectionVersion());
        }
        write(connection, value, true);
        return new ProjectionWriteResult(true, value.projectionVersion());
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
    public ProjectionCapability capability() {
        return CAPABILITY;
    }

    /**
     * Returns the capability descriptor without opening a database connection.
     *
     * @return level-A descriptor for the MySQL table backend
     */
    public static ProjectionCapability capabilityDescriptor() {
        return CAPABILITY;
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

    /**
     * The revision must move before a quarantine transition becomes visible. Callers bump inside
     * the same transaction as the transition, so a reader that samples the revision around a
     * payload can never observe the cleared state with the old number.
     */
    private void bumpQuarantineRevision(Connection connection, String workspaceId) throws SQLException {
        JdbcStatements.incrementOrInsert(
            connection,
            revisionTable,
            List.of("workspace_id"),
            List.of("revision"),
            Map.of("workspace_id", workspaceId),
            Map.of("revision", 1L),
            dialect
        );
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
        if (dialect == JdbcDialect.ORACLE) {
            return oracleWrite(connection, projection, onlyIfNewer);
        }
        String sql = (onlyIfNewer ? UPSERT_IF_NEWER : UPSERT).formatted(table);
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, projection);
            return statement.executeUpdate() > 0;
        }
    }

    /**
     * Unconditional insert used only by {@link #saveIfNewer} on the absent-row path, where the
     * duplicate-key failure is the signal that another writer won the race.
     */
    private void insert(Connection connection, RelationEdgeProjection projection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "INSERT INTO " + table + INSERT_COLUMNS
        )) {
            bind(statement, projection);
            statement.executeUpdate();
        }
    }

    private void bind(PreparedStatement statement, RelationEdgeProjection projection)
        throws SQLException {
        int index = 1;
        dialect.bindString(statement, index++, projection.workspaceId());
        dialect.bindString(statement, index++, projection.edgeId());
        dialect.bindString(statement, index++, projection.relationType());
        dialect.bindString(statement, index++, projection.directionality().name());
        dialect.bindString(statement, index++, projection.srcId());
        dialect.bindString(statement, index++, projection.tgtId());
        dialect.bindString(statement, index++, MySqlTemporalCodec.writeIntervals(projection.validityWindows()));
        MySqlTemporalCodec.setInstant(statement, index++, projection.validFrom());
        MySqlTemporalCodec.setInstant(statement, index++, projection.validTo());
        dialect.bindString(statement, index++, projection.primaryTimeKind().name());
        dialect.bindString(statement, index++, MySqlJsonCodec.writeStringList(
            projection.timeKinds().stream().map(TimeKind::name).toList()
        ));
        dialect.bindString(statement, index++, projection.timePrecision().name());
        dialect.bindBoolean(statement, index++, projection.timeUnknown());
        dialect.bindString(statement, index++, projection.status().name());
        dialect.bindString(statement, index++, MySqlJsonCodec.writeStringList(projection.assertionIds()));
        dialect.bindString(statement, index++, null);
        dialect.bindBoolean(statement, index++, projection.documentScoped());
        dialect.bindString(statement, index++, MySqlJsonCodec.writeStringList(projection.documentIds()));
        dialect.bindString(statement, index++, projection.ontologyVersion());
        dialect.bindString(statement, index++, projection.contractHash());
        statement.setDouble(index++, projection.confidence());
        dialect.bindString(statement, index++, MySqlJsonCodec.writeObjectMap(projection.attributes()));
        dialect.bindString(statement, index++, MySqlJsonCodec.writeStringList(projection.attributeConflicts()));
        dialect.bindString(statement, index++, projection.description());
        dialect.bindString(statement, index++, projection.keywords());
        statement.setDouble(index++, projection.weight());
        dialect.bindString(statement, index++, MySqlJsonCodec.writeStringList(projection.sourceChunkIds()));
        dialect.bindString(statement, index++, MySqlJsonCodec.writeStringList(projection.filePaths()));
        statement.setLong(index++, projection.projectionVersion());
        statement.setLong(index++, projection.sourceWatermark());
        dialect.bindBoolean(statement, index++, projection.tombstone());
        dialect.bindBoolean(statement, index++, projection.projectionDirty());
        MySqlTemporalCodec.setInstant(statement, index, projection.updatedAt());
    }

    /**
     * The tombstone carries the same fence as a projection: a plain insert would fail with a
     * duplicate key when a projection lands between the pre-read and this write.
     */
    private void upsertTombstone(
        Connection connection,
        String workspaceId,
        String edgeId,
        long sourceWatermark,
        long projectionVersion,
        Instant at
    ) throws SQLException {
        if (dialect == JdbcDialect.ORACLE) {
            oracleUpsertTombstone(connection, workspaceId, edgeId, sourceWatermark, projectionVersion, at);
            return;
        }
        try (PreparedStatement statement = connection.prepareStatement(
            "INSERT INTO " + table + " (workspace_id, edge_id, relation_type, directionality, "
                + "src_id, tgt_id, primary_time_kind, time_precision, status, projection_version, "
                + "source_watermark, tombstone, projection_dirty, updated_at_ms) "
                + "VALUES (?, ?, '', 'DIRECTED', '', '', 'STATE', 'UNKNOWN', 'ACTIVE', ?, ?, TRUE, FALSE, ?) "
                + "ON DUPLICATE KEY UPDATE tombstone = IF(" + NEWER + ", TRUE, tombstone), "
                // An incident parked before the delete must survive the tombstone: the edge is
                // still untrusted, and the marker attributes carry the recovery requirement.
                + "updated_at_ms = IF(" + NEWER + ", VALUES(updated_at_ms), updated_at_ms), "
                + "projection_version = IF(" + NEWER + ", VALUES(projection_version), projection_version), "
                + "source_watermark = IF(" + NEWER + ", VALUES(source_watermark), source_watermark)"
        )) {
            statement.setString(1, workspaceId);
            statement.setString(2, edgeId);
            statement.setLong(3, projectionVersion);
            statement.setLong(4, sourceWatermark);
            MySqlTemporalCodec.setInstant(statement, 5, at);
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

    private ProjectionWriteResult oracleSaveIfNewer(Connection connection, RelationEdgeProjection value)
        throws SQLException {
        for (int attempt = 0; attempt < 3; attempt++) {
            RowState state = loadState(connection, value.workspaceId(), value.edgeId(), true);
            if (state == null) {
                try {
                    insert(connection, value);
                    return new ProjectionWriteResult(true, value.projectionVersion());
                } catch (SQLException duplicate) {
                    if (!JdbcStatements.isDuplicateKey(duplicate)) {
                        throw duplicate;
                    }
                    continue;
                }
            }
            Current current = new Current(state.projectionVersion(), state.sourceWatermark());
            if (!isNewer(value.sourceWatermark(), value.projectionVersion(), current)) {
                return new ProjectionWriteResult(false, state.projectionVersion());
            }
            updateExisting(connection, value, state);
            return new ProjectionWriteResult(true, value.projectionVersion());
        }
        throw new IllegalStateException("failed to save projection after retries: " + value.edgeId());
    }

    private boolean oracleWrite(
        Connection connection,
        RelationEdgeProjection projection,
        boolean onlyIfNewer
    ) throws SQLException {
        for (int attempt = 0; attempt < 3; attempt++) {
            RowState state = loadState(connection, projection.workspaceId(), projection.edgeId(), true);
            if (state == null) {
                try {
                    insert(connection, projection);
                    return true;
                } catch (SQLException duplicate) {
                    if (!JdbcStatements.isDuplicateKey(duplicate)) {
                        throw duplicate;
                    }
                    continue;
                }
            }
            if (onlyIfNewer && !isNewer(
                projection.sourceWatermark(),
                projection.projectionVersion(),
                new Current(state.projectionVersion(), state.sourceWatermark())
            )) {
                return false;
            }
            updateExisting(connection, projection, state);
            return true;
        }
        throw new IllegalStateException("failed to write projection after retries: " + projection.edgeId());
    }

    private void updateExisting(
        Connection connection,
        RelationEdgeProjection projection,
        RowState state
    ) throws SQLException {
        Map<String, Object> values = projectionValues(projection);
        values.put(
            "attributes_json",
            oracleMergedAttributes(state.projectionDirty(), state.attributesJson(), projection)
        );
        values.put("projection_dirty", state.projectionDirty() || projection.projectionDirty());
        String sql = "UPDATE " + table + " SET "
            + MUTABLE_COLUMNS.stream().map(column -> column + " = ?").collect(Collectors.joining(", "))
            + " WHERE workspace_id = ? AND edge_id = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            int index = 1;
            for (String column : MUTABLE_COLUMNS) {
                JdbcStatements.bindValue(statement, index++, values.get(column), dialect);
            }
            JdbcStatements.bindValue(statement, index++, projection.workspaceId(), dialect);
            JdbcStatements.bindValue(statement, index, projection.edgeId(), dialect);
            statement.executeUpdate();
        }
    }

    private String oracleMergedAttributes(
        boolean storedDirty,
        String storedAttributes,
        RelationEdgeProjection incoming
    ) {
        if (!storedDirty) {
            return MySqlJsonCodec.writeObjectMap(incoming.attributes());
        }
        Map<String, Object> stored = parseAttributes(storedAttributes);
        Map<String, Object> incomingAttributes = incoming.attributes() == null
            ? Map.of()
            : incoming.attributes();
        Map<String, Object> attributes = new LinkedHashMap<>(incomingAttributes);
        boolean storedLeaseLost = ProjectionIncident.reasonOf(stored)
            == ProjectionIncident.Reason.LEASE_LOST;
        boolean incomingLeaseLost = incoming.projectionDirty()
            && ProjectionIncident.reasonOf(incomingAttributes)
            == ProjectionIncident.Reason.LEASE_LOST;
        attributes.put(
            ProjectionIncident.REASON_ATTRIBUTE,
            storedLeaseLost || incomingLeaseLost ? LEASE_LOST_REASON : DELETE_REASON
        );
        return MySqlJsonCodec.writeObjectMap(attributes);
    }

    private void oracleUpsertTombstone(
        Connection connection,
        String workspaceId,
        String edgeId,
        long sourceWatermark,
        long projectionVersion,
        Instant at
    ) throws SQLException {
        for (int attempt = 0; attempt < 3; attempt++) {
            RowState state = loadState(connection, workspaceId, edgeId, true);
            if (state == null) {
                var values = new LinkedHashMap<String, Object>();
                values.put("workspace_id", workspaceId);
                values.put("edge_id", edgeId);
                values.put("relation_type", "");
                values.put("directionality", "DIRECTED");
                values.put("src_id", "");
                values.put("tgt_id", "");
                values.put("primary_time_kind", "STATE");
                values.put("time_precision", "UNKNOWN");
                values.put("status", "ACTIVE");
                values.put("projection_version", projectionVersion);
                values.put("source_watermark", sourceWatermark);
                values.put("tombstone", true);
                values.put("projection_dirty", false);
                values.put("updated_at_ms", MySqlTemporalCodec.millis(at));
                try {
                    JdbcStatements.insert(connection, table, values, dialect);
                    return;
                } catch (SQLException duplicate) {
                    if (!JdbcStatements.isDuplicateKey(duplicate)) {
                        throw duplicate;
                    }
                    continue;
                }
            }
            if (!isNewer(
                sourceWatermark,
                projectionVersion,
                new Current(state.projectionVersion(), state.sourceWatermark())
            )) {
                return;
            }
            try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE " + table + " SET tombstone = " + trueLiteral + ", updated_at_ms = ?, "
                    + "projection_version = ?, source_watermark = ? "
                    + "WHERE workspace_id = ? AND edge_id = ?"
            )) {
                MySqlTemporalCodec.setInstant(statement, 1, at);
                statement.setLong(2, projectionVersion);
                statement.setLong(3, sourceWatermark);
                statement.setString(4, workspaceId);
                statement.setString(5, edgeId);
                statement.executeUpdate();
            }
            return;
        }
        throw new IllegalStateException("failed to write tombstone after retries: " + edgeId);
    }

    private void oracleRecordProjectionIncident(
        Connection connection,
        String workspaceId,
        String edgeId,
        ProjectionIncident.Reason reason,
        long sourceWatermark,
        long projectionVersion,
        Instant at
    ) throws SQLException {
        for (int attempt = 0; attempt < 3; attempt++) {
            RowState state = loadState(connection, workspaceId, edgeId, true);
            if (state == null) {
                var values = new LinkedHashMap<String, Object>();
                values.put("workspace_id", workspaceId);
                values.put("edge_id", edgeId);
                values.put("relation_type", "");
                values.put("directionality", "DIRECTED");
                values.put("src_id", "");
                values.put("tgt_id", "");
                values.put("primary_time_kind", "STATE");
                values.put("time_precision", "UNKNOWN");
                values.put("status", "ACTIVE");
                values.put("attributes_json", MySqlJsonCodec.writeObjectMap(
                    Map.of(ProjectionIncident.REASON_ATTRIBUTE, reason.name())
                ));
                values.put("projection_version", projectionVersion);
                values.put("source_watermark", sourceWatermark);
                values.put("tombstone", true);
                values.put("projection_dirty", true);
                values.put("updated_at_ms", MySqlTemporalCodec.millis(at));
                try {
                    JdbcStatements.insert(connection, table, values, dialect);
                    return;
                } catch (SQLException duplicate) {
                    if (!JdbcStatements.isDuplicateKey(duplicate)) {
                        throw duplicate;
                    }
                    continue;
                }
            }
            Map<String, Object> attributes = new LinkedHashMap<>(parseAttributes(state.attributesJson()));
            boolean storedLeaseLost = state.projectionDirty()
                && ProjectionIncident.reasonOf(attributes) == ProjectionIncident.Reason.LEASE_LOST;
            boolean mergedLeaseLost = storedLeaseLost
                || reason == ProjectionIncident.Reason.LEASE_LOST;
            attributes.put(
                ProjectionIncident.REASON_ATTRIBUTE,
                mergedLeaseLost ? LEASE_LOST_REASON : DELETE_REASON
            );
            long updatedAt = Math.max(
                state.updatedAtMs() + 1L,
                MySqlTemporalCodec.millis(at)
            );
            try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE " + table + " SET attributes_json = ?, projection_dirty = " + trueLiteral + ", "
                    + "updated_at_ms = ? WHERE workspace_id = ? AND edge_id = ?"
            )) {
                dialect.bindString(statement, 1, MySqlJsonCodec.writeObjectMap(attributes));
                statement.setLong(2, updatedAt);
                statement.setString(3, workspaceId);
                statement.setString(4, edgeId);
                statement.executeUpdate();
            }
            return;
        }
        throw new IllegalStateException("failed to record projection incident: " + edgeId);
    }

    private boolean oracleClearProjectionIncident(
        Connection connection,
        String workspaceId,
        String edgeId,
        ProjectionIncident expected
    ) throws SQLException {
        RowState state = loadState(connection, workspaceId, edgeId, true);
        if (state == null || !state.projectionDirty()) {
            return false;
        }
        Map<String, Object> attributes = new LinkedHashMap<>(parseAttributes(state.attributesJson()));
        ProjectionIncident.Reason storedReason = ProjectionIncident.reasonOf(attributes);
        if (state.sourceWatermark() != expected.sourceWatermark()
            || state.projectionVersion() != expected.projectionVersion()
            || state.updatedAtMs() != expected.recordedAt().toEpochMilli()
            || storedReason != expected.reason()) {
            return false;
        }
        attributes.remove(ProjectionIncident.REASON_ATTRIBUTE);
        try (PreparedStatement statement = connection.prepareStatement(
            "UPDATE " + table + " SET projection_dirty = " + falseLiteral + ", attributes_json = ? "
                + "WHERE workspace_id = ? AND edge_id = ?"
        )) {
            dialect.bindString(statement, 1, MySqlJsonCodec.writeObjectMap(attributes));
            statement.setString(2, workspaceId);
            statement.setString(3, edgeId);
            statement.executeUpdate();
        }
        return true;
    }

    private RowState loadState(
        Connection connection,
        String workspaceId,
        String edgeId,
        boolean forUpdate
    ) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT projection_dirty, attributes_json, projection_version, source_watermark, updated_at_ms "
                + "FROM " + table + " WHERE workspace_id = ? AND edge_id = ?"
                + (forUpdate ? " FOR UPDATE" : "")
        )) {
            statement.setString(1, workspaceId);
            statement.setString(2, edgeId);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return null;
                }
                return new RowState(
                    dialect.readBoolean(resultSet, "projection_dirty"),
                    resultSet.getString("attributes_json"),
                    resultSet.getLong("projection_version"),
                    resultSet.getLong("source_watermark"),
                    resultSet.getLong("updated_at_ms")
                );
            }
        }
    }

    private static Map<String, Object> parseAttributes(String attributesJson) {
        return attributesJson == null || attributesJson.isBlank()
            ? Map.of()
            : MySqlJsonCodec.readObjectMap(attributesJson);
    }

    private Map<String, Object> projectionValues(RelationEdgeProjection projection) {
        var values = new LinkedHashMap<String, Object>();
        values.put("workspace_id", projection.workspaceId());
        values.put("edge_id", projection.edgeId());
        values.put("relation_type", projection.relationType());
        values.put("directionality", projection.directionality().name());
        values.put("src_id", projection.srcId());
        values.put("tgt_id", projection.tgtId());
        values.put("validity_windows_json", MySqlTemporalCodec.writeIntervals(projection.validityWindows()));
        values.put("valid_from_ms", MySqlTemporalCodec.millis(projection.validFrom()));
        values.put("valid_to_ms", MySqlTemporalCodec.millis(projection.validTo()));
        values.put("primary_time_kind", projection.primaryTimeKind().name());
        values.put("time_kinds_json", MySqlJsonCodec.writeStringList(
            projection.timeKinds().stream().map(TimeKind::name).toList()
        ));
        values.put("time_precision", projection.timePrecision().name());
        values.put("time_unknown", projection.timeUnknown());
        values.put("status", projection.status().name());
        values.put("assertion_ids_json", MySqlJsonCodec.writeStringList(projection.assertionIds()));
        values.put("fact_ids_json", null);
        values.put("document_scoped", projection.documentScoped());
        values.put("document_ids_json", MySqlJsonCodec.writeStringList(projection.documentIds()));
        values.put("ontology_version", projection.ontologyVersion());
        values.put("contract_hash", projection.contractHash());
        values.put("confidence", projection.confidence());
        values.put("attributes_json", MySqlJsonCodec.writeObjectMap(projection.attributes()));
        values.put("attribute_conflicts_json", MySqlJsonCodec.writeStringList(projection.attributeConflicts()));
        values.put("description", projection.description());
        values.put("keywords", projection.keywords());
        values.put("weight", projection.weight());
        values.put("source_chunk_ids_json", MySqlJsonCodec.writeStringList(projection.sourceChunkIds()));
        values.put("file_paths_json", MySqlJsonCodec.writeStringList(projection.filePaths()));
        values.put("projection_version", projection.projectionVersion());
        values.put("source_watermark", projection.sourceWatermark());
        values.put("tombstone", projection.tombstone());
        values.put("projection_dirty", projection.projectionDirty());
        values.put("updated_at_ms", MySqlTemporalCodec.millis(projection.updatedAt()));
        return values;
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /**
     * A tombstone-shaped incident marker carries no payload, so every JSON column is NULL. Reading
     * it must not fail: the registry belongs to the row and the payload columns are simply empty.
     */
    private RelationEdgeProjection read(ResultSet resultSet) throws SQLException {
        Set<TimeKind> timeKinds = new LinkedHashSet<>();
        for (String kind : readStrings(resultSet, "time_kinds_json")) {
            timeKinds.add(TimeKind.valueOf(kind));
        }
        String attributes = resultSet.getString("attributes_json");
        return new RelationEdgeProjection(
            resultSet.getString("edge_id"),
            resultSet.getString("workspace_id"),
            nullToEmpty(resultSet.getString("relation_type")),
            Directionality.valueOf(resultSet.getString("directionality")),
            nullToEmpty(resultSet.getString("src_id")),
            nullToEmpty(resultSet.getString("tgt_id")),
            MySqlTemporalCodec.readIntervals(resultSet.getString("validity_windows_json")),
            MySqlTemporalCodec.instant(resultSet, "valid_from_ms"),
            MySqlTemporalCodec.instant(resultSet, "valid_to_ms"),
            TimeKind.valueOf(resultSet.getString("primary_time_kind")),
            timeKinds,
            TimePrecision.valueOf(resultSet.getString("time_precision")),
            dialect.readBoolean(resultSet, "time_unknown"),
            EdgeStatus.valueOf(resultSet.getString("status")),
            readStrings(resultSet, "assertion_ids_json"),
            resultSet.getString("ontology_version"),
            resultSet.getString("contract_hash"),
            resultSet.getDouble("confidence"),
            attributes == null || attributes.isBlank() ? Map.of() : MySqlJsonCodec.readObjectMap(attributes),
            readStrings(resultSet, "attribute_conflicts_json"),
            resultSet.getString("description"),
            resultSet.getString("keywords"),
            resultSet.getDouble("weight"),
            readStrings(resultSet, "source_chunk_ids_json"),
            readStrings(resultSet, "file_paths_json"),
            resultSet.getLong("projection_version"),
            MySqlTemporalCodec.instant(resultSet, "updated_at_ms"),
            resultSet.getLong("source_watermark"),
            dialect.readBoolean(resultSet, "tombstone"),
            dialect.readBoolean(resultSet, "projection_dirty"),
            dialect.readBoolean(resultSet, "document_scoped"),
            readStrings(resultSet, "document_ids_json")
        );
    }

    private static List<String> readStrings(ResultSet resultSet, String column) throws SQLException {
        String value = resultSet.getString(column);
        return value == null || value.isBlank() ? List.of() : MySqlJsonCodec.readStringList(value);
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

    private record RowState(
        boolean projectionDirty,
        String attributesJson,
        long projectionVersion,
        long sourceWatermark,
        long updatedAtMs
    ) {
    }

    @FunctionalInterface
    private interface SqlSupplier<T> {
        T get() throws SQLException;
    }
}
