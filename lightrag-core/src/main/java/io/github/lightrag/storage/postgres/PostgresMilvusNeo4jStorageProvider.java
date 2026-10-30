package io.github.lightrag.storage.postgres;

import io.github.lightrag.api.KnowledgeGraphView;
import io.github.lightrag.api.WorkspaceScope;
import io.github.lightrag.exception.StorageException;
import io.github.lightrag.indexing.HybridVectorPayloads;
import io.github.lightrag.indexing.RelationCanonicalizer;
import io.github.lightrag.storage.AtomicStorageProvider;
import io.github.lightrag.storage.ChunkStore;
import io.github.lightrag.storage.DocumentGraphJournalStore;
import io.github.lightrag.storage.DocumentGraphSnapshotStore;
import io.github.lightrag.storage.DocumentScopedDeletionStorageProvider;
import io.github.lightrag.storage.DocumentStatusStore;
import io.github.lightrag.storage.DocumentStore;
import io.github.lightrag.storage.GraphStorageAdapter;
import io.github.lightrag.storage.GraphStore;
import io.github.lightrag.storage.HybridVectorStore;
import io.github.lightrag.storage.IndependentlyLockedLlmCacheStore;
import io.github.lightrag.storage.LlmCacheStore;
import io.github.lightrag.storage.MutableGraphStore;
import io.github.lightrag.storage.StorageLockManager;
import io.github.lightrag.storage.StorageCoordinator;
import io.github.lightrag.storage.SnapshotStore;
import io.github.lightrag.storage.TaskDocumentStore;
import io.github.lightrag.storage.TaskStageStore;
import io.github.lightrag.storage.TaskStore;
import io.github.lightrag.storage.VectorStorageAdapter;
import io.github.lightrag.storage.VectorStore;
import io.github.lightrag.storage.milvus.MilvusVectorConfig;
import io.github.lightrag.storage.milvus.MilvusVectorStorageAdapter;
import io.github.lightrag.storage.milvus.MilvusVectorStore;
import io.github.lightrag.storage.neo4j.Neo4jGraphConfig;
import io.github.lightrag.storage.neo4j.Neo4jGraphSnapshot;
import io.github.lightrag.storage.neo4j.Neo4jGraphStorageAdapter;
import io.github.lightrag.temporal.DocumentValidityStore;
import io.github.lightrag.temporal.RelationAssertionStore;
import io.github.lightrag.temporal.RelationProjectionOutbox;
import io.github.lightrag.temporal.RelationProjectionStore;
import io.github.lightrag.temporal.SourceReplacementStore;
import io.github.lightrag.temporal.TemporalGraphView;
import io.github.lightrag.temporal.TemporalStateStore;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class PostgresMilvusNeo4jStorageProvider implements AtomicStorageProvider, DocumentScopedDeletionStorageProvider, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(PostgresMilvusNeo4jStorageProvider.class);
    private static final WorkspaceScope DEFAULT_WORKSPACE = new WorkspaceScope("default");
    private static final long SLOW_LOCK_WAIT_MILLIS = 1_000L;

    private final ReentrantReadWriteLock lock;
    private final StorageLockManager storageLockManager;
    private final ThreadLocal<Boolean> exclusiveStorageLockHeld;
    private final SnapshotStore snapshotStore;
    private final StorageCoordinator coordinator;
    private final PostgresRelationalStorageAdapter relationalAdapter;
    private final GraphStorageAdapter graphAdapter;
    private final VectorStorageAdapter vectorAdapter;
    private final DocumentStore lockedDocumentStore;
    private final ChunkStore lockedChunkStore;
    private final DocumentStatusStore lockedDocumentStatusStore;
    private final TaskStore lockedTaskStore;
    private final TaskStageStore lockedTaskStageStore;
    private final TaskDocumentStore lockedTaskDocumentStore;
    private final LlmCacheStore lockedLlmCacheStore;
    private final VectorStore lockedVectorStore;
    private final GraphStore graphStore;
    private final DocumentGraphSnapshotStore documentGraphSnapshotStore;
    private final DocumentGraphJournalStore documentGraphJournalStore;

    public PostgresMilvusNeo4jStorageProvider(
        PostgresStorageConfig postgresConfig,
        MilvusVectorConfig milvusConfig,
        Neo4jGraphConfig neo4jConfig,
        SnapshotStore snapshotStore
    ) {
        this(postgresConfig, milvusConfig, neo4jConfig, snapshotStore, DEFAULT_WORKSPACE);
    }

    public PostgresMilvusNeo4jStorageProvider(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        MilvusVectorConfig milvusConfig,
        Neo4jGraphConfig neo4jConfig,
        SnapshotStore snapshotStore
    ) {
        this(dataSource, postgresConfig, milvusConfig, neo4jConfig, snapshotStore, DEFAULT_WORKSPACE);
    }

    public PostgresMilvusNeo4jStorageProvider(
        PostgresStorageConfig postgresConfig,
        MilvusVectorConfig milvusConfig,
        Neo4jGraphConfig neo4jConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope
    ) {
        this(buildFromConfigs(postgresConfig, milvusConfig, neo4jConfig, snapshotStore, workspaceScope));
    }

    public PostgresMilvusNeo4jStorageProvider(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        MilvusVectorConfig milvusConfig,
        Neo4jGraphConfig neo4jConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope
    ) {
        this(buildFromDataSourceConfigs(dataSource, postgresConfig, milvusConfig, neo4jConfig, snapshotStore, workspaceScope));
    }

    /**
     * Uses an Apache AGE graph on the same PostgreSQL data source instead of the Neo4j graph
     * projection ({@link PostgresGraphBackend#AGE}); no Neo4j configuration is required.
     */
    public PostgresMilvusNeo4jStorageProvider(
        PostgresStorageConfig postgresConfig,
        MilvusVectorConfig milvusConfig,
        SnapshotStore snapshotStore,
        PostgresGraphBackend graphBackend
    ) {
        this(postgresConfig, milvusConfig, snapshotStore, DEFAULT_WORKSPACE, graphBackend);
    }

    /** See {@link #PostgresMilvusNeo4jStorageProvider(PostgresStorageConfig, MilvusVectorConfig, SnapshotStore, PostgresGraphBackend)}. */
    public PostgresMilvusNeo4jStorageProvider(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        MilvusVectorConfig milvusConfig,
        SnapshotStore snapshotStore,
        PostgresGraphBackend graphBackend
    ) {
        this(dataSource, postgresConfig, milvusConfig, snapshotStore, DEFAULT_WORKSPACE, graphBackend);
    }

    /** See {@link #PostgresMilvusNeo4jStorageProvider(PostgresStorageConfig, MilvusVectorConfig, SnapshotStore, PostgresGraphBackend)}. */
    public PostgresMilvusNeo4jStorageProvider(
        PostgresStorageConfig postgresConfig,
        MilvusVectorConfig milvusConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        PostgresGraphBackend graphBackend
    ) {
        this(buildWithAgeFromConfigs(
            postgresConfig,
            milvusConfig,
            snapshotStore,
            workspaceScope,
            requireAgeGraphBackend(graphBackend)
        ));
    }

    /** See {@link #PostgresMilvusNeo4jStorageProvider(PostgresStorageConfig, MilvusVectorConfig, SnapshotStore, PostgresGraphBackend)}. */
    public PostgresMilvusNeo4jStorageProvider(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        MilvusVectorConfig milvusConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        PostgresGraphBackend graphBackend
    ) {
        this(buildWithAgeFromDataSourceConfigs(
            dataSource,
            postgresConfig,
            milvusConfig,
            snapshotStore,
            workspaceScope,
            requireAgeGraphBackend(graphBackend)
        ));
    }

    /**
     * Uses an Apache AGE graph on the same PostgreSQL data source ({@link PostgresGraphBackend#AGE}) together
     * with an externally supplied vector projection and workspace write lock; no Neo4j or Milvus client
     * configuration is required.
     */
    public PostgresMilvusNeo4jStorageProvider(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        PostgresGraphBackend graphBackend,
        VectorProjection vectorProjection,
        StorageLockManager storageLockManager
    ) {
        this(buildWithAgeFromDataSourceProjections(
            dataSource,
            postgresConfig,
            snapshotStore,
            workspaceScope,
            requireAgeGraphBackend(graphBackend),
            // Validated before the relational adapter and AGE bootstrap touch the database.
            Objects.requireNonNull(vectorProjection, "vectorProjection"),
            Objects.requireNonNull(storageLockManager, "storageLockManager")
        ));
    }

    /**
     * Uses an Apache AGE graph on the same PostgreSQL data source ({@link PostgresGraphBackend#AGE}) and
     * stores vectors as pgvector rows in that data source; no Neo4j or Milvus client configuration is required.
     */
    public PostgresMilvusNeo4jStorageProvider(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        PostgresGraphBackend graphBackend,
        StorageLockManager storageLockManager
    ) {
        this(buildWithAgeAndPgvector(
            dataSource,
            postgresConfig,
            snapshotStore,
            workspaceScope,
            // Validated before the relational adapter and AGE bootstrap touch the database.
            requireAgeGraphBackend(graphBackend),
            Objects.requireNonNull(storageLockManager, "storageLockManager")
        ));
    }

    public PostgresMilvusNeo4jStorageProvider(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        GraphProjection graphProjection,
        VectorProjection vectorProjection
    ) {
        this(buildFromProjections(
            dataSource,
            postgresConfig,
            snapshotStore,
            workspaceScope,
            graphProjection,
            vectorProjection,
            new ReentrantReadWriteLock(true),
            StorageLockManager.noop()
        ));
    }

    public PostgresMilvusNeo4jStorageProvider(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        GraphProjection graphProjection,
        VectorProjection vectorProjection,
        ReentrantReadWriteLock lock
    ) {
        this(buildFromProjections(dataSource, postgresConfig, snapshotStore, workspaceScope, graphProjection, vectorProjection, lock));
    }

    public PostgresMilvusNeo4jStorageProvider(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        GraphProjection graphProjection,
        VectorProjection vectorProjection,
        StorageLockManager storageLockManager
    ) {
        this(buildFromProjections(
            dataSource,
            postgresConfig,
            snapshotStore,
            workspaceScope,
            graphProjection,
            vectorProjection,
            new ReentrantReadWriteLock(true),
            storageLockManager
        ));
    }

    public PostgresMilvusNeo4jStorageProvider(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        GraphStorageAdapter graphAdapter,
        VectorStorageAdapter vectorAdapter
    ) {
        this(buildFromAdapters(dataSource, postgresConfig, snapshotStore, workspaceScope, graphAdapter, vectorAdapter));
    }

    public PostgresMilvusNeo4jStorageProvider(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        GraphStorageAdapter graphAdapter,
        VectorStorageAdapter vectorAdapter,
        StorageLockManager storageLockManager
    ) {
        this(buildFromAdapters(
            dataSource,
            postgresConfig,
            snapshotStore,
            workspaceScope,
            // Validated before the relational adapter touches the database.
            Objects.requireNonNull(graphAdapter, "graphAdapter"),
            Objects.requireNonNull(vectorAdapter, "vectorAdapter"),
            new ReentrantReadWriteLock(true),
            Objects.requireNonNull(storageLockManager, "storageLockManager")
        ));
    }

    /**
     * Uses the supplied graph projection - any Bolt/Cypher-native engine adapter - on a PostgreSQL data
     * source with externally supplied Milvus-space vector projection and workspace write lock; no Neo4j,
     * AGE or Milvus client configuration is required.
     */
    public PostgresMilvusNeo4jStorageProvider(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        GraphStorageAdapter graphAdapter,
        VectorProjection vectorProjection,
        StorageLockManager storageLockManager
    ) {
        this(buildWithGraphAdapterFromDataSourceProjections(
            dataSource,
            postgresConfig,
            snapshotStore,
            workspaceScope,
            // Validated before the relational adapter touches the database.
            Objects.requireNonNull(graphAdapter, "graphAdapter"),
            Objects.requireNonNull(vectorProjection, "vectorProjection"),
            Objects.requireNonNull(storageLockManager, "storageLockManager")
        ));
    }

    private PostgresMilvusNeo4jStorageProvider(Components components) {
        this.lock = components.lock;
        this.snapshotStore = components.snapshotStore;
        this.relationalAdapter = components.relationalAdapter;
        this.graphAdapter = components.graphAdapter;
        this.vectorAdapter = components.vectorAdapter;
        this.coordinator = new StorageCoordinator(
            components.relationalAdapter,
            components.graphAdapter,
            components.vectorAdapter
        );
        this.storageLockManager = Objects.requireNonNull(
            components.storageLockManager,
            "storageLockManager"
        );
        this.exclusiveStorageLockHeld = ThreadLocal.withInitial(() -> Boolean.FALSE);
        this.lockedDocumentStore = new LockedDocumentStore(coordinator.documentStore());
        this.lockedChunkStore = new LockedChunkStore(coordinator.chunkStore());
        this.lockedDocumentStatusStore = new LockedDocumentStatusStore(coordinator.documentStatusStore());
        this.lockedTaskStore = new LockedTaskStore(coordinator.taskStore());
        this.lockedTaskStageStore = new LockedTaskStageStore(coordinator.taskStageStore());
        this.lockedTaskDocumentStore = new LockedTaskDocumentStore(coordinator.taskDocumentStore());
        this.lockedLlmCacheStore = new IndependentlyLockedLlmCacheStore(coordinator.llmCacheStore());
        this.lockedVectorStore = new LockedVectorStore(coordinator.vectorStore());
        this.graphStore = new MirroringGraphStore();
        this.documentGraphSnapshotStore = coordinator.documentGraphSnapshotStore();
        this.documentGraphJournalStore = coordinator.documentGraphJournalStore();
    }

    @Override
    public DocumentStore documentStore() {
        return lockedDocumentStore;
    }

    @Override
    public ChunkStore chunkStore() {
        return lockedChunkStore;
    }

    @Override
    public GraphStore graphStore() {
        return graphStore;
    }

    @Override
    public VectorStore vectorStore() {
        return lockedVectorStore;
    }

    @Override
    public DocumentStatusStore documentStatusStore() {
        return lockedDocumentStatusStore;
    }

    @Override
    public TaskStore taskStore() {
        return lockedTaskStore;
    }

    @Override
    public TaskStageStore taskStageStore() {
        return lockedTaskStageStore;
    }

    @Override
    public TaskDocumentStore taskDocumentStore() {
        return lockedTaskDocumentStore;
    }

    @Override
    public LlmCacheStore llmCacheStore() {
        return lockedLlmCacheStore;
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
    public TemporalGraphView temporalGraphView(String workspaceId) {
        return coordinator.temporalGraphView(workspaceId);
    }

    @Override
    public RelationAssertionStore relationAssertionStore() {
        return coordinator.relationAssertionStore();
    }

    @Override
    public SourceReplacementStore sourceReplacementStore() {
        return coordinator.sourceReplacementStore();
    }

    @Override
    public DocumentValidityStore documentValidityStore() {
        return coordinator.documentValidityStore();
    }

    @Override
    public RelationProjectionOutbox relationProjectionOutbox() {
        return coordinator.relationProjectionOutbox();
    }

    @Override
    public RelationProjectionStore relationProjectionStore() {
        return coordinator.relationProjectionStore();
    }

    @Override
    public TemporalStateStore temporalStateStore() {
        return coordinator.temporalStateStore();
    }

    @Override
    public <T> T writeAtomically(AtomicOperation<T> operation) {
        Objects.requireNonNull(operation, "operation");
        long started = System.nanoTime();
        try {
            return withExclusiveWriteScope(() -> coordinator.writeAtomically(operation));
        } finally {
            log.info(
                "LightRAG postgres-milvus-neo4j provider writeAtomically completed: totalMs={}",
                elapsedMillis(started, System.nanoTime())
            );
        }
    }

    @Override
    public void restore(SnapshotStore.Snapshot snapshot) {
        var source = Objects.requireNonNull(snapshot, "snapshot");
        long started = System.nanoTime();
        try {
            withExclusiveWriteScope(() -> {
                coordinator.restore(source);
                return null;
            });
        } finally {
            log.info(
                "LightRAG postgres-milvus-neo4j provider restore completed: documents={}, chunks={}, entities={}, relations={}, vectorNamespaces={}, totalMs={}",
                source.documents().size(),
                source.chunks().size(),
                source.entities().size(),
                source.relations().size(),
                source.vectors().size(),
                elapsedMillis(started, System.nanoTime())
            );
        }
    }

    @Override
    public DocumentDeletionResult deleteDocumentDerivedState(String documentId, List<String> chunkIds) {
        var targetDocumentId = requireNonBlank(documentId, "documentId");
        var targetChunkIds = new LinkedHashSet<>(List.copyOf(Objects.requireNonNull(chunkIds, "chunkIds")));
        long started = System.nanoTime();
        return withExclusiveWriteScope(() -> {
            long resolveStarted = System.nanoTime();
            var existingChunks = targetChunkIds.isEmpty()
                ? coordinator.chunkStore().listByDocument(targetDocumentId)
                : coordinator.chunkStore().loadAll(List.copyOf(targetChunkIds)).values().stream()
                    .filter(chunk -> chunk.documentId().equals(targetDocumentId))
                    .toList();
            var effectiveChunkIds = existingChunks.stream()
                .map(ChunkStore.ChunkRecord::id)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
            var graphMutation = resolveGraphMutation(effectiveChunkIds);
            long resolvedAt = System.nanoTime();

            int relationsDeleted = deleteRelations(graphMutation.relationsToDelete());
            int entitiesDeleted = deleteEntities(graphMutation.entitiesToDelete());
            int relationsUpdated = saveRelations(graphMutation.relationsToUpdate());
            int entitiesUpdated = saveEntities(graphMutation.entitiesToUpdate());
            long graphAt = System.nanoTime();

            int vectorNamespacesTouched = deleteVectors(effectiveChunkIds, graphMutation.entitiesToDelete(), graphMutation.relationsToDelete());
            long vectorsAt = System.nanoTime();

            var relationalResult = deleteRelationalDocumentRows(targetDocumentId, effectiveChunkIds);
            long relationalAt = System.nanoTime();
            var result = new DocumentDeletionResult(
                targetDocumentId,
                effectiveChunkIds.size(),
                relationalResult.documentsDeleted(),
                relationalResult.chunksDeleted(),
                relationalResult.statusesDeleted(),
                relationalResult.graphSnapshotsDeleted(),
                relationalResult.graphJournalsDeleted(),
                entitiesDeleted,
                entitiesUpdated,
                relationsDeleted,
                relationsUpdated,
                vectorNamespacesTouched
            );
            log.info(
                "LightRAG targeted document delete completed: documentId={}, chunks={}, documentsDeleted={}, chunksDeleted={}, statusesDeleted={}, graphSnapshotsDeleted={}, graphJournalsDeleted={}, entitiesDeleted={}, entitiesUpdated={}, relationsDeleted={}, relationsUpdated={}, vectorNamespacesTouched={}, resolveMs={}, graphMs={}, vectorMs={}, relationalMs={}, totalMs={}",
                result.documentId(),
                result.chunkCount(),
                result.documentsDeleted(),
                result.chunksDeleted(),
                result.statusesDeleted(),
                result.graphSnapshotsDeleted(),
                result.graphJournalsDeleted(),
                result.entitiesDeleted(),
                result.entitiesUpdated(),
                result.relationsDeleted(),
                result.relationsUpdated(),
                result.vectorNamespacesTouched(),
                elapsedMillis(resolveStarted, resolvedAt),
                elapsedMillis(resolvedAt, graphAt),
                elapsedMillis(graphAt, vectorsAt),
                elapsedMillis(vectorsAt, relationalAt),
                elapsedMillis(started, relationalAt)
            );
            return result;
        });
    }

    @Override
    public void close() {
        coordinator.close();
    }

    private static Components buildFromConfigs(
        PostgresStorageConfig postgresConfig,
        MilvusVectorConfig milvusConfig,
        Neo4jGraphConfig neo4jConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope
    ) {
        var relationalAdapter = new PostgresRelationalStorageAdapter(
            Objects.requireNonNull(postgresConfig, "postgresConfig"),
            Objects.requireNonNull(snapshotStore, "snapshotStore"),
            Objects.requireNonNull(workspaceScope, "workspaceScope")
        );
        var graphAdapter = new Neo4jGraphStorageAdapter(
            Objects.requireNonNull(neo4jConfig, "neo4jConfig"),
            workspaceScope
        );
        var vectorAdapter = new MilvusVectorStorageAdapter(
            new MilvusVectorStore(
                Objects.requireNonNull(milvusConfig, "milvusConfig"),
                workspaceScope.workspaceId()
            ),
            snapshot -> buildMilvusPayloads(snapshot, relationalAdapter)
        );
        return new Components(
            snapshotStore,
            relationalAdapter,
            graphAdapter,
            vectorAdapter,
            new ReentrantReadWriteLock(true),
            StorageLockManager.noop()
        );
    }

    private static Components buildFromDataSourceConfigs(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        MilvusVectorConfig milvusConfig,
        Neo4jGraphConfig neo4jConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope
    ) {
        var relationalAdapter = new PostgresRelationalStorageAdapter(
            Objects.requireNonNull(dataSource, "dataSource"),
            Objects.requireNonNull(postgresConfig, "postgresConfig"),
            Objects.requireNonNull(snapshotStore, "snapshotStore"),
            Objects.requireNonNull(workspaceScope, "workspaceScope")
        );
        var graphAdapter = new Neo4jGraphStorageAdapter(
            Objects.requireNonNull(neo4jConfig, "neo4jConfig"),
            workspaceScope
        );
        var vectorAdapter = new MilvusVectorStorageAdapter(
            new MilvusVectorStore(
                Objects.requireNonNull(milvusConfig, "milvusConfig"),
                workspaceScope.workspaceId()
            ),
            snapshot -> buildMilvusPayloads(snapshot, relationalAdapter)
        );
        return new Components(
            snapshotStore,
            relationalAdapter,
            graphAdapter,
            vectorAdapter,
            new ReentrantReadWriteLock(true),
            StorageLockManager.noop()
        );
    }

    private static Components buildWithAgeFromConfigs(
        PostgresStorageConfig postgresConfig,
        MilvusVectorConfig milvusConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        PostgresGraphBackend graphBackend
    ) {
        var relationalAdapter = new PostgresRelationalStorageAdapter(
            Objects.requireNonNull(postgresConfig, "postgresConfig"),
            Objects.requireNonNull(snapshotStore, "snapshotStore"),
            Objects.requireNonNull(workspaceScope, "workspaceScope")
        );
        return buildWithAge(relationalAdapter, milvusConfig, snapshotStore, workspaceScope, graphBackend);
    }

    private static Components buildWithAgeFromDataSourceConfigs(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        MilvusVectorConfig milvusConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        PostgresGraphBackend graphBackend
    ) {
        var relationalAdapter = new PostgresRelationalStorageAdapter(
            Objects.requireNonNull(dataSource, "dataSource"),
            Objects.requireNonNull(postgresConfig, "postgresConfig"),
            Objects.requireNonNull(snapshotStore, "snapshotStore"),
            Objects.requireNonNull(workspaceScope, "workspaceScope")
        );
        return buildWithAge(relationalAdapter, milvusConfig, snapshotStore, workspaceScope, graphBackend);
    }

    private static Components buildWithAgeFromDataSourceProjections(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        PostgresGraphBackend graphBackend,
        VectorProjection vectorProjection,
        StorageLockManager storageLockManager
    ) {
        var relationalAdapter = new PostgresRelationalStorageAdapter(
            Objects.requireNonNull(dataSource, "dataSource"),
            Objects.requireNonNull(postgresConfig, "postgresConfig"),
            Objects.requireNonNull(snapshotStore, "snapshotStore"),
            Objects.requireNonNull(workspaceScope, "workspaceScope")
        );
        return buildWithAge(
            relationalAdapter,
            vectorProjection,
            snapshotStore,
            workspaceScope,
            graphBackend,
            storageLockManager
        );
    }

    /**
     * Family mode: relational rows and Milvus vectors share the given PostgreSQL data source, the
     * graph projection is the supplied adapter (an external Bolt/Cypher-native engine), and vector
     * payload snapshots resolve against the relational rows. No AGE bootstrap runs.
     */
    private static Components buildWithGraphAdapterFromDataSourceProjections(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        GraphStorageAdapter graphAdapter,
        VectorProjection vectorProjection,
        StorageLockManager storageLockManager
    ) {
        var relationalAdapter = new PostgresRelationalStorageAdapter(
            Objects.requireNonNull(dataSource, "dataSource"),
            Objects.requireNonNull(postgresConfig, "postgresConfig"),
            Objects.requireNonNull(snapshotStore, "snapshotStore"),
            Objects.requireNonNull(workspaceScope, "workspaceScope")
        );
        var vectorAdapter = new MilvusVectorStorageAdapter(
            vectorProjection,
            snapshot -> buildMilvusPayloads(snapshot, relationalAdapter)
        );
        return new Components(
            snapshotStore,
            relationalAdapter,
            graphAdapter,
            vectorAdapter,
            new ReentrantReadWriteLock(true),
            storageLockManager
        );
    }

    /**
     * Family mode: relational rows, the AGE graph and pgvector vectors share the same PostgreSQL data
     * source. Vectors are written through the relational transaction and the schema manager owns the
     * vectors table (including its ANN index).
     */
    private static Components buildWithAgeAndPgvector(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        PostgresGraphBackend graphBackend,
        StorageLockManager storageLockManager
    ) {
        var source = Objects.requireNonNull(dataSource, "dataSource");
        var config = Objects.requireNonNull(postgresConfig, "postgresConfig");
        var snapshots = Objects.requireNonNull(snapshotStore, "snapshotStore");
        var scope = Objects.requireNonNull(workspaceScope, "workspaceScope");
        var relationalAdapter = new PostgresRelationalStorageAdapter(source, config, snapshots, scope, true);
        var alignedConfig = relationalAdapter.config();
        new PostgresSchemaManager(source, alignedConfig).bootstrap();
        var workspaceId = scope.workspaceId();
        new PostgresAgeBootstrap(source, workspaceId).bootstrap();
        var graphAdapter = new PostgresAgeGraphStorageAdapter(source, workspaceId);
        var vectorAdapter = new PostgresVectorStorageAdapter(
            new PostgresVectorStore(source, alignedConfig, workspaceId)
        );
        return new Components(
            snapshots,
            relationalAdapter,
            graphAdapter,
            vectorAdapter,
            new ReentrantReadWriteLock(true),
            storageLockManager
        );
    }

    private static Components buildWithAge(
        PostgresRelationalStorageAdapter relationalAdapter,
        MilvusVectorConfig milvusConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        PostgresGraphBackend graphBackend
    ) {
        var dataSource = relationalAdapter.dataSource();
        var workspaceId = workspaceScope.workspaceId();
        new PostgresAgeBootstrap(dataSource, workspaceId).bootstrap();
        var graphAdapter = new PostgresAgeGraphStorageAdapter(dataSource, workspaceId);
        var vectorAdapter = new MilvusVectorStorageAdapter(
            new MilvusVectorStore(
                Objects.requireNonNull(milvusConfig, "milvusConfig"),
                workspaceId
            ),
            snapshot -> buildMilvusPayloads(snapshot, relationalAdapter)
        );
        return new Components(
            snapshotStore,
            relationalAdapter,
            graphAdapter,
            vectorAdapter,
            new ReentrantReadWriteLock(true),
            StorageLockManager.noop()
        );
    }

    private static Components buildWithAge(
        PostgresRelationalStorageAdapter relationalAdapter,
        VectorProjection vectorProjection,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        PostgresGraphBackend graphBackend,
        StorageLockManager storageLockManager
    ) {
        var dataSource = relationalAdapter.dataSource();
        var workspaceId = workspaceScope.workspaceId();
        new PostgresAgeBootstrap(dataSource, workspaceId).bootstrap();
        var graphAdapter = new PostgresAgeGraphStorageAdapter(dataSource, workspaceId);
        var vectorAdapter = new MilvusVectorStorageAdapter(
            Objects.requireNonNull(vectorProjection, "vectorProjection"),
            snapshot -> buildMilvusPayloads(snapshot, relationalAdapter)
        );
        return new Components(
            snapshotStore,
            relationalAdapter,
            graphAdapter,
            vectorAdapter,
            new ReentrantReadWriteLock(true),
            storageLockManager
        );
    }

    private static PostgresGraphBackend requireAgeGraphBackend(PostgresGraphBackend graphBackend) {
        var backend = Objects.requireNonNull(graphBackend, "graphBackend");
        if (backend != PostgresGraphBackend.AGE) {
            throw new IllegalArgumentException(
                "postgres-milvus-neo4j graph backend must be AGE; got " + backend
                    + " (NEO4J is the default projection — use the constructor without a graph backend argument, "
                    + "and TABLE is not available for this storage type)"
            );
        }
        return backend;
    }

    private static Components buildFromProjections(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        GraphProjection graphProjection,
        VectorProjection vectorProjection,
        ReentrantReadWriteLock lock
    ) {
        return buildFromProjections(
            dataSource,
            postgresConfig,
            snapshotStore,
            workspaceScope,
            graphProjection,
            vectorProjection,
            lock,
            StorageLockManager.noop()
        );
    }

    private static Components buildFromProjections(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        GraphProjection graphProjection,
        VectorProjection vectorProjection,
        ReentrantReadWriteLock lock,
        StorageLockManager storageLockManager
    ) {
        Objects.requireNonNull(lock, "lock");
        var relationalAdapter = new PostgresRelationalStorageAdapter(
            Objects.requireNonNull(dataSource, "dataSource"),
            Objects.requireNonNull(postgresConfig, "postgresConfig"),
            Objects.requireNonNull(snapshotStore, "snapshotStore"),
            Objects.requireNonNull(workspaceScope, "workspaceScope")
        );
        var graphAdapter = new Neo4jGraphStorageAdapter(Objects.requireNonNull(graphProjection, "graphProjection"));
        var vectorAdapter = new MilvusVectorStorageAdapter(
            Objects.requireNonNull(vectorProjection, "vectorProjection"),
            snapshot -> buildMilvusPayloads(snapshot, relationalAdapter)
        );
        return new Components(snapshotStore, relationalAdapter, graphAdapter, vectorAdapter, lock, storageLockManager);
    }

    private static Components buildFromAdapters(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        GraphStorageAdapter graphAdapter,
        VectorStorageAdapter vectorAdapter
    ) {
        return buildFromAdapters(
            dataSource,
            postgresConfig,
            snapshotStore,
            workspaceScope,
            graphAdapter,
            vectorAdapter,
            new ReentrantReadWriteLock(true),
            StorageLockManager.noop()
        );
    }

    private static Components buildFromAdapters(
        DataSource dataSource,
        PostgresStorageConfig postgresConfig,
        SnapshotStore snapshotStore,
        WorkspaceScope workspaceScope,
        GraphStorageAdapter graphAdapter,
        VectorStorageAdapter vectorAdapter,
        ReentrantReadWriteLock lock,
        StorageLockManager storageLockManager
    ) {
        Objects.requireNonNull(lock, "lock");
        var relationalAdapter = new PostgresRelationalStorageAdapter(
            Objects.requireNonNull(dataSource, "dataSource"),
            Objects.requireNonNull(postgresConfig, "postgresConfig"),
            Objects.requireNonNull(snapshotStore, "snapshotStore"),
            Objects.requireNonNull(workspaceScope, "workspaceScope")
        );
        return new Components(
            snapshotStore,
            relationalAdapter,
            Objects.requireNonNull(graphAdapter, "graphAdapter"),
            Objects.requireNonNull(vectorAdapter, "vectorAdapter"),
            lock,
            storageLockManager
        );
    }

    private static Map<String, List<io.github.lightrag.storage.HybridVectorStore.EnrichedVectorRecord>> buildMilvusPayloads(
        VectorStorageAdapter.VectorSnapshot snapshot,
        PostgresRelationalStorageAdapter relationalAdapter
    ) {
        return Map.of(
            "chunks", HybridVectorPayloads.chunkPayloads(
                relationalAdapter.chunkStore().list().stream().map(PostgresMilvusNeo4jStorageProvider::toChunk).toList(),
                snapshot.namespaces().getOrDefault("chunks", List.of())
            ),
            "entities", HybridVectorPayloads.entityPayloads(
                relationalAdapter.graphStore().allEntities().stream().map(PostgresMilvusNeo4jStorageProvider::toEntity).toList(),
                snapshot.namespaces().getOrDefault("entities", List.of())
            ),
            "relations", HybridVectorPayloads.relationPayloads(
                relationalAdapter.graphStore().allRelations().stream().map(PostgresMilvusNeo4jStorageProvider::toRelation).toList(),
                snapshot.namespaces().getOrDefault("relations", List.of())
            )
        );
    }

    private static io.github.lightrag.types.Entity toEntity(GraphStore.EntityRecord entityRecord) {
        return new io.github.lightrag.types.Entity(
            entityRecord.id(),
            entityRecord.name(),
            entityRecord.type(),
            entityRecord.description(),
            entityRecord.aliases(),
            entityRecord.sourceChunkIds(),
            entityRecord.filePath(),
            entityRecord.attributes()
        );
    }

    private static io.github.lightrag.types.Relation toRelation(GraphStore.RelationRecord relationRecord) {
        return new io.github.lightrag.types.Relation(
            relationRecord.id(),
            relationRecord.srcId(),
            relationRecord.tgtId(),
            relationRecord.keywords(),
            relationRecord.description(),
            relationRecord.weight(),
            relationRecord.sourceId(),
            relationRecord.filePath(),
            relationRecord.attributes()
        );
    }

    private static io.github.lightrag.types.Chunk toChunk(ChunkStore.ChunkRecord chunkRecord) {
        return new io.github.lightrag.types.Chunk(
            chunkRecord.id(),
            chunkRecord.documentId(),
            chunkRecord.text(),
            chunkRecord.tokenCount(),
            chunkRecord.order(),
            chunkRecord.metadata()
        );
    }

    private GraphMutation resolveGraphMutation(Set<String> targetChunkIds) {
        if (targetChunkIds.isEmpty()) {
            return GraphMutation.empty();
        }
        var entitiesToDelete = new LinkedHashSet<String>();
        var entitiesToUpdate = new java.util.ArrayList<GraphStore.EntityRecord>();
        for (var entity : coordinator.graphStore().allEntities()) {
            var retainedChunkIds = entity.sourceChunkIds().stream()
                .filter(chunkId -> !targetChunkIds.contains(chunkId))
                .toList();
            if (retainedChunkIds.size() == entity.sourceChunkIds().size()) {
                continue;
            }
            if (retainedChunkIds.isEmpty()) {
                entitiesToDelete.add(entity.id());
                continue;
            }
            entitiesToUpdate.add(new GraphStore.EntityRecord(
                entity.id(),
                entity.name(),
                entity.type(),
                entity.description(),
                entity.aliases(),
                retainedChunkIds,
                entity.filePath(),
                entity.attributes()
            ));
        }

        var retainedEntityIds = new LinkedHashSet<String>();
        for (var entity : coordinator.graphStore().allEntities()) {
            if (!entitiesToDelete.contains(entity.id())) {
                retainedEntityIds.add(entity.id());
            }
        }
        for (var entity : entitiesToUpdate) {
            retainedEntityIds.add(entity.id());
        }

        var relationsToDelete = new LinkedHashSet<String>();
        var relationsToUpdate = new java.util.ArrayList<GraphStore.RelationRecord>();
        for (var relation : coordinator.graphStore().allRelations()) {
            var retainedChunkIds = relation.sourceChunkIds().stream()
                .filter(chunkId -> !targetChunkIds.contains(chunkId))
                .toList();
            if (retainedChunkIds.isEmpty()
                || !retainedEntityIds.contains(relation.srcId())
                || !retainedEntityIds.contains(relation.tgtId())) {
                relationsToDelete.add(relation.id());
                continue;
            }
            if (retainedChunkIds.size() == relation.sourceChunkIds().size()) {
                continue;
            }
            relationsToUpdate.add(new GraphStore.RelationRecord(
                relation.id(),
                relation.srcId(),
                relation.tgtId(),
                relation.keywords(),
                relation.description(),
                relation.weight(),
                RelationCanonicalizer.joinValues(retainedChunkIds),
                relation.filePath(),
                relation.attributes()
            ));
        }
        return new GraphMutation(
            List.copyOf(entitiesToDelete),
            List.copyOf(entitiesToUpdate),
            List.copyOf(relationsToDelete),
            List.copyOf(relationsToUpdate)
        );
    }

    private int saveEntities(List<GraphStore.EntityRecord> entities) {
        if (entities.isEmpty()) {
            return 0;
        }
        coordinator.graphStore().saveEntities(entities);
        return entities.size();
    }

    private int saveRelations(List<GraphStore.RelationRecord> relations) {
        if (relations.isEmpty()) {
            return 0;
        }
        coordinator.graphStore().saveRelations(relations);
        return relations.size();
    }

    private int deleteEntities(List<String> entityIds) {
        if (entityIds.isEmpty()) {
            return 0;
        }
        var relationalDeleted = ((MutableGraphStore) relationalAdapter.graphStore()).deleteEntities(entityIds);
        var graphDeleted = ((MutableGraphStore) graphAdapter.graphStore()).deleteEntities(entityIds);
        return Math.max(relationalDeleted, graphDeleted);
    }

    private int deleteRelations(List<String> relationIds) {
        if (relationIds.isEmpty()) {
            return 0;
        }
        var relationalDeleted = ((MutableGraphStore) relationalAdapter.graphStore()).deleteRelations(relationIds);
        var graphDeleted = ((MutableGraphStore) graphAdapter.graphStore()).deleteRelations(relationIds);
        return Math.max(relationalDeleted, graphDeleted);
    }

    private int deleteVectors(Set<String> chunkIds, List<String> entityIds, List<String> relationIds) {
        var vectorStore = vectorAdapter.vectorStore();
        if (vectorStore instanceof PostgresVectorStore postgresVectorStore) {
            var touched = 0;
            if (!chunkIds.isEmpty()) {
                postgresVectorStore.deleteIds("chunks", List.copyOf(chunkIds));
                touched++;
            }
            if (!entityIds.isEmpty()) {
                postgresVectorStore.deleteIds("entities", entityIds);
                touched++;
            }
            if (!relationIds.isEmpty()) {
                postgresVectorStore.deleteIds("relations", relationIds);
                touched++;
            }
            return touched;
        }
        if (!(vectorAdapter instanceof MilvusVectorStorageAdapter milvusAdapter)) {
            return 0;
        }
        if (!(milvusAdapter.vectorStore() instanceof MilvusVectorStorageAdapter.Projection projection)) {
            return 0;
        }
        var touched = 0;
        if (!chunkIds.isEmpty()) {
            projection.deleteIds("chunks", List.copyOf(chunkIds));
            touched++;
        }
        if (!entityIds.isEmpty()) {
            projection.deleteIds("entities", entityIds);
            touched++;
        }
        if (!relationIds.isEmpty()) {
            projection.deleteIds("relations", relationIds);
            touched++;
        }
        if (touched > 0) {
            projection.flushNamespaces(List.of("chunks", "entities", "relations"));
        }
        return touched;
    }

    private RelationalDocumentDeleteResult deleteRelationalDocumentRows(String documentId, Set<String> chunkIds) {
        return relationalAdapter.deleteDocumentRows(documentId, chunkIds);
    }

    public interface GraphProjection extends Neo4jGraphStorageAdapter.Projection {
        @Override
        Neo4jGraphSnapshot captureSnapshot();

        @Override
        void restore(Neo4jGraphSnapshot snapshot);

        @Override
        void close();
    }

    public interface VectorProjection extends MilvusVectorStorageAdapter.Projection {
        @Override
        void deleteNamespace(String namespace);

        @Override
        void flushNamespaces(List<String> namespaces);

        @Override
        void close();
    }

    private final class MirroringGraphStore implements GraphStore {
        @Override
        public void saveEntity(EntityRecord entity) {
            writeAtomically(storage -> {
                storage.graphStore().saveEntity(entity);
                return null;
            });
        }

        @Override
        public void saveRelation(RelationRecord relation) {
            writeAtomically(storage -> {
                storage.graphStore().saveRelation(relation);
                return null;
            });
        }

        @Override
        public Optional<EntityRecord> loadEntity(String entityId) {
            return withReadLock(() -> coordinator.graphStore().loadEntity(entityId));
        }

        @Override
        public Optional<RelationRecord> loadRelation(String relationId) {
            return withReadLock(() -> coordinator.graphStore().loadRelation(relationId));
        }

        @Override
        public List<EntityRecord> loadEntities(List<String> entityIds) {
            return withReadLock(() -> coordinator.graphStore().loadEntities(entityIds));
        }

        @Override
        public List<RelationRecord> loadRelations(List<String> relationIds) {
            return withReadLock(() -> coordinator.graphStore().loadRelations(relationIds));
        }

        @Override
        public List<EntityRecord> allEntities() {
            return withReadLock(() -> coordinator.graphStore().allEntities());
        }

        @Override
        public List<RelationRecord> allRelations() {
            return withReadLock(() -> coordinator.graphStore().allRelations());
        }

        @Override
        public List<RelationRecord> findRelations(String entityId) {
            return withReadLock(() -> coordinator.graphStore().findRelations(entityId));
        }

        @Override
        public List<EntityRecord> searchEntitiesByText(String query) {
            return withReadLock(() -> coordinator.graphStore().searchEntitiesByText(query));
        }

        @Override
        public Map<String, List<RelationRecord>> findRelations(List<String> entityIds) {
            return withReadLock(() -> coordinator.graphStore().findRelations(entityIds));
        }

        @Override
        public Map<String, Integer> degrees(java.util.Collection<String> entityIds) {
            return withReadLock(() -> coordinator.graphStore().degrees(entityIds));
        }

        @Override
        public KnowledgeGraphView getKnowledgeGraph(String nodeLabel, int maxDepth, int maxNodes) {
            return withReadLock(() -> coordinator.graphStore().getKnowledgeGraph(nodeLabel, maxDepth, maxNodes));
        }

        /**
         * Ad-hoc Cypher is the caller's statement (it may write), so it runs directly on the
         * backing store: no read lock and no writeAtomically staging, matching the direct console
         * access the Neo4j graph backend already had.
         */
        @Override
        public CypherQueryResult executeCypher(String cypher, Map<String, Object> parameters) {
            return coordinator.graphStore().executeCypher(cypher, parameters);
        }
    }

    private final class LockedDocumentStore implements DocumentStore {
        private final DocumentStore delegate;

        private LockedDocumentStore(DocumentStore delegate) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
        }

        @Override
        public void save(DocumentRecord document) {
            withWriteLock(() -> delegate.save(document));
        }

        @Override
        public Optional<DocumentRecord> load(String documentId) {
            return withReadLock(() -> delegate.load(documentId));
        }

        @Override
        public List<DocumentRecord> list() {
            return withReadLock(delegate::list);
        }

        @Override
        public boolean contains(String documentId) {
            return withReadLock(() -> delegate.contains(documentId));
        }
    }

    private final class LockedChunkStore implements ChunkStore {
        private final ChunkStore delegate;

        private LockedChunkStore(ChunkStore delegate) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
        }

        @Override
        public void save(ChunkRecord chunk) {
            withWriteLock(() -> delegate.save(chunk));
        }

        @Override
        public Optional<ChunkRecord> load(String chunkId) {
            return withReadLock(() -> delegate.load(chunkId));
        }

        @Override
        public Map<String, ChunkRecord> loadAll(List<String> chunkIds) {
            return withReadLock(() -> delegate.loadAll(chunkIds));
        }

        @Override
        public List<ChunkRecord> list() {
            return withReadLock(delegate::list);
        }

        @Override
        public List<ChunkRecord> listByDocument(String documentId) {
            return withReadLock(() -> delegate.listByDocument(documentId));
        }
    }

    private final class LockedDocumentStatusStore implements DocumentStatusStore {
        private final DocumentStatusStore delegate;

        private LockedDocumentStatusStore(DocumentStatusStore delegate) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
        }

        @Override
        public void save(StatusRecord statusRecord) {
            withWriteLock(() -> delegate.save(statusRecord));
        }

        @Override
        public Optional<StatusRecord> load(String documentId) {
            return withReadLock(() -> delegate.load(documentId));
        }

        @Override
        public List<StatusRecord> list() {
            return withReadLock(delegate::list);
        }

        @Override
        public void delete(String documentId) {
            withWriteLock(() -> delegate.delete(documentId));
        }
    }

    private final class LockedTaskStore implements TaskStore {
        private final TaskStore delegate;

        private LockedTaskStore(TaskStore delegate) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
        }

        @Override
        public void save(TaskRecord taskRecord) {
            withWriteLock(() -> delegate.save(taskRecord));
        }

        @Override
        public Optional<TaskRecord> load(String taskId) {
            return withReadLock(() -> delegate.load(taskId));
        }

        @Override
        public List<TaskRecord> list() {
            return withReadLock(delegate::list);
        }

        @Override
        public void delete(String taskId) {
            withWriteLock(() -> delegate.delete(taskId));
        }
    }

    private final class LockedTaskStageStore implements TaskStageStore {
        private final TaskStageStore delegate;

        private LockedTaskStageStore(TaskStageStore delegate) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
        }

        @Override
        public void save(TaskStageRecord taskStageRecord) {
            withWriteLock(() -> delegate.save(taskStageRecord));
        }

        @Override
        public List<TaskStageRecord> listByTask(String taskId) {
            return withReadLock(() -> delegate.listByTask(taskId));
        }

        @Override
        public void deleteByTask(String taskId) {
            withWriteLock(() -> delegate.deleteByTask(taskId));
        }
    }

    private final class LockedTaskDocumentStore implements TaskDocumentStore {
        private final TaskDocumentStore delegate;

        private LockedTaskDocumentStore(TaskDocumentStore delegate) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
        }

        @Override
        public void save(TaskDocumentRecord record) {
            withWriteLock(() -> delegate.save(record));
        }

        @Override
        public Optional<TaskDocumentRecord> load(String taskId, String documentId) {
            return withReadLock(() -> delegate.load(taskId, documentId));
        }

        @Override
        public List<TaskDocumentRecord> listByTask(String taskId) {
            return withReadLock(() -> delegate.listByTask(taskId));
        }

        @Override
        public void deleteByTask(String taskId) {
            withWriteLock(() -> delegate.deleteByTask(taskId));
        }
    }

    private final class LockedVectorStore implements HybridVectorStore {
        private final VectorStore delegate;

        private LockedVectorStore(VectorStore delegate) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
        }

        @Override
        public void saveAll(String namespace, List<VectorRecord> vectors) {
            withWriteLock(() -> delegate.saveAll(namespace, vectors));
        }

        @Override
        public List<VectorMatch> search(String namespace, List<Double> queryVector, int topK) {
            return withReadLock(() -> delegate.search(namespace, queryVector, topK));
        }

        @Override
        public List<VectorRecord> list(String namespace) {
            return withReadLock(() -> delegate.list(namespace));
        }

        @Override
        public void saveAllEnriched(String namespace, List<EnrichedVectorRecord> records) {
            if (delegate instanceof HybridVectorStore hybridVectorStore) {
                withWriteLock(() -> hybridVectorStore.saveAllEnriched(namespace, records));
                return;
            }
            // Plain stores (for example the pgvector baseline) keep only the dense vector; the keyword
            // payload has no column there, matching the non-hybrid degradation in VectorSearches.
            withWriteLock(() -> delegate.saveAll(
                namespace,
                records.stream().map(EnrichedVectorRecord::toVectorRecord).toList()
            ));
        }

        @Override
        public List<VectorMatch> search(String namespace, SearchRequest request) {
            if (delegate instanceof HybridVectorStore hybridVectorStore) {
                return withReadLock(() -> hybridVectorStore.search(namespace, request));
            }
            if (request.queryVector().isEmpty()) {
                log.info(
                    "LightRAG vector search degraded: storeType={}, namespace={}, mode={} carries no query vector and the delegate has no keyword index; returning no matches",
                    delegate.getClass().getSimpleName(),
                    namespace,
                    request.mode()
                );
                return List.of();
            }
            if (request.mode() != SearchMode.SEMANTIC) {
                log.info(
                    "LightRAG vector search degraded: storeType={}, namespace={}, mode={} has no keyword index on the delegate; falling back to dense-only search",
                    delegate.getClass().getSimpleName(),
                    namespace,
                    request.mode()
                );
            }
            return withReadLock(() -> delegate.search(namespace, request.queryVector(), request.topK()));
        }
    }

    private <T> T withReadLock(RuntimeSupplier<T> supplier) {
        var readLock = lock.readLock();
        long waitStarted = System.nanoTime();
        try {
            readLock.lockInterruptibly();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new StorageException(
                "Interrupted while waiting for the LightRAG postgres-milvus-neo4j provider read lock",
                interrupted
            );
        }
        long acquiredAt = System.nanoTime();
        try {
            long waitMillis = elapsedMillis(waitStarted, acquiredAt);
            if (waitMillis >= SLOW_LOCK_WAIT_MILLIS) {
                log.info(
                    "LightRAG postgres-milvus-neo4j provider local read lock acquired slowly: waitMs={}",
                    waitMillis
                );
            }
            return supplier.get();
        } finally {
            readLock.unlock();
        }
    }

    private void withWriteLock(Runnable runnable) {
        withExclusiveWriteScope(() -> {
            runnable.run();
            return null;
        });
    }

    /**
     * Runs the supplier under the workspace-wide write exclusion in the order remote, local, scope.
     * A top-level write entry takes the external storage lock first, so first-time waiting on a
     * slow or contended {@link StorageLockManager} holds no local write lock.
     */
    private <T> T withExclusiveWriteScope(RuntimeSupplier<T> supplier) {
        return storageLockManager.withExclusiveLock(() -> withExclusiveProviderLock(() ->
            withExclusiveStorageLockScope(supplier)));
    }

    private <T> T withExclusiveProviderLock(RuntimeSupplier<T> supplier) {
        var writeLock = lock.writeLock();
        long waitStarted = System.nanoTime();
        try {
            writeLock.lockInterruptibly();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new StorageException(
                "Interrupted while waiting for the LightRAG postgres-milvus-neo4j provider write lock",
                interrupted
            );
        }
        long acquiredAt = System.nanoTime();
        try {
            return supplier.get();
        } finally {
            long heldMillis = elapsedMillis(acquiredAt, System.nanoTime());
            writeLock.unlock();
            log.info(
                "LightRAG provider local write lock released: waitMs={}, heldMs={}",
                elapsedMillis(waitStarted, acquiredAt),
                heldMillis
            );
        }
    }

    private <T> T withExclusiveStorageLockScope(RuntimeSupplier<T> supplier) {
        boolean previous = exclusiveStorageLockHeld.get();
        exclusiveStorageLockHeld.set(true);
        try {
            return supplier.get();
        } finally {
            if (previous) {
                exclusiveStorageLockHeld.set(true);
            } else {
                exclusiveStorageLockHeld.remove();
            }
        }
    }

    private record Components(
        SnapshotStore snapshotStore,
        PostgresRelationalStorageAdapter relationalAdapter,
        GraphStorageAdapter graphAdapter,
        VectorStorageAdapter vectorAdapter,
        ReentrantReadWriteLock lock,
        StorageLockManager storageLockManager
    ) {
        private Components {
            snapshotStore = Objects.requireNonNull(snapshotStore, "snapshotStore");
            relationalAdapter = Objects.requireNonNull(relationalAdapter, "relationalAdapter");
            graphAdapter = Objects.requireNonNull(graphAdapter, "graphAdapter");
            vectorAdapter = Objects.requireNonNull(vectorAdapter, "vectorAdapter");
            lock = Objects.requireNonNull(lock, "lock");
            storageLockManager = Objects.requireNonNull(storageLockManager, "storageLockManager");
        }
    }

    @FunctionalInterface
    private interface RuntimeSupplier<T> {
        T get();
    }

    private record GraphMutation(
        List<String> entitiesToDelete,
        List<GraphStore.EntityRecord> entitiesToUpdate,
        List<String> relationsToDelete,
        List<GraphStore.RelationRecord> relationsToUpdate
    ) {
        static GraphMutation empty() {
            return new GraphMutation(List.of(), List.of(), List.of(), List.of());
        }
    }

    private static String requireNonBlank(String value, String label) {
        var normalized = Objects.requireNonNull(value, label).strip();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
        return normalized;
    }

    private static long elapsedMillis(long startedNanos, long endedNanos) {
        return Math.max(0L, (endedNanos - startedNanos) / 1_000_000L);
    }
}
