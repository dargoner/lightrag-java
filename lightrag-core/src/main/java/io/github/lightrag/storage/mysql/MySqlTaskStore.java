package io.github.lightrag.storage.mysql;

import io.github.lightrag.storage.jdbc.JdbcDialect;
import io.github.lightrag.storage.jdbc.JdbcStatements;
import io.github.lightrag.storage.jdbc.SqlStorageConfig;

import io.github.lightrag.api.TaskStatus;
import io.github.lightrag.api.TaskType;
import io.github.lightrag.storage.TaskStore;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

public final class MySqlTaskStore implements TaskStore {
    private final MySqlJdbcConnectionAccess connectionAccess;
    private final String tableName;
    private final String workspaceId;
    private final JdbcDialect dialect;

    public MySqlTaskStore(DataSource dataSource, SqlStorageConfig config) {
        this(dataSource, config, "default");
    }

    public MySqlTaskStore(DataSource dataSource, SqlStorageConfig config, String workspaceId) {
        this(MySqlJdbcConnectionAccess.forDataSource(dataSource), config, workspaceId);
    }

    MySqlTaskStore(MySqlJdbcConnectionAccess connectionAccess, SqlStorageConfig config, String workspaceId) {
        this.connectionAccess = Objects.requireNonNull(connectionAccess, "connectionAccess");
        this.tableName = Objects.requireNonNull(config, "config").qualifiedTableName("task");
        this.workspaceId = Objects.requireNonNull(workspaceId, "workspaceId");
        this.dialect = config.dialect();
    }

    @Override
    public void save(TaskRecord taskRecord) {
        var record = Objects.requireNonNull(taskRecord, "taskRecord");
        connectionAccess.withConnection(connection -> {
            var values = new java.util.LinkedHashMap<String, Object>();
            values.put("workspace_id", workspaceId);
            values.put("task_id", record.taskId());
            values.put("task_type", record.taskType().name());
            values.put("status", record.status().name());
            values.put("requested_at", java.sql.Timestamp.from(record.requestedAt()));
            values.put("started_at", record.startedAt() == null ? null : java.sql.Timestamp.from(record.startedAt()));
            values.put("finished_at", record.finishedAt() == null ? null : java.sql.Timestamp.from(record.finishedAt()));
            values.put("summary", record.summary());
            values.put("error_message", record.errorMessage());
            values.put("cancel_requested", record.cancelRequested());
            values.put("metadata", MySqlJsonCodec.writeStringMap(record.metadata()));
            JdbcStatements.upsert(
                connection,
                tableName,
                List.of("workspace_id", "task_id"),
                List.of("task_type", "status", "requested_at", "started_at", "finished_at",
                    "summary", "error_message", "cancel_requested", "metadata"),
                values,
                dialect
            );
            return null;
        });
    }

    @Override
    public Optional<TaskRecord> load(String taskId) {
        var id = Objects.requireNonNull(taskId, "taskId");
        return connectionAccess.withConnection(connection -> {
            try (var statement = connection.prepareStatement(
                """
                SELECT task_id, task_type, status, requested_at, started_at, finished_at,
                       summary, error_message, cancel_requested, metadata
                FROM %s
                WHERE workspace_id = ?
                  AND task_id = ?
                """.formatted(tableName)
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, id);
                try (var resultSet = statement.executeQuery()) {
                    if (!resultSet.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(readTask(resultSet));
                }
            }
        });
    }

    @Override
    public List<TaskRecord> list() {
        return connectionAccess.withConnection(connection -> {
            try (var statement = connection.prepareStatement(
                """
                SELECT task_id, task_type, status, requested_at, started_at, finished_at,
                       summary, error_message, cancel_requested, metadata
                FROM %s
                WHERE workspace_id = ?
                ORDER BY requested_at DESC, task_id DESC
                """.formatted(tableName)
            )) {
                statement.setString(1, workspaceId);
                try (var resultSet = statement.executeQuery()) {
                    var tasks = new java.util.ArrayList<TaskRecord>();
                    while (resultSet.next()) {
                        tasks.add(readTask(resultSet));
                    }
                    return List.copyOf(tasks);
                }
            }
        });
    }

    @Override
    public void delete(String taskId) {
        var id = Objects.requireNonNull(taskId, "taskId");
        connectionAccess.withConnection(connection -> {
            try (var statement = connection.prepareStatement(
                """
                DELETE FROM %s
                WHERE workspace_id = ?
                  AND task_id = ?
                """.formatted(tableName)
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, id);
                statement.executeUpdate();
                return null;
            }
        });
    }

    private TaskRecord readTask(ResultSet resultSet) throws SQLException {
        return new TaskRecord(
            resultSet.getString("task_id"),
            workspaceId,
            TaskType.valueOf(resultSet.getString("task_type")),
            TaskStatus.valueOf(resultSet.getString("status")),
            readInstant(resultSet, "requested_at"),
            readInstant(resultSet, "started_at"),
            readInstant(resultSet, "finished_at"),
            resultSet.getString("summary"),
            resultSet.getString("error_message"),
            dialect.readBoolean(resultSet, "cancel_requested"),
            MySqlJsonCodec.readStringMap(resultSet.getString("metadata"))
        );
    }

    private static Instant readInstant(ResultSet resultSet, String columnName) throws SQLException {
        var timestamp = resultSet.getTimestamp(columnName);
        return timestamp == null ? null : timestamp.toInstant();
    }
}
