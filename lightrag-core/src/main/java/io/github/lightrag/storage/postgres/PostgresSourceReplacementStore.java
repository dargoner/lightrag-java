package io.github.lightrag.storage.postgres;

import io.github.lightrag.temporal.ReplacementStatus;
import io.github.lightrag.temporal.SourceReplacement;
import io.github.lightrag.temporal.SourceReplacementStore;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * PostgreSQL ledger of source replacements. Rows survive the chunk deletion that created them, so a
 * retried or crashed re-extraction still converges the assertions of the replaced chunks.
 */
public final class PostgresSourceReplacementStore implements SourceReplacementStore {

    private static final String COLUMNS =
        "workspace_id, operation_id, document_id, replaced_chunk_ids_json, status, reason, actor, "
            + "task_id, registered_at_ms, completed_at_ms, failure_reason";

    private final JdbcConnectionAccess connectionAccess;
    private final String replacementTable;

    public PostgresSourceReplacementStore(DataSource dataSource, PostgresStorageConfig config) {
        this(JdbcConnectionAccess.forDataSource(dataSource), config);
    }

    PostgresSourceReplacementStore(JdbcConnectionAccess connectionAccess, PostgresStorageConfig config) {
        this.connectionAccess = Objects.requireNonNull(connectionAccess, "connectionAccess");
        this.replacementTable = Objects.requireNonNull(config, "config")
            .qualifiedTableName("relation_source_replacement");
    }

    @Override
    public SourceReplacement register(SourceReplacement replacement) {
        var record = Objects.requireNonNull(replacement, "replacement");
        return connectionAccess.withConnection(connection -> inTransaction(
            connection,
            () -> registerInTransaction(connection, record)
        ));
    }

    @Override
    public Optional<SourceReplacement> find(String workspaceId, String operationId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(operationId, "operationId");
        return connectionAccess.withConnection(connection ->
            Optional.ofNullable(findRow(connection, workspaceId, operationId, false)));
    }

    @Override
    public List<SourceReplacement> findPending(String workspaceId, String documentId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(documentId, "documentId");
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                """
                SELECT %s
                FROM %s
                WHERE workspace_id = ?
                  AND document_id = ?
                  AND status = 'REGISTERED'
                ORDER BY registered_at_ms, operation_id
                """.formatted(COLUMNS, replacementTable)
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, documentId);
                return readAll(statement);
            }
        });
    }

    @Override
    public List<SourceReplacement> findByDocument(String workspaceId, String documentId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(documentId, "documentId");
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                """
                SELECT %s
                FROM %s
                WHERE workspace_id = ?
                  AND document_id = ?
                ORDER BY registered_at_ms, operation_id
                """.formatted(COLUMNS, replacementTable)
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, documentId);
                return readAll(statement);
            }
        });
    }

    @Override
    public List<SourceReplacement> findRegistered(String workspaceId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                """
                SELECT %s
                FROM %s
                WHERE workspace_id = ?
                  AND status = 'REGISTERED'
                ORDER BY registered_at_ms, operation_id
                """.formatted(COLUMNS, replacementTable)
            )) {
                statement.setString(1, workspaceId);
                return readAll(statement);
            }
        });
    }

    @Override
    public List<SourceReplacement> findAll(String workspaceId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                """
                SELECT %s
                FROM %s
                WHERE workspace_id = ?
                ORDER BY registered_at_ms, operation_id
                """.formatted(COLUMNS, replacementTable)
            )) {
                statement.setString(1, workspaceId);
                return readAll(statement);
            }
        });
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
                SET status = 'APPLIED', completed_at_ms = ?
                WHERE workspace_id = ?
                  AND operation_id = ?
                  AND status = 'REGISTERED'
                """.formatted(replacementTable)
            )) {
                PostgresTemporalCodec.setInstant(statement, 1, at);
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
                PostgresTemporalCodec.setInstant(statement, 1, at);
                statement.setString(2, reason);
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
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                """
                DELETE FROM %s
                WHERE (workspace_id, operation_id) IN (
                    SELECT workspace_id, operation_id
                    FROM %s
                    WHERE workspace_id = ?
                      AND status IN (%s)
                      AND completed_at_ms < ?
                    ORDER BY completed_at_ms, operation_id
                    LIMIT ?
                )
                """.formatted(
                    replacementTable,
                    replacementTable,
                    statusPlaceholders(removable.size())
                )
            )) {
                statement.setString(1, workspaceId);
                int index = 2;
                for (ReplacementStatus status : removable) {
                    statement.setString(index++, status.name());
                }
                PostgresTemporalCodec.setInstant(statement, index++, cutoff);
                statement.setInt(index, limit);
                return statement.executeUpdate();
            }
        });
    }

    private static String statusPlaceholders(int count) {
        return String.join(", ", java.util.Collections.nCopies(count, "?"));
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
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                """
                DELETE FROM %s
                WHERE (workspace_id, operation_id) IN (
                    SELECT workspace_id, operation_id
                    FROM %s
                    WHERE status IN (%s)
                      AND completed_at_ms < ?
                    ORDER BY completed_at_ms, operation_id
                    LIMIT ?
                )
                """.formatted(
                    replacementTable,
                    replacementTable,
                    statusPlaceholders(removable.size())
                )
            )) {
                int index = 1;
                for (ReplacementStatus status : removable) {
                    statement.setString(index++, status.name());
                }
                PostgresTemporalCodec.setInstant(statement, index++, cutoff);
                statement.setInt(index, limit);
                return statement.executeUpdate();
            }
        });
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

    private SourceReplacement registerInTransaction(Connection connection, SourceReplacement replacement)
        throws SQLException {
        insertIfAbsent(connection, replacement);
        // The row lock serializes concurrent registers of one operation, so the union below cannot
        // overwrite the chunk ids a competing retry just merged.
        SourceReplacement stored = findRow(
            connection, replacement.workspaceId(), replacement.operationId(), true
        );
        if (stored == null) {
            throw new IllegalStateException(
                "replacement row is missing after insert: " + replacement.operationId()
            );
        }
        if (stored.status() != ReplacementStatus.REGISTERED) {
            // Terminal operations keep their first identity and chunk set.
            return stored;
        }
        SourceReplacement merged = stored.mergeChunkIds(replacement.replacedChunkIds());
        if (merged.replacedChunkIds().equals(stored.replacedChunkIds())) {
            return stored;
        }
        updateChunkIds(connection, merged);
        SourceReplacement reread = findRow(
            connection, merged.workspaceId(), merged.operationId(), false
        );
        return reread == null ? merged : reread;
    }

    private void insertIfAbsent(Connection connection, SourceReplacement replacement) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            """
            INSERT INTO %s (%s)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (workspace_id, operation_id) DO NOTHING
            """.formatted(replacementTable, COLUMNS)
        )) {
            int index = 1;
            statement.setString(index++, replacement.workspaceId());
            statement.setString(index++, replacement.operationId());
            statement.setString(index++, replacement.documentId());
            setJson(statement, index++, PostgresTemporalCodec.writeStringList(replacement.replacedChunkIds()));
            statement.setString(index++, replacement.status().name());
            statement.setString(index++, replacement.reason());
            statement.setString(index++, replacement.actor());
            statement.setString(index++, replacement.taskId());
            PostgresTemporalCodec.setInstant(statement, index++, replacement.registeredAt());
            PostgresTemporalCodec.setInstant(statement, index++, replacement.completedAt());
            statement.setString(index, replacement.failureReason());
            statement.executeUpdate();
        }
    }

    private void updateChunkIds(Connection connection, SourceReplacement replacement) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            """
            UPDATE %s
            SET replaced_chunk_ids_json = ?
            WHERE workspace_id = ?
              AND operation_id = ?
              AND status = 'REGISTERED'
            """.formatted(replacementTable)
        )) {
            setJson(statement, 1, PostgresTemporalCodec.writeStringList(replacement.replacedChunkIds()));
            statement.setString(2, replacement.workspaceId());
            statement.setString(3, replacement.operationId());
            statement.executeUpdate();
        }
    }

    private SourceReplacement findRow(
        Connection connection,
        String workspaceId,
        String operationId,
        boolean forUpdate
    ) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            """
            SELECT %s
            FROM %s
            WHERE workspace_id = ?
              AND operation_id = ?
            %s
            """.formatted(COLUMNS, replacementTable, forUpdate ? "FOR UPDATE" : "")
        )) {
            statement.setString(1, workspaceId);
            statement.setString(2, operationId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? read(resultSet) : null;
            }
        }
    }

    private static List<SourceReplacement> readAll(PreparedStatement statement) throws SQLException {
        try (ResultSet resultSet = statement.executeQuery()) {
            List<SourceReplacement> result = new ArrayList<>();
            while (resultSet.next()) {
                result.add(read(resultSet));
            }
            return List.copyOf(result);
        }
    }

    private static SourceReplacement read(ResultSet resultSet) throws SQLException {
        return new SourceReplacement(
            resultSet.getString("workspace_id"),
            resultSet.getString("operation_id"),
            resultSet.getString("document_id"),
            PostgresTemporalCodec.readStringList(resultSet.getString("replaced_chunk_ids_json")),
            ReplacementStatus.valueOf(resultSet.getString("status")),
            resultSet.getString("reason"),
            resultSet.getString("actor"),
            resultSet.getString("task_id"),
            PostgresTemporalCodec.instant(resultSet, "registered_at_ms"),
            PostgresTemporalCodec.instant(resultSet, "completed_at_ms"),
            resultSet.getString("failure_reason")
        );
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

    @FunctionalInterface
    private interface SqlSupplier<T> {
        T get() throws SQLException;
    }
}
