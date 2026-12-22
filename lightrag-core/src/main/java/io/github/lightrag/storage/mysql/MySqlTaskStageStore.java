package io.github.lightrag.storage.mysql;

import io.github.lightrag.storage.jdbc.JdbcDialect;
import io.github.lightrag.storage.jdbc.JdbcStatements;
import io.github.lightrag.storage.jdbc.SqlStorageConfig;

import io.github.lightrag.api.TaskStage;
import io.github.lightrag.api.TaskStageStatus;
import io.github.lightrag.storage.TaskStageStore;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

public final class MySqlTaskStageStore implements TaskStageStore {
    private final MySqlJdbcConnectionAccess connectionAccess;
    private final String tableName;
    private final String workspaceId;
    private final JdbcDialect dialect;

    public MySqlTaskStageStore(DataSource dataSource, SqlStorageConfig config) {
        this(dataSource, config, "default");
    }

    public MySqlTaskStageStore(DataSource dataSource, SqlStorageConfig config, String workspaceId) {
        this(MySqlJdbcConnectionAccess.forDataSource(dataSource), config, workspaceId);
    }

    MySqlTaskStageStore(MySqlJdbcConnectionAccess connectionAccess, SqlStorageConfig config, String workspaceId) {
        this.connectionAccess = Objects.requireNonNull(connectionAccess, "connectionAccess");
        this.tableName = Objects.requireNonNull(config, "config").qualifiedTableName("task_stage");
        this.workspaceId = Objects.requireNonNull(workspaceId, "workspaceId");
        this.dialect = config.dialect();
    }

    @Override
    public void save(TaskStageRecord taskStageRecord) {
        var record = Objects.requireNonNull(taskStageRecord, "taskStageRecord");
        connectionAccess.withConnection(connection -> {
            var values = new java.util.LinkedHashMap<String, Object>();
            values.put("workspace_id", workspaceId);
            values.put("task_id", record.taskId());
            values.put("stage", record.stage().name());
            values.put("status", record.status().name());
            values.put("sequence", record.sequence());
            values.put("started_at", record.startedAt() == null ? null : java.sql.Timestamp.from(record.startedAt()));
            values.put("finished_at", record.finishedAt() == null ? null : java.sql.Timestamp.from(record.finishedAt()));
            values.put("message", record.message());
            values.put("error_message", record.errorMessage());
            JdbcStatements.upsert(
                connection,
                tableName,
                List.of("workspace_id", "task_id", "stage"),
                List.of("status", "sequence", "started_at", "finished_at", "message", "error_message"),
                values,
                dialect
            );
            return null;
        });
    }

    @Override
    public List<TaskStageRecord> listByTask(String taskId) {
        var id = Objects.requireNonNull(taskId, "taskId");
        return connectionAccess.withConnection(connection -> {
            try (var statement = connection.prepareStatement(
                """
                SELECT task_id, stage, status, sequence, started_at, finished_at, message, error_message
                FROM %s
                WHERE workspace_id = ?
                  AND task_id = ?
                ORDER BY sequence ASC, stage ASC
                """.formatted(tableName)
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, id);
                try (var resultSet = statement.executeQuery()) {
                    var stages = new java.util.ArrayList<TaskStageRecord>();
                    while (resultSet.next()) {
                        stages.add(readStage(resultSet));
                    }
                    return List.copyOf(stages);
                }
            }
        });
    }

    @Override
    public void deleteByTask(String taskId) {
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

    private static TaskStageRecord readStage(ResultSet resultSet) throws SQLException {
        return new TaskStageRecord(
            resultSet.getString("task_id"),
            TaskStage.valueOf(resultSet.getString("stage")),
            TaskStageStatus.valueOf(resultSet.getString("status")),
            resultSet.getInt("sequence"),
            readInstant(resultSet, "started_at"),
            readInstant(resultSet, "finished_at"),
            resultSet.getString("message"),
            resultSet.getString("error_message")
        );
    }

    private static Instant readInstant(ResultSet resultSet, String columnName) throws SQLException {
        var timestamp = resultSet.getTimestamp(columnName);
        return timestamp == null ? null : timestamp.toInstant();
    }
}
