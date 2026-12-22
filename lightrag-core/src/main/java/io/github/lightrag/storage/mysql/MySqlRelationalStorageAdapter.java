package io.github.lightrag.storage.mysql;

import io.github.lightrag.storage.jdbc.SqlStorageConfig;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.lightrag.api.WorkspaceScope;
import io.github.lightrag.exception.StorageException;
import io.github.lightrag.storage.ChunkStore;
import io.github.lightrag.storage.DocumentGraphJournalStore;
import io.github.lightrag.storage.DocumentGraphSnapshotStore;
import io.github.lightrag.storage.DocumentGraphStateSupport;
import io.github.lightrag.storage.DocumentStatusStore;
import io.github.lightrag.storage.DocumentStore;
import io.github.lightrag.storage.LlmCacheStore;
import io.github.lightrag.storage.RelationalStorageAdapter;
import io.github.lightrag.storage.SnapshotStore;
import io.github.lightrag.storage.TaskDocumentStore;
import io.github.lightrag.storage.TaskStageStore;
import io.github.lightrag.storage.TaskStore;
import io.github.lightrag.temporal.DocumentValidityStore;
import io.github.lightrag.temporal.RelationAssertionStore;
import io.github.lightrag.temporal.RelationProjectionOutbox;
import io.github.lightrag.temporal.RelationProjectionStore;
import io.github.lightrag.temporal.SourceReplacementStore;
import io.github.lightrag.temporal.TemporalGraphView;
import io.github.lightrag.temporal.projection.DefaultTemporalGraphView;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentSkipListSet;

public final class MySqlRelationalStorageAdapter implements RelationalStorageAdapter {
    private static final int DEFAULT_POOL_SIZE = 4;

    private final DataSource dataSource;
    private final HikariDataSource ownedDataSource;
    private final boolean ownsDataSource;
    private final SqlStorageConfig config;
    private final SnapshotStore snapshotStore;
    private final String workspaceId;
    private final DocumentStore documentStore;
    private final ChunkStore chunkStore;
    private final DocumentStatusStore documentStatusStore;
    private final TaskStore taskStore;
    private final TaskStageStore taskStageStore;
    private final TaskDocumentStore taskDocumentStore;
    private final LlmCacheStore llmCacheStore;
    private final DocumentGraphSnapshotStore documentGraphSnapshotStore;
    private final DocumentGraphJournalStore documentGraphJournalStore;
    private final RelationAssertionStore relationAssertionStore;
    private final SourceReplacementStore sourceReplacementStore;
    private final DocumentValidityStore documentValidityStore;
    private final RelationProjectionOutbox relationProjectionOutbox;
    private final RelationProjectionStore relationProjectionStore;
    private final java.util.Set<String> trackedDocumentGraphIds;

    public MySqlRelationalStorageAdapter(
        DataSource dataSource,
        SqlStorageConfig config,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope
    ) {
        this(
            Objects.requireNonNull(dataSource, "dataSource"),
            false,
            Objects.requireNonNull(config, "config"),
            Objects.requireNonNull(snapshotStore, "snapshotStore"),
            Objects.requireNonNull(workspaceScope, "workspaceScope").workspaceId()
        );
    }

    public MySqlRelationalStorageAdapter(
        SqlStorageConfig config,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope
    ) {
        this(
            createDataSource(Objects.requireNonNull(config, "config"), "lightrag-mysql"),
            true,
            config,
            Objects.requireNonNull(snapshotStore, "snapshotStore"),
            Objects.requireNonNull(workspaceScope, "workspaceScope").workspaceId()
        );
    }

    private MySqlRelationalStorageAdapter(
        DataSource dataSource,
        boolean ownsDataSource,
        SqlStorageConfig config,
        SnapshotStore snapshotStore,
        String workspaceId
    ) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.ownedDataSource = dataSource instanceof HikariDataSource hikari ? hikari : null;
        this.ownsDataSource = ownsDataSource;
        this.config = Objects.requireNonNull(config, "config");
        this.snapshotStore = Objects.requireNonNull(snapshotStore, "snapshotStore");
        this.workspaceId = new WorkspaceScope(Objects.requireNonNull(workspaceId, "workspaceId")).workspaceId();
        if (this.config.dialect() == io.github.lightrag.storage.jdbc.JdbcDialect.ORACLE) {
            new OracleSchemaManager(this.dataSource, this.config).bootstrap();
        } else {
            new MySqlSchemaManager(this.dataSource, this.config).bootstrap();
        }
        this.documentStore = new MySqlDocumentStore(this.dataSource, this.config, this.workspaceId);
        this.chunkStore = new MySqlChunkStore(this.dataSource, this.config, this.workspaceId);
        this.documentStatusStore = new MySqlDocumentStatusStore(this.dataSource, this.config, this.workspaceId);
        this.taskStore = new MySqlTaskStore(this.dataSource, this.config, this.workspaceId);
        this.taskStageStore = new MySqlTaskStageStore(this.dataSource, this.config, this.workspaceId);
        this.taskDocumentStore = new MySqlTaskDocumentStore(this.dataSource, this.config, this.workspaceId);
        this.llmCacheStore = new MySqlLlmCacheStore(this.dataSource, this.config, this.workspaceId);
        this.trackedDocumentGraphIds = new ConcurrentSkipListSet<>();
        this.documentGraphSnapshotStore = DocumentGraphStateSupport.trackedSnapshotStore(
            new MySqlDocumentGraphSnapshotStore(this.dataSource, this.config, this.workspaceId),
            trackedDocumentGraphIds
        );
        this.documentGraphJournalStore = DocumentGraphStateSupport.trackedJournalStore(
            new MySqlDocumentGraphJournalStore(this.dataSource, this.config, this.workspaceId),
            trackedDocumentGraphIds
        );
        this.relationAssertionStore = new MySqlRelationAssertionStore(this.dataSource, this.config);
        this.sourceReplacementStore = new MySqlSourceReplacementStore(this.dataSource, this.config);
        this.documentValidityStore = new MySqlDocumentValidityStore(this.dataSource, this.config);
        this.relationProjectionOutbox = new MySqlRelationProjectionOutbox(this.dataSource, this.config);
        this.relationProjectionStore = new MySqlRelationProjectionStore(this.dataSource, this.config);
    }

    @Override
    public DocumentStore documentStore() {
        return documentStore;
    }

    @Override
    public ChunkStore chunkStore() {
        return chunkStore;
    }

    @Override
    public DocumentStatusStore documentStatusStore() {
        return documentStatusStore;
    }

    @Override
    public TaskStore taskStore() {
        return taskStore;
    }

    @Override
    public TaskStageStore taskStageStore() {
        return taskStageStore;
    }

    @Override
    public TaskDocumentStore taskDocumentStore() {
        return taskDocumentStore;
    }

    @Override
    public LlmCacheStore llmCacheStore() {
        return llmCacheStore;
    }

    @Override
    public SnapshotStore snapshotStore() {
        return snapshotStore;
    }

    @Override
    public DocumentGraphSnapshotStore documentGraphSnapshotStore() {
        return documentGraphSnapshotStore;
    }

    @Override
    public DocumentGraphJournalStore documentGraphJournalStore() {
        return documentGraphJournalStore;
    }

    @Override
    public Optional<RelationAssertionStore> relationAssertionStore() {
        return Optional.of(relationAssertionStore);
    }

    @Override
    public Optional<SourceReplacementStore> sourceReplacementStore() {
        return Optional.of(sourceReplacementStore);
    }

    @Override
    public Optional<DocumentValidityStore> documentValidityStore() {
        return Optional.of(documentValidityStore);
    }

    @Override
    public Optional<RelationProjectionOutbox> relationProjectionOutbox() {
        return Optional.of(relationProjectionOutbox);
    }

    @Override
    public Optional<RelationProjectionStore> relationProjectionStore() {
        return Optional.of(relationProjectionStore);
    }

    /**
     * Builds a temporal view over the shared projection and assertion stores.
     */
    public TemporalGraphView temporalGraphView(String workspaceId) {
        new WorkspaceScope(Objects.requireNonNull(workspaceId, "workspaceId"));
        return new DefaultTemporalGraphView(
            relationProjectionStore,
            relationAssertionStore,
            documentValidityStore,
            java.time.Instant::now,
            null,
            relationProjectionOutbox
        );
    }

    @Override
    public SnapshotStore.Snapshot captureSnapshot() {
        var documents = documentStore.list();
        var documentStatuses = documentStatusStore.list();
        var documentGraphState = DocumentGraphStateSupport.capture(
            documentGraphSnapshotStore,
            documentGraphJournalStore,
            trackedDocumentGraphIds,
            documents,
            documentStatuses
        );
        return new SnapshotStore.Snapshot(
            documents,
            chunkStore.list(),
            List.of(),
            List.of(),
            Map.of(),
            documentStatuses,
            documentGraphState.documentSnapshots(),
            documentGraphState.chunkSnapshots(),
            documentGraphState.documentJournals(),
            documentGraphState.chunkJournals()
        );
    }

    @Override
    public void restore(SnapshotStore.Snapshot snapshot) {
        var source = toRelationalRestoreSnapshot(Objects.requireNonNull(snapshot, "snapshot"));
        try (var connection = dataSource.getConnection()) {
            withTransaction(connection, () -> {
                deleteWorkspaceRows(connection, "relation_edge_projection");
                deleteWorkspaceRows(connection, "relation_projection_outbox");
                deleteWorkspaceRows(connection, "document_provision_validity");
                deleteWorkspaceRows(connection, "document_lifecycle_event");
                deleteWorkspaceRows(connection, "document_validity");
                deleteWorkspaceRows(connection, "alias_version");
                deleteWorkspaceRows(connection, "entity_alias_map");
                deleteWorkspaceRows(connection, "relation_assertion_evidence");
                deleteWorkspaceRows(connection, "relation_assertion_participant");
                deleteWorkspaceRows(connection, "assertion_cardinality_guard");
                deleteWorkspaceRows(connection, "assertion_supersede_link");
                deleteWorkspaceRows(connection, "relation_assertion");
                deleteWorkspaceRows(connection, "chunk_graph_journals");
                deleteWorkspaceRows(connection, "document_graph_journals");
                deleteWorkspaceRows(connection, "chunk_graph_snapshots");
                deleteWorkspaceRows(connection, "document_graph_snapshots");
                deleteWorkspaceRows(connection, "llm_cache");
                deleteWorkspaceRows(connection, "document_status");
                deleteWorkspaceRows(connection, "chunks");
                deleteWorkspaceRows(connection, "documents");

                var connectionAccess = MySqlJdbcConnectionAccess.forConnection(connection);
                var transactionalDocumentStore = new MySqlDocumentStore(connectionAccess, config, workspaceId);
                var transactionalChunkStore = new MySqlChunkStore(connectionAccess, config, workspaceId);
                var transactionalStatusStore = new MySqlDocumentStatusStore(connectionAccess, config, workspaceId);
                var transactionalTaskDocumentStore = new MySqlTaskDocumentStore(connectionAccess, config, workspaceId);
                var transactionalSnapshotStore = new MySqlDocumentGraphSnapshotStore(connectionAccess, config, workspaceId);
                var transactionalJournalStore = new MySqlDocumentGraphJournalStore(connectionAccess, config, workspaceId);
                for (var document : source.documents()) {
                    transactionalDocumentStore.save(document);
                }
                for (var chunk : source.chunks()) {
                    transactionalChunkStore.save(chunk);
                }
                for (var status : source.documentStatuses()) {
                    transactionalStatusStore.save(status);
                }
                DocumentGraphStateSupport.restore(
                    transactionalSnapshotStore,
                    transactionalJournalStore,
                    java.util.Set.of(),
                    source
                );
                return null;
            });
        } catch (SQLException exception) {
            throw new StorageException("Failed to open MySQL transaction for restore", exception);
        }
    }

    @Override
    public <T> T writeInTransaction(RelationalWriteOperation<T> operation) {
        Objects.requireNonNull(operation, "operation");
        try (var connection = dataSource.getConnection()) {
            var connectionAccess = MySqlJdbcConnectionAccess.forConnection(connection);
            return withTransaction(connection, () -> operation.execute(new RelationalStorageView() {
                @Override
                public DocumentStore documentStore() {
                    return new MySqlDocumentStore(connectionAccess, config, workspaceId);
                }

                @Override
                public ChunkStore chunkStore() {
                    return new MySqlChunkStore(connectionAccess, config, workspaceId);
                }

                @Override
                public DocumentStatusStore documentStatusStore() {
                    return new MySqlDocumentStatusStore(connectionAccess, config, workspaceId);
                }

                @Override
                public DocumentGraphSnapshotStore documentGraphSnapshotStore() {
                    return new MySqlDocumentGraphSnapshotStore(connectionAccess, config, workspaceId);
                }

                @Override
                public DocumentGraphJournalStore documentGraphJournalStore() {
                    return new MySqlDocumentGraphJournalStore(connectionAccess, config, workspaceId);
                }

                @Override
                public TaskStore taskStore() {
                    return new MySqlTaskStore(connectionAccess, config, workspaceId);
                }

                @Override
                public TaskStageStore taskStageStore() {
                    return new MySqlTaskStageStore(connectionAccess, config, workspaceId);
                }

                @Override
                public TaskDocumentStore taskDocumentStore() {
                    return new MySqlTaskDocumentStore(connectionAccess, config, workspaceId);
                }

                @Override
                public Optional<RelationAssertionStore> relationAssertionStore() {
                    return Optional.of(new MySqlRelationAssertionStore(connectionAccess, config));
                }

                @Override
                public Optional<SourceReplacementStore> sourceReplacementStore() {
                    return Optional.of(new MySqlSourceReplacementStore(connectionAccess, config));
                }

                @Override
                public Optional<DocumentValidityStore> documentValidityStore() {
                    return Optional.of(new MySqlDocumentValidityStore(connectionAccess, config));
                }

                @Override
                public Optional<RelationProjectionOutbox> relationProjectionOutbox() {
                    return Optional.of(new MySqlRelationProjectionOutbox(connectionAccess, config));
                }

                @Override
                public Optional<RelationProjectionStore> relationProjectionStore() {
                    return Optional.of(new MySqlRelationProjectionStore(connectionAccess, config));
                }
            }));
        } catch (SQLException exception) {
            throw new StorageException("Failed to open MySQL transaction", exception);
        }
    }

    @Override
    public void close() {
        if (ownsDataSource && ownedDataSource != null) {
            ownedDataSource.close();
        }
    }

    DataSource dataSource() {
        return dataSource;
    }

    SqlStorageConfig config() {
        return config;
    }

    String workspaceId() {
        return workspaceId;
    }

    private static HikariDataSource createDataSource(SqlStorageConfig config, String poolName) {
        var hikariConfig = new HikariConfig();
        hikariConfig.setJdbcUrl(config.jdbcUrl());
        hikariConfig.setUsername(config.username());
        hikariConfig.setPassword(config.password());
        hikariConfig.setMaximumPoolSize(DEFAULT_POOL_SIZE);
        hikariConfig.setMinimumIdle(0);
        hikariConfig.setPoolName(poolName);
        return new HikariDataSource(hikariConfig);
    }

    private void deleteWorkspaceRows(Connection connection, String baseTableName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "DELETE FROM " + config.qualifiedTableName(baseTableName) + " WHERE workspace_id = ?"
        )) {
            statement.setString(1, workspaceId);
            statement.executeUpdate();
        }
    }

    private <T> T withTransaction(Connection connection, SqlSupplier<T> supplier) {
        Throwable primaryFailure = null;
        try {
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                T result = supplier.get();
                connection.commit();
                return result;
            } catch (RuntimeException | Error failure) {
                primaryFailure = failure;
                rollback(connection, failure);
                throw failure;
            } catch (SQLException exception) {
                primaryFailure = exception;
                rollback(connection, exception);
                throw new StorageException("MySQL transaction failed", exception);
            } finally {
                try {
                    restoreAutoCommit(connection, originalAutoCommit);
                } catch (SQLException exception) {
                    if (primaryFailure != null) {
                        primaryFailure.addSuppressed(exception);
                    } else {
                        throw new StorageException("Failed to restore MySQL connection state", exception);
                    }
                }
            }
        } catch (SQLException exception) {
            throw new StorageException("Failed to configure MySQL transaction", exception);
        }
    }

    private static void rollback(Connection connection, Throwable original) {
        try {
            connection.rollback();
        } catch (SQLException rollbackFailure) {
            original.addSuppressed(rollbackFailure);
        }
    }

    private static void restoreAutoCommit(Connection connection, boolean originalAutoCommit) throws SQLException {
        if (connection.getAutoCommit() != originalAutoCommit) {
            connection.setAutoCommit(originalAutoCommit);
        }
    }

    @FunctionalInterface
    private interface SqlSupplier<T> {
        T get() throws SQLException;
    }
}
