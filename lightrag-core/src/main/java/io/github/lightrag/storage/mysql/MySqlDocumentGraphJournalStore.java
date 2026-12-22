package io.github.lightrag.storage.mysql;

import io.github.lightrag.storage.jdbc.JdbcDialect;
import io.github.lightrag.storage.jdbc.JdbcStatements;
import io.github.lightrag.storage.jdbc.SqlStorageConfig;

import io.github.lightrag.api.ChunkGraphStatus;
import io.github.lightrag.api.ChunkMergeStatus;
import io.github.lightrag.api.FailureStage;
import io.github.lightrag.api.GraphMaterializationMode;
import io.github.lightrag.api.GraphMaterializationStatus;
import io.github.lightrag.storage.DocumentGraphJournalStore;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public final class MySqlDocumentGraphJournalStore implements DocumentGraphJournalStore {
    private final MySqlJdbcConnectionAccess connectionAccess;
    private final String documentTableName;
    private final String chunkTableName;
    private final String workspaceId;
    private final JdbcDialect dialect;

    public MySqlDocumentGraphJournalStore(DataSource dataSource, SqlStorageConfig config) {
        this(dataSource, config, "default");
    }

    public MySqlDocumentGraphJournalStore(DataSource dataSource, SqlStorageConfig config, String workspaceId) {
        this(MySqlJdbcConnectionAccess.forDataSource(dataSource), config, workspaceId);
    }

    MySqlDocumentGraphJournalStore(
        MySqlJdbcConnectionAccess connectionAccess,
        SqlStorageConfig config,
        String workspaceId
    ) {
        this.connectionAccess = Objects.requireNonNull(connectionAccess, "connectionAccess");
        this.documentTableName = Objects.requireNonNull(config, "config").qualifiedTableName("document_graph_journals");
        this.chunkTableName = config.qualifiedTableName("chunk_graph_journals");
        this.workspaceId = Objects.requireNonNull(workspaceId, "workspaceId");
        this.dialect = config.dialect();
    }

    @Override
    public void appendDocument(DocumentGraphJournal journal) {
        var value = Objects.requireNonNull(journal, "journal");
        connectionAccess.withConnection(connection -> {
            var values = new java.util.LinkedHashMap<String, Object>();
            values.put("workspace_id", workspaceId);
            values.put("document_id", value.documentId());
            values.put("snapshot_version", value.snapshotVersion());
            values.put("status", value.status().name());
            values.put("last_mode", value.lastMode().name());
            values.put("expected_entity_count", value.expectedEntityCount());
            values.put("expected_relation_count", value.expectedRelationCount());
            values.put("materialized_entity_count", value.materializedEntityCount());
            values.put("materialized_relation_count", value.materializedRelationCount());
            values.put("last_failure_stage", toNullableName(value.lastFailureStage()));
            values.put("created_at", java.sql.Timestamp.from(value.createdAt()));
            values.put("updated_at", java.sql.Timestamp.from(value.updatedAt()));
            values.put("error_message", value.errorMessage());
            JdbcStatements.upsert(
                connection,
                documentTableName,
                List.of("workspace_id", "document_id"),
                List.of("snapshot_version", "status", "last_mode", "expected_entity_count",
                    "expected_relation_count", "materialized_entity_count", "materialized_relation_count",
                    "last_failure_stage", "created_at", "updated_at", "error_message"),
                values,
                dialect
            );
            return null;
        });
    }

    @Override
    public List<DocumentGraphJournal> listDocumentJournals(String documentId) {
        var normalizedDocumentId = normalizeDocumentId(documentId);
        return connectionAccess.withConnection(connection -> {
            try (var statement = connection.prepareStatement(
                """
                SELECT document_id, snapshot_version, status, last_mode,
                       expected_entity_count, expected_relation_count, materialized_entity_count, materialized_relation_count,
                       last_failure_stage, created_at, updated_at, error_message
                FROM %s
                WHERE workspace_id = ?
                  AND document_id = ?
                ORDER BY updated_at, document_id
                """.formatted(documentTableName)
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, normalizedDocumentId);
                try (var resultSet = statement.executeQuery()) {
                    var journals = new ArrayList<DocumentGraphJournal>();
                    while (resultSet.next()) {
                        journals.add(readDocumentJournal(resultSet));
                    }
                    return List.copyOf(journals);
                }
            }
        });
    }

    @Override
    public void appendChunks(String documentId, List<ChunkGraphJournal> journals) {
        var normalizedDocumentId = normalizeDocumentId(documentId);
        var copy = List.copyOf(Objects.requireNonNull(journals, "journals"));
        for (var journal : copy) {
            Objects.requireNonNull(journal, "journal");
            if (!journal.documentId().equals(normalizedDocumentId)) {
                throw new IllegalArgumentException("journal documentId must match documentId");
            }
        }
        if (copy.isEmpty()) {
            return;
        }

        connectionAccess.withConnection(connection -> {
            for (var journal : copy) {
                var values = new java.util.LinkedHashMap<String, Object>();
                values.put("workspace_id", workspaceId);
                values.put("document_id", journal.documentId());
                values.put("chunk_id", journal.chunkId());
                values.put("snapshot_version", journal.snapshotVersion());
                values.put("merge_status", journal.mergeStatus().name());
                values.put("graph_status", journal.graphStatus().name());
                values.put("expected_entity_keys", MySqlJsonCodec.writeStringList(journal.expectedEntityKeys()));
                values.put("expected_relation_keys", MySqlJsonCodec.writeStringList(journal.expectedRelationKeys()));
                values.put("materialized_entity_keys", MySqlJsonCodec.writeStringList(journal.materializedEntityKeys()));
                values.put("materialized_relation_keys", MySqlJsonCodec.writeStringList(journal.materializedRelationKeys()));
                values.put("last_failure_stage", toNullableName(journal.lastFailureStage()));
                values.put("updated_at", java.sql.Timestamp.from(journal.updatedAt()));
                values.put("error_message", journal.errorMessage());
                JdbcStatements.upsert(
                    connection,
                    chunkTableName,
                    List.of("workspace_id", "document_id", "chunk_id"),
                    List.of("snapshot_version", "merge_status", "graph_status", "expected_entity_keys",
                        "expected_relation_keys", "materialized_entity_keys", "materialized_relation_keys",
                        "last_failure_stage", "updated_at", "error_message"),
                    values,
                    dialect
                );
            }
            return null;
        });
    }

    @Override
    public List<ChunkGraphJournal> listChunkJournals(String documentId) {
        var normalizedDocumentId = normalizeDocumentId(documentId);
        return connectionAccess.withConnection(connection -> {
            try (var statement = connection.prepareStatement(
                """
                SELECT document_id, chunk_id, snapshot_version, merge_status, graph_status,
                       expected_entity_keys, expected_relation_keys, materialized_entity_keys, materialized_relation_keys,
                       last_failure_stage, updated_at, error_message
                FROM %s
                WHERE workspace_id = ?
                  AND document_id = ?
                ORDER BY chunk_id
                """.formatted(chunkTableName)
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, normalizedDocumentId);
                try (var resultSet = statement.executeQuery()) {
                    var journals = new ArrayList<ChunkGraphJournal>();
                    while (resultSet.next()) {
                        journals.add(readChunkJournal(resultSet));
                    }
                    return List.copyOf(journals);
                }
            }
        });
    }

    @Override
    public void delete(String documentId) {
        var normalizedDocumentId = normalizeDocumentId(documentId);
        connectionAccess.withConnection(connection -> {
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try (var deleteChunks = connection.prepareStatement(
                """
                DELETE FROM %s
                WHERE workspace_id = ?
                  AND document_id = ?
                """.formatted(chunkTableName)
            ); var deleteDocument = connection.prepareStatement(
                """
                DELETE FROM %s
                WHERE workspace_id = ?
                  AND document_id = ?
                """.formatted(documentTableName)
            )) {
                deleteChunks.setString(1, workspaceId);
                deleteChunks.setString(2, normalizedDocumentId);
                deleteChunks.executeUpdate();
                deleteDocument.setString(1, workspaceId);
                deleteDocument.setString(2, normalizedDocumentId);
                deleteDocument.executeUpdate();
                connection.commit();
                return null;
            } catch (RuntimeException | SQLException exception) {
                rollback(connection, exception);
                throw exception;
            } finally {
                restoreAutoCommit(connection, originalAutoCommit);
            }
        });
    }

    private static void bindDocumentJournal(java.sql.PreparedStatement statement, DocumentGraphJournal journal)
        throws SQLException {
        statement.setString(2, journal.documentId());
        statement.setInt(3, journal.snapshotVersion());
        statement.setString(4, journal.status().name());
        statement.setString(5, journal.lastMode().name());
        statement.setInt(6, journal.expectedEntityCount());
        statement.setInt(7, journal.expectedRelationCount());
        statement.setInt(8, journal.materializedEntityCount());
        statement.setInt(9, journal.materializedRelationCount());
        statement.setString(10, toNullableName(journal.lastFailureStage()));
        statement.setTimestamp(11, java.sql.Timestamp.from(journal.createdAt()));
        statement.setTimestamp(12, java.sql.Timestamp.from(journal.updatedAt()));
        statement.setString(13, journal.errorMessage());
    }

    private static void bindChunkJournal(java.sql.PreparedStatement statement, ChunkGraphJournal journal)
        throws SQLException {
        statement.setString(2, journal.documentId());
        statement.setString(3, journal.chunkId());
        statement.setInt(4, journal.snapshotVersion());
        statement.setString(5, journal.mergeStatus().name());
        statement.setString(6, journal.graphStatus().name());
        statement.setString(7, MySqlJsonCodec.writeStringList(journal.expectedEntityKeys()));
        statement.setString(8, MySqlJsonCodec.writeStringList(journal.expectedRelationKeys()));
        statement.setString(9, MySqlJsonCodec.writeStringList(journal.materializedEntityKeys()));
        statement.setString(10, MySqlJsonCodec.writeStringList(journal.materializedRelationKeys()));
        statement.setString(11, toNullableName(journal.lastFailureStage()));
        statement.setTimestamp(12, java.sql.Timestamp.from(journal.updatedAt()));
        statement.setString(13, journal.errorMessage());
    }

    private static DocumentGraphJournal readDocumentJournal(ResultSet resultSet) throws SQLException {
        return new DocumentGraphJournal(
            resultSet.getString("document_id"),
            resultSet.getInt("snapshot_version"),
            GraphMaterializationStatus.valueOf(resultSet.getString("status")),
            GraphMaterializationMode.valueOf(resultSet.getString("last_mode")),
            resultSet.getInt("expected_entity_count"),
            resultSet.getInt("expected_relation_count"),
            resultSet.getInt("materialized_entity_count"),
            resultSet.getInt("materialized_relation_count"),
            toFailureStage(resultSet.getString("last_failure_stage")),
            readInstant(resultSet, "created_at"),
            readInstant(resultSet, "updated_at"),
            resultSet.getString("error_message")
        );
    }

    private static ChunkGraphJournal readChunkJournal(ResultSet resultSet) throws SQLException {
        return new ChunkGraphJournal(
            resultSet.getString("document_id"),
            resultSet.getString("chunk_id"),
            resultSet.getInt("snapshot_version"),
            ChunkMergeStatus.valueOf(resultSet.getString("merge_status")),
            ChunkGraphStatus.valueOf(resultSet.getString("graph_status")),
            MySqlJsonCodec.readStringList(resultSet.getString("expected_entity_keys")),
            MySqlJsonCodec.readStringList(resultSet.getString("expected_relation_keys")),
            MySqlJsonCodec.readStringList(resultSet.getString("materialized_entity_keys")),
            MySqlJsonCodec.readStringList(resultSet.getString("materialized_relation_keys")),
            toFailureStage(resultSet.getString("last_failure_stage")),
            readInstant(resultSet, "updated_at"),
            resultSet.getString("error_message")
        );
    }

    private static String normalizeDocumentId(String documentId) {
        var normalized = Objects.requireNonNull(documentId, "documentId").strip();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("documentId must not be blank");
        }
        return normalized;
    }

    private static Instant readInstant(ResultSet resultSet, String columnName) throws SQLException {
        var timestamp = resultSet.getTimestamp(columnName);
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static String toNullableName(Enum<?> value) {
        return value == null ? null : value.name();
    }

    private static FailureStage toFailureStage(String value) {
        if (value == null) {
            return null;
        }
        return FailureStage.valueOf(value);
    }

    private static void rollback(java.sql.Connection connection, Exception original) {
        try {
            connection.rollback();
        } catch (SQLException rollbackFailure) {
            original.addSuppressed(rollbackFailure);
        }
    }

    private static void restoreAutoCommit(java.sql.Connection connection, boolean originalAutoCommit) throws SQLException {
        if (connection.getAutoCommit() != originalAutoCommit) {
            connection.setAutoCommit(originalAutoCommit);
        }
    }
}
