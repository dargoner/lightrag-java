package io.github.lightrag.storage.mysql;

import io.github.lightrag.storage.jdbc.JdbcDialect;
import io.github.lightrag.storage.jdbc.JdbcStatements;
import io.github.lightrag.storage.jdbc.SqlStorageConfig;

import io.github.lightrag.api.DocumentStatus;
import io.github.lightrag.storage.TaskDocumentStore;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

public final class MySqlTaskDocumentStore implements TaskDocumentStore {
    private final MySqlJdbcConnectionAccess connectionAccess;
    private final String tableName;
    private final String workspaceId;
    private final JdbcDialect dialect;

    public MySqlTaskDocumentStore(DataSource dataSource, SqlStorageConfig config) {
        this(dataSource, config, "default");
    }

    public MySqlTaskDocumentStore(DataSource dataSource, SqlStorageConfig config, String workspaceId) {
        this(MySqlJdbcConnectionAccess.forDataSource(dataSource), config, workspaceId);
    }

    MySqlTaskDocumentStore(MySqlJdbcConnectionAccess connectionAccess, SqlStorageConfig config, String workspaceId) {
        this.connectionAccess = Objects.requireNonNull(connectionAccess, "connectionAccess");
        this.tableName = Objects.requireNonNull(config, "config").qualifiedTableName("task_document");
        this.workspaceId = Objects.requireNonNull(workspaceId, "workspaceId");
        this.dialect = config.dialect();
    }

    @Override
    public void save(TaskDocumentRecord record) {
        var taskDocument = Objects.requireNonNull(record, "record");
        connectionAccess.withConnection(connection -> {
            var values = new java.util.LinkedHashMap<String, Object>();
            values.put("workspace_id", workspaceId);
            values.put("task_id", taskDocument.taskId());
            values.put("document_id", taskDocument.documentId());
            values.put("status", taskDocument.status().name());
            values.put("chunk_count", taskDocument.chunkCount());
            values.put("entity_count", taskDocument.entityCount());
            values.put("relation_count", taskDocument.relationCount());
            values.put("chunk_vector_count", taskDocument.chunkVectorCount());
            values.put("entity_vector_count", taskDocument.entityVectorCount());
            values.put("relation_vector_count", taskDocument.relationVectorCount());
            values.put("error_message", taskDocument.errorMessage());
            JdbcStatements.upsert(
                connection,
                tableName,
                List.of("workspace_id", "task_id", "document_id"),
                List.of("status", "chunk_count", "entity_count", "relation_count",
                    "chunk_vector_count", "entity_vector_count", "relation_vector_count", "error_message"),
                values,
                dialect
            );
            return null;
        });
    }

    @Override
    public Optional<TaskDocumentRecord> load(String taskId, String documentId) {
        var normalizedTaskId = Objects.requireNonNull(taskId, "taskId");
        var normalizedDocumentId = Objects.requireNonNull(documentId, "documentId");
        return connectionAccess.withConnection(connection -> {
            try (var statement = connection.prepareStatement(
                """
                SELECT task_id, document_id, status, chunk_count, entity_count, relation_count,
                       chunk_vector_count, entity_vector_count, relation_vector_count, error_message
                FROM %s
                WHERE workspace_id = ?
                  AND task_id = ?
                  AND document_id = ?
                """.formatted(tableName)
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, normalizedTaskId);
                statement.setString(3, normalizedDocumentId);
                try (var resultSet = statement.executeQuery()) {
                    if (!resultSet.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(readRecord(resultSet));
                }
            }
        });
    }

    @Override
    public List<TaskDocumentRecord> listByTask(String taskId) {
        var normalizedTaskId = Objects.requireNonNull(taskId, "taskId");
        return connectionAccess.withConnection(connection -> {
            try (var statement = connection.prepareStatement(
                """
                SELECT task_id, document_id, status, chunk_count, entity_count, relation_count,
                       chunk_vector_count, entity_vector_count, relation_vector_count, error_message
                FROM %s
                WHERE workspace_id = ?
                  AND task_id = ?
                ORDER BY document_id ASC
                """.formatted(tableName)
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, normalizedTaskId);
                try (var resultSet = statement.executeQuery()) {
                    var records = new java.util.ArrayList<TaskDocumentRecord>();
                    while (resultSet.next()) {
                        records.add(readRecord(resultSet));
                    }
                    return List.copyOf(records);
                }
            }
        });
    }

    @Override
    public void deleteByTask(String taskId) {
        var normalizedTaskId = Objects.requireNonNull(taskId, "taskId");
        connectionAccess.withConnection(connection -> {
            try (var statement = connection.prepareStatement(
                """
                DELETE FROM %s
                WHERE workspace_id = ?
                  AND task_id = ?
                """.formatted(tableName)
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, normalizedTaskId);
                statement.executeUpdate();
                return null;
            }
        });
    }

    private static TaskDocumentRecord readRecord(ResultSet resultSet) throws SQLException {
        return new TaskDocumentRecord(
            resultSet.getString("task_id"),
            resultSet.getString("document_id"),
            DocumentStatus.valueOf(resultSet.getString("status")),
            resultSet.getInt("chunk_count"),
            resultSet.getInt("entity_count"),
            resultSet.getInt("relation_count"),
            resultSet.getInt("chunk_vector_count"),
            resultSet.getInt("entity_vector_count"),
            resultSet.getInt("relation_vector_count"),
            resultSet.getString("error_message")
        );
    }
}
