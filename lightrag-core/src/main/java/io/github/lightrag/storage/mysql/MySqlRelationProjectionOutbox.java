package io.github.lightrag.storage.mysql;

import io.github.lightrag.storage.jdbc.JdbcDialect;
import io.github.lightrag.storage.jdbc.JdbcStatements;
import io.github.lightrag.storage.jdbc.SqlStorageConfig;

import io.github.lightrag.temporal.ProjectionEvent;
import io.github.lightrag.temporal.RelationProjectionOutbox;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalValidationException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * MySQL projection outbox. Claiming uses {@code FOR UPDATE SKIP LOCKED} inside one transaction and
 * bumps the lease generation, which acts as the fencing token for every completion call.
 */
public final class MySqlRelationProjectionOutbox implements RelationProjectionOutbox {

    public static final int DEFAULT_MAX_ATTEMPTS = 8;
    public static final Duration BASE_BACKOFF = Duration.ofSeconds(1);
    public static final Duration MAX_BACKOFF = Duration.ofMinutes(5);

    private static final String COLUMNS =
        "workspace_id, event_id, edge_id, assertion_id, fact_id, event_type, event_key, "
            + "payload_version, source_watermark, projection_version, attempts, next_attempt_at, "
            + "last_error, lease_owner, lease_until, lease_generation, tombstone, dead_letter, "
            + "processed_at, created_at";

    private final MySqlJdbcConnectionAccess connectionAccess;
    private final String table;
    private final String revisionTable;
    private final JdbcDialect dialect;
    private final String trueLiteral;
    private final String falseLiteral;

    public MySqlRelationProjectionOutbox(DataSource dataSource, SqlStorageConfig config) {
        this(MySqlJdbcConnectionAccess.forDataSource(dataSource), config);
    }

    MySqlRelationProjectionOutbox(MySqlJdbcConnectionAccess connectionAccess, SqlStorageConfig config) {
        var storageConfig = Objects.requireNonNull(config, "config");
        this.connectionAccess = Objects.requireNonNull(connectionAccess, "connectionAccess");
        this.table = storageConfig.qualifiedTableName("relation_projection_outbox");
        this.revisionTable = storageConfig.qualifiedTableName(
            "relation_projection_quarantine_revision"
        );
        this.dialect = storageConfig.dialect();
        this.trueLiteral = dialect.booleanLiteral(true);
        this.falseLiteral = dialect.booleanLiteral(false);
    }

    @Override
    public void enqueue(ProjectionEvent event) {
        var value = Objects.requireNonNull(event, "event");
        connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            ProjectionEvent existing = findByKey(connection, value.workspaceId(), value.eventKey());
            if (existing == null) {
                existing = findById(connection, value.workspaceId(), value.eventId());
            }
            if (existing != null) {
                if (!samePayload(existing, value)) {
                    throw new TemporalValidationException(
                        TemporalDiagnostics.CARDINALITY_CONFLICT,
                        "projection outbox eventKey already exists with a different payload: "
                            + value.eventKey()
                    );
                }
                return null;
            }
            insert(connection, value);
            return null;
        }));
    }

    @Override
    public List<ProjectionEvent> list(String workspaceId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT " + COLUMNS + " FROM " + table + " WHERE workspace_id = ? ORDER BY event_id"
            )) {
                statement.setString(1, workspaceId);
                try (ResultSet resultSet = statement.executeQuery()) {
                    List<ProjectionEvent> result = new ArrayList<>();
                    while (resultSet.next()) {
                        result.add(read(resultSet));
                    }
                    return List.copyOf(result);
                }
            }
        });
    }

    @Override
    public void replaceAll(String workspaceId, List<ProjectionEvent> events) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(events, "events");
        connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            bumpQuarantineRevision(connection, workspaceId);
            try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM " + table + " WHERE workspace_id = ?"
            )) {
                statement.setString(1, workspaceId);
                statement.executeUpdate();
            }
            for (ProjectionEvent event : events) {
                if (!workspaceId.equals(event.workspaceId())) {
                    throw new TemporalValidationException(
                        TemporalDiagnostics.CORRECTION_SCOPE_MISMATCH,
                        "outbox event " + event.eventId() + " belongs to workspace "
                            + event.workspaceId() + " instead of " + workspaceId
                    );
                }
                insert(connection, event);
            }
            return null;
        }));
    }

    private void insert(Connection connection, ProjectionEvent value) throws SQLException {
        Instant now = Instant.now();
        var values = new java.util.LinkedHashMap<String, Object>();
        values.put("workspace_id", value.workspaceId());
        values.put("event_id", value.eventId());
        values.put("edge_id", value.edgeId());
        values.put("assertion_id", value.assertionId());
        values.put("fact_id", value.factId());
        values.put("event_type", value.eventType());
        values.put("event_key", value.eventKey());
        values.put("payload_version", value.payloadVersion());
        values.put("source_watermark", value.sourceWatermark());
        values.put("projection_version", value.projectionVersion() < 0 ? null : value.projectionVersion());
        values.put("attempts", value.attempts());
        values.put("next_attempt_at", MySqlTemporalCodec.millis(value.nextAttemptAt()));
        values.put("last_error", null);
        values.put("lease_owner", null);
        values.put("lease_until", null);
        values.put("lease_generation", 0L);
        values.put("tombstone", value.tombstone());
        values.put("dead_letter", false);
        values.put("processed_at", null);
        values.put("created_at", MySqlTemporalCodec.millis(now));
        JdbcStatements.insert(connection, table, values, dialect);
    }

    @Override
    public List<ProjectionEvent> claim(
        String workspaceId,
        int batchSize,
        String leaseOwner,
        Instant leaseUntil
    ) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(leaseOwner, "leaseOwner");
        Objects.requireNonNull(leaseUntil, "leaseUntil");
        if (batchSize <= 0) {
            return List.of();
        }
        Instant now = Instant.now();
        return connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            List<ProjectionEvent> selected = dialect.supportsLimitWithForUpdate()
                ? selectAndLockClaimBatch(connection, workspaceId, batchSize, now)
                : selectClaimCandidatesThenLock(connection, workspaceId, batchSize, now);
            List<ProjectionEvent> claimed = new ArrayList<>(selected.size());
            for (ProjectionEvent event : selected) {
                long generation = event.leaseGeneration() + 1L;
                try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE " + table
                        + " SET lease_owner = ?, lease_until = ?, lease_generation = ?"
                        + " WHERE workspace_id = ? AND event_id = ?"
                )) {
                    statement.setString(1, leaseOwner);
                    MySqlTemporalCodec.setInstant(statement, 2, leaseUntil);
                    statement.setLong(3, generation);
                    statement.setString(4, workspaceId);
                    statement.setString(5, event.eventId());
                    statement.executeUpdate();
                }
                claimed.add(event.claimed(leaseOwner, generation, leaseUntil));
            }
            return List.copyOf(claimed);
        }));
    }

    private List<ProjectionEvent> selectAndLockClaimBatch(
        Connection connection,
        String workspaceId,
        int batchSize,
        Instant now
    ) throws SQLException {
        List<ProjectionEvent> selected = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT " + COLUMNS + " FROM " + table
                + " WHERE workspace_id = ?"
                + " AND processed_at IS NULL AND dead_letter = " + falseLiteral
                + " AND (next_attempt_at IS NULL OR next_attempt_at <= ?)"
                + " AND (lease_until IS NULL OR lease_until <= ?)"
                + " ORDER BY created_at ASC, event_id ASC"
                + dialect.limitClause(batchSize)
                + dialect.selectForUpdateSkipLockedClause()
        )) {
            statement.setString(1, workspaceId);
            MySqlTemporalCodec.setInstant(statement, 2, now);
            MySqlTemporalCodec.setInstant(statement, 3, now);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    selected.add(read(resultSet));
                }
            }
        }
        return selected;
    }

    private List<ProjectionEvent> selectClaimCandidatesThenLock(
        Connection connection,
        String workspaceId,
        int batchSize,
        Instant now
    ) throws SQLException {
        List<String> candidateIds = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT event_id FROM " + table
                + " WHERE workspace_id = ?"
                + " AND processed_at IS NULL AND dead_letter = " + falseLiteral
                + " AND (next_attempt_at IS NULL OR next_attempt_at <= ?)"
                + " AND (lease_until IS NULL OR lease_until <= ?)"
                + " ORDER BY created_at ASC, event_id ASC"
                + dialect.limitClause(batchSize)
        )) {
            statement.setString(1, workspaceId);
            MySqlTemporalCodec.setInstant(statement, 2, now);
            MySqlTemporalCodec.setInstant(statement, 3, now);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    candidateIds.add(resultSet.getString(1));
                }
            }
        }
        if (candidateIds.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(", ", java.util.Collections.nCopies(candidateIds.size(), "?"));
        Map<String, ProjectionEvent> lockedById = new HashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT " + COLUMNS + " FROM " + table
                + " WHERE workspace_id = ? AND event_id IN (" + placeholders + ")"
                + " AND processed_at IS NULL AND dead_letter = " + falseLiteral
                + " AND (next_attempt_at IS NULL OR next_attempt_at <= ?)"
                + " AND (lease_until IS NULL OR lease_until <= ?)"
                + dialect.selectForUpdateSkipLockedClause()
        )) {
            statement.setString(1, workspaceId);
            int index = 2;
            for (String candidateId : candidateIds) {
                statement.setString(index++, candidateId);
            }
            MySqlTemporalCodec.setInstant(statement, index++, now);
            MySqlTemporalCodec.setInstant(statement, index, now);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    ProjectionEvent event = read(resultSet);
                    lockedById.put(event.eventId(), event);
                }
            }
        }
        List<ProjectionEvent> selected = new ArrayList<>(lockedById.size());
        for (String candidateId : candidateIds) {
            ProjectionEvent event = lockedById.get(candidateId);
            if (event != null) {
                selected.add(event);
            }
        }
        return selected;
    }

    @Override
    public boolean isLeaseValid(
        String workspaceId,
        String eventId,
        String leaseOwner,
        long leaseGeneration
    ) {
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM " + table
                    + " WHERE workspace_id = ? AND event_id = ?"
                    + " AND processed_at IS NULL AND dead_letter = " + falseLiteral
                    + " AND lease_owner = ? AND lease_generation = ? AND lease_until > ?"
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, eventId);
                statement.setString(3, leaseOwner);
                statement.setLong(4, leaseGeneration);
                MySqlTemporalCodec.setInstant(statement, 5, Instant.now());
                try (ResultSet resultSet = statement.executeQuery()) {
                    return resultSet.next();
                }
            }
        });
    }

    @Override
    public <T> Optional<T> withLease(
        String workspaceId,
        String eventId,
        String leaseOwner,
        long leaseGeneration,
        Supplier<T> action
    ) {
        Objects.requireNonNull(action, "action");
        return connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM " + table
                    + " WHERE workspace_id = ? AND event_id = ?"
                    + " AND processed_at IS NULL AND dead_letter = " + falseLiteral
                    + " AND lease_owner = ? AND lease_generation = ? AND lease_until > ?"
                    + " FOR UPDATE"
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, eventId);
                statement.setString(3, leaseOwner);
                statement.setLong(4, leaseGeneration);
                MySqlTemporalCodec.setInstant(statement, 5, Instant.now());
                try (ResultSet resultSet = statement.executeQuery()) {
                    if (!resultSet.next()) {
                        return Optional.empty();
                    }
                }
            }
            return Optional.ofNullable(action.get());
        }));
    }

    @Override
    public boolean markProcessed(
        String workspaceId,
        String eventId,
        String leaseOwner,
        long leaseGeneration,
        Instant at
    ) {
        Objects.requireNonNull(at, "at");
        return connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            boolean wasUncertain;
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT projection_uncertain FROM " + table
                    + " WHERE workspace_id = ? AND event_id = ?"
                    + " AND lease_owner = ? AND lease_generation = ?"
                    + " AND lease_until > ? FOR UPDATE"
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, eventId);
                statement.setString(3, leaseOwner);
                statement.setLong(4, leaseGeneration);
                MySqlTemporalCodec.setInstant(statement, 5, Instant.now());
                try (ResultSet resultSet = statement.executeQuery()) {
                    if (!resultSet.next()) {
                        return false;
                    }
                    wasUncertain = dialect.readBoolean(resultSet, 1);
                }
            }
            try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE " + table
                    + " SET processed_at = ?, projection_uncertain = " + falseLiteral + ","
                    + " lease_owner = NULL, lease_until = NULL"
                    + " WHERE workspace_id = ? AND event_id = ?"
                    + " AND lease_owner = ? AND lease_generation = ?"
                    + " AND lease_until > ?"
            )) {
                MySqlTemporalCodec.setInstant(statement, 1, at);
                statement.setString(2, workspaceId);
                statement.setString(3, eventId);
                statement.setString(4, leaseOwner);
                statement.setLong(5, leaseGeneration);
                MySqlTemporalCodec.setInstant(statement, 6, Instant.now());
                if (statement.executeUpdate() == 0) {
                    return false;
                }
            }
            // Only clearing a real obligation is a quarantine transition; ordinary completions
            // must not move the revision or every backlog drain would invalidate readers.
            if (wasUncertain) {
                bumpQuarantineRevision(connection, workspaceId);
            }
            return true;
        }));
    }

    @Override
    public boolean markFailed(
        String workspaceId,
        String eventId,
        String leaseOwner,
        long leaseGeneration,
        String error,
        Instant nextAttemptAt
    ) {
        return connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            Integer attempts = null;
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT attempts FROM " + table
                    + " WHERE workspace_id = ? AND event_id = ?"
                    + " AND processed_at IS NULL AND dead_letter = " + falseLiteral
                    + " AND lease_owner = ? AND lease_generation = ?"
                    + " AND lease_until > ?"
                    + " FOR UPDATE"
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, eventId);
                statement.setString(3, leaseOwner);
                statement.setLong(4, leaseGeneration);
                MySqlTemporalCodec.setInstant(statement, 5, Instant.now());
                try (ResultSet resultSet = statement.executeQuery()) {
                    if (resultSet.next()) {
                        attempts = resultSet.getInt(1);
                    }
                }
            }
            if (attempts == null) {
                return false;
            }
            int newAttempts = attempts + 1;
            Instant retryAt = nextAttemptAt != null ? nextAttemptAt : backoff(Instant.now(), newAttempts);
            boolean deadLetter = newAttempts >= DEFAULT_MAX_ATTEMPTS;
            try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE " + table
                    + " SET attempts = ?, next_attempt_at = ?, last_error = ?, dead_letter = ?,"
                    + " lease_owner = NULL, lease_until = NULL"
                    + " WHERE workspace_id = ? AND event_id = ?"
                    + " AND lease_owner = ? AND lease_generation = ?"
                    + " AND lease_until > ?"
            )) {
                statement.setInt(1, newAttempts);
                MySqlTemporalCodec.setInstant(statement, 2, retryAt);
                dialect.bindString(statement, 3, error);
                dialect.bindBoolean(statement, 4, deadLetter);
                statement.setString(5, workspaceId);
                statement.setString(6, eventId);
                statement.setString(7, leaseOwner);
                statement.setLong(8, leaseGeneration);
                MySqlTemporalCodec.setInstant(statement, 9, Instant.now());
                return statement.executeUpdate() > 0;
            }
        }));
    }

    @Override
    public boolean releaseLease(
        String workspaceId,
        String eventId,
        String leaseOwner,
        long leaseGeneration
    ) {
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE " + table
                    + " SET lease_owner = NULL, lease_until = NULL"
                    + " WHERE workspace_id = ? AND event_id = ?"
                    + " AND lease_owner = ? AND lease_generation = ?"
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, eventId);
                statement.setString(3, leaseOwner);
                statement.setLong(4, leaseGeneration);
                return statement.executeUpdate() > 0;
            }
        });
    }

    @Override
    public boolean markProjectionUncertain(String workspaceId, String eventId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(eventId, "eventId");
        return connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            int updated;
            try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE " + table + " SET projection_uncertain = " + trueLiteral
                    + " WHERE workspace_id = ? AND event_id = ?"
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, eventId);
                updated = statement.executeUpdate();
            }
            if (updated > 0) {
                bumpQuarantineRevision(connection, workspaceId);
            }
            return updated > 0;
        }));
    }

    @Override
    public Set<String> unsettledProjectionEdges(String workspaceId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT DISTINCT edge_id FROM " + table
                    + " WHERE workspace_id = ? AND projection_uncertain = " + trueLiteral
            )) {
                statement.setString(1, workspaceId);
                try (ResultSet resultSet = statement.executeQuery()) {
                    Set<String> edges = new java.util.LinkedHashSet<>();
                    while (resultSet.next()) {
                        edges.add(resultSet.getString(1));
                    }
                    return Set.copyOf(edges);
                }
            }
        });
    }

    @Override
    public boolean clearProjectionUncertain(String workspaceId, String edgeId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(edgeId, "edgeId");
        return connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            int updated;
            try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE " + table + " SET projection_uncertain = " + falseLiteral
                    + " WHERE workspace_id = ? AND edge_id = ? AND projection_uncertain = " + trueLiteral
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, edgeId);
                updated = statement.executeUpdate();
            }
            if (updated > 0) {
                bumpQuarantineRevision(connection, workspaceId);
            }
            return true;
        }));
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
    public long lag(String workspaceId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM " + table
                    + " WHERE workspace_id = ? AND processed_at IS NULL AND dead_letter = " + falseLiteral
            )) {
                statement.setString(1, workspaceId);
                try (ResultSet resultSet = statement.executeQuery()) {
                    resultSet.next();
                    return resultSet.getLong(1);
                }
            }
        });
    }

    private ProjectionEvent findByKey(Connection connection, String workspaceId, String eventKey)
        throws SQLException {
        return findOne(connection, workspaceId, "event_key", eventKey);
    }

    private ProjectionEvent findById(Connection connection, String workspaceId, String eventId)
        throws SQLException {
        return findOne(connection, workspaceId, "event_id", eventId);
    }

    private ProjectionEvent findOne(Connection connection, String workspaceId, String column, String value)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT " + COLUMNS + " FROM " + table + " WHERE workspace_id = ? AND " + column + " = ?"
        )) {
            statement.setString(1, workspaceId);
            statement.setString(2, value);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? read(resultSet) : null;
            }
        }
    }

    private ProjectionEvent read(ResultSet resultSet) throws SQLException {
        return new ProjectionEvent(
            resultSet.getString("workspace_id"),
            resultSet.getString("event_id"),
            resultSet.getString("edge_id"),
            resultSet.getString("assertion_id"),
            resultSet.getString("fact_id"),
            resultSet.getString("event_type"),
            resultSet.getString("event_key"),
            resultSet.getLong("payload_version"),
            resultSet.getLong("source_watermark"),
            resultSet.getInt("attempts"),
            resultSet.getString("lease_owner"),
            resultSet.getLong("lease_generation"),
            resultSet.getLong("projection_version"),
            MySqlTemporalCodec.instant(resultSet, "next_attempt_at"),
            dialect.readBoolean(resultSet, "tombstone")
        );
    }

    private static boolean samePayload(ProjectionEvent left, ProjectionEvent right) {
        return left.eventId().equals(right.eventId())
            && left.edgeId().equals(right.edgeId())
            && left.assertionId().equals(right.assertionId())
            && left.factId().equals(right.factId())
            && left.eventType().equals(right.eventType())
            && left.payloadVersion() == right.payloadVersion()
            && left.sourceWatermark() == right.sourceWatermark()
            && left.projectionVersion() == right.projectionVersion()
            && left.tombstone() == right.tombstone();
    }

    private void bumpQuarantineRevision(Connection connection, String workspaceId) throws SQLException {
        JdbcStatements.incrementOrInsert(
            connection,
            revisionTable,
            List.of("workspace_id"),
            List.of("revision"),
            java.util.Map.of("workspace_id", workspaceId),
            java.util.Map.of("revision", 1L),
            dialect
        );
    }

    private static void setLong(PreparedStatement statement, int index, long value) throws SQLException {
        if (value < 0) {
            statement.setNull(index, java.sql.Types.BIGINT);
        } else {
            statement.setLong(index, value);
        }
    }

    public static Instant backoff(Instant now, int attempts) {
        int exponent = Math.min(Math.max(attempts - 1, 0), 30);
        long seconds = Math.min(1L << exponent, MAX_BACKOFF.toSeconds());
        return now.plusSeconds(seconds);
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

    @FunctionalInterface
    private interface SqlSupplier<T> {
        T get() throws SQLException;
    }
}
