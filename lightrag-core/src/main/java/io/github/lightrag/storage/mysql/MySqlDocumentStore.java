package io.github.lightrag.storage.mysql;

import io.github.lightrag.storage.jdbc.JdbcDialect;
import io.github.lightrag.storage.jdbc.JdbcStatements;
import io.github.lightrag.storage.jdbc.SqlStorageConfig;

import io.github.lightrag.storage.DocumentStore;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

public final class MySqlDocumentStore implements DocumentStore {
    private final MySqlJdbcConnectionAccess connectionAccess;
    private final String tableName;
    private final String workspaceId;
    private final JdbcDialect dialect;

    public MySqlDocumentStore(DataSource dataSource, SqlStorageConfig config) {
        this(dataSource, config, "default");
    }

    public MySqlDocumentStore(DataSource dataSource, SqlStorageConfig config, String workspaceId) {
        this(MySqlJdbcConnectionAccess.forDataSource(dataSource), config, workspaceId);
    }

    MySqlDocumentStore(MySqlJdbcConnectionAccess connectionAccess, SqlStorageConfig config, String workspaceId) {
        this.connectionAccess = Objects.requireNonNull(connectionAccess, "connectionAccess");
        this.tableName = Objects.requireNonNull(config, "config").qualifiedTableName("documents");
        this.workspaceId = Objects.requireNonNull(workspaceId, "workspaceId");
        this.dialect = config.dialect();
    }

    @Override
    public void save(DocumentRecord document) {
        var record = Objects.requireNonNull(document, "document");
        connectionAccess.withConnection(connection -> {
            var values = new java.util.LinkedHashMap<String, Object>();
            values.put("workspace_id", workspaceId);
            values.put("id", record.id());
            values.put("title", record.title());
            values.put("content", record.content());
            values.put("metadata", MySqlJsonCodec.writeStringMap(record.metadata()));
            JdbcStatements.upsert(
                connection,
                tableName,
                List.of("workspace_id", "id"),
                List.of("title", "content", "metadata"),
                values,
                dialect
            );
            return null;
        });
    }

    @Override
    public Optional<DocumentRecord> load(String documentId) {
        var id = Objects.requireNonNull(documentId, "documentId");
        return connectionAccess.withConnection(connection -> {
            try (var statement = connection.prepareStatement(
                """
                SELECT id, title, content, metadata
                FROM %s
                WHERE workspace_id = ?
                  AND id = ?
                """.formatted(tableName)
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, id);
                try (var resultSet = statement.executeQuery()) {
                    if (!resultSet.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(readDocument(resultSet));
                }
            }
        });
    }

    @Override
    public List<DocumentRecord> list() {
        return connectionAccess.withConnection(connection -> {
            try (var statement = connection.prepareStatement(
                """
                SELECT id, title, content, metadata
                FROM %s
                WHERE workspace_id = ?
                ORDER BY id
                """.formatted(tableName)
            )) {
                statement.setString(1, workspaceId);
                try (var resultSet = statement.executeQuery()) {
                    var documents = new java.util.ArrayList<DocumentRecord>();
                    while (resultSet.next()) {
                        documents.add(readDocument(resultSet));
                    }
                    return List.copyOf(documents);
                }
            }
        });
    }

    @Override
    public boolean contains(String documentId) {
        var id = Objects.requireNonNull(documentId, "documentId");
        return connectionAccess.withConnection(connection -> {
            try (var statement = connection.prepareStatement(
                """
                SELECT 1
                FROM %s
                WHERE workspace_id = ?
                  AND id = ?
                """.formatted(tableName)
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, id);
                try (var resultSet = statement.executeQuery()) {
                    return resultSet.next();
                }
            }
        });
    }

    private static DocumentRecord readDocument(ResultSet resultSet) throws SQLException {
        return new DocumentRecord(
            resultSet.getString("id"),
            resultSet.getString("title"),
            resultSet.getString("content"),
            MySqlJsonCodec.readStringMap(resultSet.getString("metadata"))
        );
    }
}
