package io.github.lightrag.storage.mysql;

import io.github.lightrag.storage.jdbc.JdbcDialect;
import io.github.lightrag.storage.jdbc.JdbcStatements;
import io.github.lightrag.storage.jdbc.SqlStorageConfig;

import io.github.lightrag.storage.LlmCacheStore;

import javax.sql.DataSource;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

public final class MySqlLlmCacheStore implements LlmCacheStore {
    private final MySqlJdbcConnectionAccess connectionAccess;
    private final String tableName;
    private final String workspaceId;
    private final JdbcDialect dialect;

    public MySqlLlmCacheStore(DataSource dataSource, SqlStorageConfig config) {
        this(dataSource, config, "default");
    }

    public MySqlLlmCacheStore(DataSource dataSource, SqlStorageConfig config, String workspaceId) {
        this(MySqlJdbcConnectionAccess.forDataSource(dataSource), config, workspaceId);
    }

    MySqlLlmCacheStore(MySqlJdbcConnectionAccess connectionAccess, SqlStorageConfig config, String workspaceId) {
        this.connectionAccess = Objects.requireNonNull(connectionAccess, "connectionAccess");
        this.tableName = Objects.requireNonNull(config, "config").qualifiedTableName("llm_cache");
        this.workspaceId = Objects.requireNonNull(workspaceId, "workspaceId");
        this.dialect = config.dialect();
    }

    @Override
    public void save(CacheRecord record) {
        var cacheRecord = Objects.requireNonNull(record, "record");
        connectionAccess.withConnection(connection -> {
            var values = new java.util.LinkedHashMap<String, Object>();
            values.put("workspace_id", workspaceId);
            values.put("cache_id", cacheRecord.id());
            values.put("value", cacheRecord.value());
            JdbcStatements.upsert(
                connection,
                tableName,
                List.of("workspace_id", "cache_id"),
                List.of("value"),
                values,
                dialect
            );
            return null;
        });
    }

    @Override
    public Optional<CacheRecord> load(String cacheId) {
        var id = Objects.requireNonNull(cacheId, "cacheId");
        return connectionAccess.withConnection(connection -> {
            try (var statement = connection.prepareStatement(
                """
                SELECT cache_id, value
                FROM %s
                WHERE workspace_id = ?
                  AND cache_id = ?
                """.formatted(tableName)
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, id);
                try (var resultSet = statement.executeQuery()) {
                    if (!resultSet.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(new CacheRecord(
                        resultSet.getString("cache_id"),
                        resultSet.getString("value")
                    ));
                }
            }
        });
    }

    @Override
    public boolean contains(String cacheId) {
        return load(cacheId).isPresent();
    }

    @Override
    public void delete(List<String> cacheIds) {
        var ids = List.copyOf(Objects.requireNonNull(cacheIds, "cacheIds"));
        if (ids.isEmpty()) {
            return;
        }
        connectionAccess.withConnection(connection -> {
            try (var statement = connection.prepareStatement(
                """
                DELETE FROM %s
                WHERE workspace_id = ?
                  AND cache_id = ?
                """.formatted(tableName)
            )) {
                for (var id : ids) {
                    statement.setString(1, workspaceId);
                    statement.setString(2, id);
                    statement.addBatch();
                }
                statement.executeBatch();
                return null;
            }
        });
    }

    @Override
    public void drop() {
        connectionAccess.withConnection(connection -> {
            try (var statement = connection.prepareStatement(
                """
                DELETE FROM %s
                WHERE workspace_id = ?
                """.formatted(tableName)
            )) {
                statement.setString(1, workspaceId);
                statement.executeUpdate();
                return null;
            }
        });
    }
}
