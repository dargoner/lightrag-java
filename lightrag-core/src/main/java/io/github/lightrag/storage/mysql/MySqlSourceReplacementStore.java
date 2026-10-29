package io.github.lightrag.storage.mysql;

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

    public MySqlSourceReplacementStore(DataSource dataSource, MySqlStorageConfig config) {
        this(MySqlJdbcConnectionAccess.forDataSource(dataSource), config);
    }

    MySqlSourceReplacementStore(MySqlJdbcConnectionAccess connectionAccess, MySqlStorageConfig config) {
        this.connectionAccess = Objects.requireNonNull(connectionAccess, "connectionAccess");
        this.replacementTable = Objects.requireNonNull(config, "config")
            .qualifiedTableName("relation_source_replacement");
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
                statement.setString(2, reason);
                statement.setString(3, workspaceId);
                statement.setString(4, operationId);
                return statement.executeUpdate() > 0;
            }
        });
    }

    private void insertIgnoringDuplicate(Connection connection, SourceReplacement record) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "INSERT IGNORE INTO " + replacementTable + " (" + COLUMNS + ")"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        )) {
            int index = 1;
            statement.setString(index++, record.workspaceId());
            statement.setString(index++, record.operationId());
            statement.setString(index++, record.documentId());
            statement.setString(index++, MySqlTemporalCodec.writeStringList(record.replacedChunkIds()));
            statement.setString(index++, record.status().name());
            statement.setString(index++, record.reason());
            statement.setString(index++, record.actor());
            statement.setString(index++, record.taskId());
            MySqlTemporalCodec.setInstant(statement, index++, record.registeredAt());
            MySqlTemporalCodec.setInstant(statement, index++, record.completedAt());
            statement.setString(index, record.failureReason());
            statement.executeUpdate();
        }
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
            statement.setString(1, MySqlTemporalCodec.writeStringList(chunkIds));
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
