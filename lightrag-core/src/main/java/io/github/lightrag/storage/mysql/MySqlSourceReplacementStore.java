package io.github.lightrag.storage.mysql;

import io.github.lightrag.storage.jdbc.JdbcDialect;
import io.github.lightrag.storage.jdbc.JdbcStatements;
import io.github.lightrag.storage.jdbc.SqlStorageConfig;

import io.github.lightrag.temporal.ReplacementStatus;
import io.github.lightrag.temporal.SourceReplacement;
import io.github.lightrag.temporal.SourceReplacementStore;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * MySQL replacement ledger. The row is keyed by {@code (workspace_id, operation_id)} so repeated
 * registration of one operation converges on the stored row instead of appending duplicates, and
 * re-registration unions the replaced chunk ids because a retry that observes an already emptied
 * document still owns the chunks the first attempt deleted.
 *
 * <p>Timestamps are epoch milliseconds and the chunk set is a native {@code JSON} array, matching
 * the rest of the MySQL temporal tables. Terminal statuses are only reachable from
 * {@code REGISTERED}: {@link #markApplied} and {@link #markFailed} are single conditional updates,
 * so a late retry cannot reopen a converged operation.</p>
 */
public final class MySqlSourceReplacementStore implements SourceReplacementStore {

    private static final String COLUMNS =
        "workspace_id, operation_id, document_id, replaced_chunk_ids_json, status, reason, actor, "
            + "task_id, registered_at_ms, completed_at_ms, failure_reason";

    private final MySqlJdbcConnectionAccess connectionAccess;
    private final String replacementTable;
    private final JdbcDialect dialect;

    public MySqlSourceReplacementStore(DataSource dataSource, SqlStorageConfig config) {
        this(MySqlJdbcConnectionAccess.forDataSource(dataSource), config);
    }

    MySqlSourceReplacementStore(MySqlJdbcConnectionAccess connectionAccess, SqlStorageConfig config) {
        this.connectionAccess = Objects.requireNonNull(connectionAccess, "connectionAccess");
        var storageConfig = Objects.requireNonNull(config, "config");
        this.replacementTable = storageConfig.qualifiedTableName("relation_source_replacement");
        this.dialect = storageConfig.dialect();
    }

    @Override
    public SourceReplacement register(SourceReplacement replacement) {
        var record = Objects.requireNonNull(replacement, "replacement");
        return connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            insertIgnoringDuplicate(connection, record);
            SourceReplacement stored = requireStored(connection, record.workspaceId(), record.operationId());
            if (stored.status() != ReplacementStatus.REGISTERED) {
                // Terminal operations are immutable: their chunk set already converged.
                return stored;
            }
            SourceReplacement merged = stored.mergeChunkIds(record.replacedChunkIds());
            if (merged.replacedChunkIds().equals(stored.replacedChunkIds())) {
                return stored;
            }
            mergeChunkIds(connection, stored, merged.replacedChunkIds());
            return requireStored(connection, stored.workspaceId(), stored.operationId());
        }));
    }

    @Override
    public Optional<SourceReplacement> find(String workspaceId, String operationId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(operationId, "operationId");
        return connectionAccess.withConnection(connection -> find(connection, workspaceId, operationId));
    }

    @Override
    public List<SourceReplacement> findPending(String workspaceId, String documentId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(documentId, "documentId");
        return connectionAccess.withConnection(connection -> read(
            connection,
            "workspace_id = ? AND document_id = ? AND status = 'REGISTERED'",
            List.of(workspaceId, documentId)
        ));
    }

    @Override
    public List<SourceReplacement> findByDocument(String workspaceId, String documentId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(documentId, "documentId");
        return connectionAccess.withConnection(connection -> read(
            connection,
            "workspace_id = ? AND document_id = ?",
            List.of(workspaceId, documentId)
        ));
    }

    @Override
    public List<SourceReplacement> findRegistered(String workspaceId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        return connectionAccess.withConnection(connection -> read(
            connection,
            "workspace_id = ? AND status = 'REGISTERED'",
            List.of(workspaceId)
        ));
    }

    @Override
    public List<SourceReplacement> findAll(String workspaceId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        return connectionAccess.withConnection(connection -> read(connection, "workspace_id = ?", List.of(workspaceId)));
    }

    @Override
    public boolean markApplied(String workspaceId, String operationId, Instant at) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(at, "at");
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                """
                UPDATE %s
                SET status = 'APPLIED', completed_at_ms = ?, failure_reason = NULL
                WHERE workspace_id = ?
                  AND operation_id = ?
                  AND status = 'REGISTERED'
                """.formatted(replacementTable)
            )) {
                MySqlTemporalCodec.setInstant(statement, 1, at);
                statement.setString(2, workspaceId);
                statement.setString(3, operationId);
                return statement.executeUpdate() > 0;
            }
        });
    }

    @Override
    public boolean markFailed(String workspaceId, String operationId, Instant at, String reason) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(at, "at");
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                """
                UPDATE %s
                SET status = 'FAILED', completed_at_ms = ?, failure_reason = ?
                WHERE workspace_id = ?
                  AND operation_id = ?
                  AND status = 'REGISTERED'
                """.formatted(replacementTable)
            )) {
                MySqlTemporalCodec.setInstant(statement, 1, at);
                dialect.bindString(statement, 2, reason);
                statement.setString(3, workspaceId);
                statement.setString(4, operationId);
                return statement.executeUpdate() > 0;
            }
        });
    }

    @Override
    public boolean reopenFailedForRetry(String workspaceId, String operationId, Instant at) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(at, "at");
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                """
                UPDATE %s
                SET status = 'REGISTERED', completed_at_ms = NULL, failure_reason = NULL
                WHERE workspace_id = ?
                  AND operation_id = ?
                  AND status = 'FAILED'
                """.formatted(replacementTable)
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, operationId);
                return statement.executeUpdate() > 0;
            }
        });
    }

    @Override
    public long deleteTerminalBefore(
        String workspaceId,
        Instant cutoff,
        int limit,
        Set<ReplacementStatus> statuses
    ) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(cutoff, "cutoff");
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive");
        }
        List<ReplacementStatus> removable = ReplacementStatus.terminalStatuses(statuses);
        return connectionAccess.withConnection(connection -> deleteTerminalLimited(
            connection, workspaceId, cutoff, limit, removable
        ));
    }

    @Override
    public long purgeTerminalBefore(
        Instant cutoff,
        int limit,
        Set<ReplacementStatus> statuses
    ) {
        Objects.requireNonNull(cutoff, "cutoff");
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive");
        }
        List<ReplacementStatus> removable = ReplacementStatus.terminalStatuses(statuses);
        return connectionAccess.withConnection(connection -> deleteTerminalLimited(
            connection, null, cutoff, limit, removable
        ));
    }

    @Override
    public List<String> findRegisteredWorkspaces() {
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                """
                SELECT DISTINCT workspace_id
                FROM %s
                WHERE status = 'REGISTERED'
                ORDER BY workspace_id
                """.formatted(replacementTable)
            );
                 ResultSet resultSet = statement.executeQuery()) {
                List<String> workspaces = new ArrayList<>();
                while (resultSet.next()) {
                    workspaces.add(resultSet.getString(1));
                }
                return workspaces;
            }
        });
    }

    private void insertIgnoringDuplicate(Connection connection, SourceReplacement record) throws SQLException {
        var values = new java.util.LinkedHashMap<String, Object>();
        values.put("workspace_id", record.workspaceId());
        values.put("operation_id", record.operationId());
        values.put("document_id", record.documentId());
        values.put("replaced_chunk_ids_json", MySqlTemporalCodec.writeStringList(record.replacedChunkIds()));
        values.put("status", record.status().name());
        values.put("reason", record.reason());
        values.put("actor", record.actor());
        values.put("task_id", record.taskId());
        values.put("registered_at_ms", MySqlTemporalCodec.millis(record.registeredAt()));
        values.put("completed_at_ms", MySqlTemporalCodec.millis(record.completedAt()));
        values.put("failure_reason", record.failureReason());
        JdbcStatements.insertIfAbsent(connection, replacementTable, values, dialect);
    }

    private long deleteTerminalLimited(
        Connection connection,
        String workspaceId,
        Instant cutoff,
        int limit,
        List<ReplacementStatus> statuses
    ) throws SQLException {
        String where = "status IN (" + String.join(", ", java.util.Collections.nCopies(statuses.size(), "?")) + ")"
            + " AND completed_at_ms < ?";
        if (workspaceId != null) {
            where = "workspace_id = ? AND " + where;
        }
        List<String[]> keys = new ArrayList<>();
        String selectSql = "SELECT workspace_id, operation_id FROM " + replacementTable + " WHERE " + where
            + " ORDER BY completed_at_ms, operation_id" + dialect.limitClause(limit);
        try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
            int index = 1;
            if (workspaceId != null) {
                statement.setString(index++, workspaceId);
            }
            for (ReplacementStatus status : statuses) {
                statement.setString(index++, status.name());
            }
            MySqlTemporalCodec.setInstant(statement, index, cutoff);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    keys.add(new String[] {resultSet.getString(1), resultSet.getString(2)});
                }
            }
        }
        if (keys.isEmpty()) {
            return 0L;
        }
        long deleted = 0L;
        try (PreparedStatement delete = connection.prepareStatement(
            "DELETE FROM " + replacementTable + " WHERE workspace_id = ? AND operation_id = ?"
        )) {
            for (String[] key : keys) {
                delete.setString(1, key[0]);
                delete.setString(2, key[1]);
                deleted += delete.executeUpdate();
            }
        }
        return deleted;
    }

    private void mergeChunkIds(Connection connection, SourceReplacement stored, List<String> chunkIds)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            """
            UPDATE %s
            SET replaced_chunk_ids_json = ?
            WHERE workspace_id = ?
              AND operation_id = ?
              AND status = 'REGISTERED'
            """.formatted(replacementTable)
        )) {
            dialect.bindString(statement, 1, MySqlTemporalCodec.writeStringList(chunkIds));
            statement.setString(2, stored.workspaceId());
            statement.setString(3, stored.operationId());
            statement.executeUpdate();
        }
    }

    private Optional<SourceReplacement> find(Connection connection, String workspaceId, String operationId)
        throws SQLException {
        List<SourceReplacement> rows = read(
            connection,
            "workspace_id = ? AND operation_id = ?",
            List.of(workspaceId, operationId)
        );
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    private SourceReplacement requireStored(Connection connection, String workspaceId, String operationId)
        throws SQLException {
        return find(connection, workspaceId, operationId).orElseThrow(() -> new IllegalStateException(
            "source replacement row disappeared after write: " + workspaceId + "/" + operationId
        ));
    }

    private List<SourceReplacement> read(Connection connection, String where, List<String> values)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT " + COLUMNS + " FROM " + replacementTable + " WHERE " + where
                + " ORDER BY registered_at_ms, operation_id"
        )) {
            int index = 1;
            for (String value : values) {
                statement.setString(index++, value);
            }
            try (ResultSet resultSet = statement.executeQuery()) {
                List<SourceReplacement> rows = new ArrayList<>();
                while (resultSet.next()) {
                    rows.add(readRow(resultSet));
                }
                return List.copyOf(rows);
            }
        }
    }

    private static SourceReplacement readRow(ResultSet resultSet) throws SQLException {
        return new SourceReplacement(
            resultSet.getString("workspace_id"),
            resultSet.getString("operation_id"),
            resultSet.getString("document_id"),
            MySqlTemporalCodec.readStringList(resultSet.getString("replaced_chunk_ids_json")),
            ReplacementStatus.valueOf(resultSet.getString("status")),
            resultSet.getString("reason"),
            resultSet.getString("actor"),
            resultSet.getString("task_id"),
            MySqlTemporalCodec.instant(resultSet, "registered_at_ms"),
            MySqlTemporalCodec.instant(resultSet, "completed_at_ms"),
            resultSet.getString("failure_reason")
        );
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
