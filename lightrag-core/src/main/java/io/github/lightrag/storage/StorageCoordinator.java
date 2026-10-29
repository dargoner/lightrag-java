package io.github.lightrag.storage;

import io.github.lightrag.temporal.DocumentValidityStore;
import io.github.lightrag.temporal.RelationAssertionStore;
import io.github.lightrag.temporal.RelationProjectionOutbox;
import io.github.lightrag.temporal.RelationProjectionStore;
import io.github.lightrag.temporal.SourceReplacementStore;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.StoreBackedTemporalStateStore;
import io.github.lightrag.temporal.TemporalGraphView;
import io.github.lightrag.temporal.TemporalStateStore;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.assertion.AssertionLinkStore;
import io.github.lightrag.temporal.projection.DefaultTemporalGraphView;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StorageCoordinator implements AtomicStorageProvider, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(StorageCoordinator.class);
    private static final Comparator<VectorStore.VectorMatch> VECTOR_MATCH_ORDER =
        Comparator.comparingDouble(VectorStore.VectorMatch::score).reversed().thenComparing(VectorStore.VectorMatch::id);

    private final RelationalStorageAdapter relationalAdapter;
    private final GraphStorageAdapter graphAdapter;
    private final VectorStorageAdapter vectorAdapter;

    public StorageCoordinator(
        RelationalStorageAdapter relationalAdapter,
        GraphStorageAdapter graphAdapter,
        VectorStorageAdapter vectorAdapter
    ) {
        this.relationalAdapter = Objects.requireNonNull(relationalAdapter, "relationalAdapter");
        this.graphAdapter = Objects.requireNonNull(graphAdapter, "graphAdapter");
        this.vectorAdapter = Objects.requireNonNull(vectorAdapter, "vectorAdapter");
    }

    @Override
    public DocumentStore documentStore() {
        return relationalAdapter.documentStore();
    }

    @Override
    public ChunkStore chunkStore() {
        return relationalAdapter.chunkStore();
    }

    @Override
    public GraphStore graphStore() {
        return graphAdapter.graphStore();
    }

    @Override
    public VectorStore vectorStore() {
        return vectorAdapter.vectorStore();
    }

    @Override
    public DocumentStatusStore documentStatusStore() {
        return relationalAdapter.documentStatusStore();
    }

    @Override
    public TaskStore taskStore() {
        return relationalAdapter.taskStore();
    }

    @Override
    public TaskStageStore taskStageStore() {
        return relationalAdapter.taskStageStore();
    }

    @Override
    public TaskDocumentStore taskDocumentStore() {
        return relationalAdapter.taskDocumentStore();
    }

    @Override
    public LlmCacheStore llmCacheStore() {
        return relationalAdapter.llmCacheStore();
    }

    @Override
    public SnapshotStore snapshotStore() {
        return relationalAdapter.snapshotStore();
    }

    @Override
    public DocumentGraphSnapshotStore documentGraphSnapshotStore() {
        return relationalAdapter.documentGraphSnapshotStore();
    }

    @Override
    public DocumentGraphJournalStore documentGraphJournalStore() {
        return relationalAdapter.documentGraphJournalStore();
    }

    @Override
    public TemporalGraphView temporalGraphView(String workspaceId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        var projectionStore = projectionStore("temporalGraphView");
        var assertionStore = relationalAdapter.relationAssertionStore()
            .orElseThrow(() -> unsupported("temporalGraphView"));
        var validityStore = relationalAdapter.documentValidityStore().orElse(null);
        return new DefaultTemporalGraphView(
            projectionStore,
            assertionStore,
            validityStore,
            java.time.Instant::now,
            null,
            relationalAdapter.relationProjectionOutbox().orElse(null)
        );
    }

    @Override
    public RelationAssertionStore relationAssertionStore() {
        return relationalAdapter.relationAssertionStore()
            .orElseThrow(() -> unsupported("relationAssertionStore"));
    }

    @Override
    public DocumentValidityStore documentValidityStore() {
        return relationalAdapter.documentValidityStore()
            .orElseThrow(() -> unsupported("documentValidityStore"));
    }

    @Override
    public RelationProjectionOutbox relationProjectionOutbox() {
        return relationalAdapter.relationProjectionOutbox()
            .orElseThrow(() -> unsupported("relationProjectionOutbox"));
    }

    @Override
    public RelationProjectionStore relationProjectionStore() {
        return projectionStore("relationProjectionStore");
    }

    @Override
    public SourceReplacementStore sourceReplacementStore() {
        return relationalAdapter.sourceReplacementStore()
            .orElseThrow(() -> unsupported("sourceReplacementStore"));
    }

    @Override
    public TemporalStateStore temporalStateStore() {
        var assertions = relationAssertionStore();
        if (!(assertions instanceof AssertionLinkStore links)) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
                "assertion store does not expose supersede links for snapshot capture"
            );
        }
        return new StoreBackedTemporalStateStore(
            assertions,
            links,
            documentValidityStore(),
            projectionStore("temporalStateStore"),
            relationProjectionOutbox()
        );
    }

    /**
     * Graph projections win when the graph backend can fence them; otherwise the relational table
     * remains the reference store. A graph-only backend that supports neither is not silently
     * downgraded to an untimed graph.
     */
    private RelationProjectionStore projectionStore(String operation) {
        return graphAdapter.relationProjectionStore()
            .or(() -> relationalAdapter.relationProjectionStore())
            .orElseThrow(() -> unsupported(operation));
    }

    private static TemporalValidationException unsupported(String store) {
        return new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
            store + " is not supported by the relational adapter"
        );
    }

    @Override
    public <T> T writeAtomically(AtomicOperation<T> operation) {
        Objects.requireNonNull(operation, "operation");
        long started = System.nanoTime();
        var preImage = new PreImageAccumulator(graphAdapter, vectorAdapter);
        var applied = new AppliedFlags();
        try {
            T result = relationalAdapter.writeInTransaction(storage -> {
                long operationStarted = System.nanoTime();
                var stagedGraphStore = new StagedGraphStore(
                    graphAdapter.graphStore(),
                    storage.transactionalGraphStore().orElse(null)
                );
                var stagedVectorStore = new StagedVectorStore(
                    vectorAdapter.vectorStore(),
                    storage.transactionalVectorStore().orElse(null)
                );
                var operationResult = operation.execute(new AtomicView(
                    storage.documentStore(),
                    storage.chunkStore(),
                    storage.documentGraphSnapshotStore(),
                    storage.documentGraphJournalStore(),
                    stagedGraphStore,
                    stagedVectorStore,
                    storage.documentStatusStore()
                ));
                long operationFinished = System.nanoTime();
                var graphWrites = stagedGraphStore.toWrites();
                var vectorWrites = stagedVectorStore.toWrites();
                long captureStarted = System.nanoTime();
                preImage.captureOnce(graphWrites, vectorWrites);
                long capturedAt = System.nanoTime();
                if (!graphWrites.isEmpty()) {
                    applied.graph = true;
                    graphAdapter.apply(graphWrites);
                }
                long graphAppliedAt = System.nanoTime();
                if (!vectorWrites.isEmpty()) {
                    applied.vector = true;
                    vectorAdapter.apply(vectorWrites);
                }
                long vectorAppliedAt = System.nanoTime();
                log.info(
                    "LightRAG storage writeAtomically inner completed: graphEntities={}, graphRelations={}, vectorNamespaces={}, operationMs={}, preImageMs={}, graphApplyMs={}, vectorApplyMs={}",
                    graphWrites.entities().size(),
                    graphWrites.relations().size(),
                    vectorWrites.upserts().size(),
                    elapsedMillis(operationStarted, operationFinished),
                    elapsedMillis(captureStarted, capturedAt),
                    elapsedMillis(capturedAt, graphAppliedAt),
                    elapsedMillis(graphAppliedAt, vectorAppliedAt)
                );
                return operationResult;
            });
            log.info(
                "LightRAG storage writeAtomically completed: preImageMode={}, graphPreImageIds={}, vectorPreImageIds={}, totalMs={}",
                preImage.mode(),
                preImage.graphIdCount(),
                preImage.vectorIdCount(),
                elapsedMillis(started, System.nanoTime())
            );
            return result;
        } catch (RuntimeException | Error failure) {
            preImage.compensate(applied, failure);
            throw failure;
        }
    }

    @Override
    public void restore(SnapshotStore.Snapshot snapshot) {
        var source = Objects.requireNonNull(snapshot, "snapshot");
        long started = System.nanoTime();
        var relationalSnapshot = relationalAdapter.captureSnapshot();
        long relationalSnapshotAt = System.nanoTime();
        var graphSnapshot = graphAdapter.captureSnapshot();
        long graphSnapshotAt = System.nanoTime();
        var vectorSnapshot = vectorAdapter.captureSnapshot();
        long vectorSnapshotAt = System.nanoTime();
        try {
            relationalAdapter.restore(relationalAdapter.toRelationalRestoreSnapshot(source));
            long relationalRestoreAt = System.nanoTime();
            graphAdapter.restore(new GraphStorageAdapter.GraphSnapshot(source.entities(), source.relations()));
            long graphRestoreAt = System.nanoTime();
            vectorAdapter.restore(new VectorStorageAdapter.VectorSnapshot(source.vectors()));
            long vectorRestoreAt = System.nanoTime();
            log.info(
                "LightRAG storage restore completed: documents={}, chunks={}, entities={}, relations={}, vectorNamespaces={}, relationalSnapshotMs={}, graphSnapshotMs={}, vectorSnapshotMs={}, relationalRestoreMs={}, graphRestoreMs={}, vectorRestoreMs={}, totalMs={}",
                source.documents().size(),
                source.chunks().size(),
                source.entities().size(),
                source.relations().size(),
                source.vectors().size(),
                elapsedMillis(started, relationalSnapshotAt),
                elapsedMillis(relationalSnapshotAt, graphSnapshotAt),
                elapsedMillis(graphSnapshotAt, vectorSnapshotAt),
                elapsedMillis(vectorSnapshotAt, relationalRestoreAt),
                elapsedMillis(relationalRestoreAt, graphRestoreAt),
                elapsedMillis(graphRestoreAt, vectorRestoreAt),
                elapsedMillis(started, vectorRestoreAt)
            );
        } catch (RuntimeException | Error failure) {
            rollback(relationalSnapshot, graphSnapshot, vectorSnapshot, failure);
            throw failure;
        }
    }

    @Override
    public void close() {
        RuntimeException failure = null;
        try {
            graphAdapter.close();
        } catch (RuntimeException exception) {
            failure = exception;
        } catch (Exception exception) {
            failure = new IllegalStateException("Failed to close graphAdapter", exception);
        }
        try {
            vectorAdapter.close();
        } catch (RuntimeException exception) {
            if (failure == null) {
                failure = exception;
            } else {
                failure.addSuppressed(exception);
            }
        } catch (Exception exception) {
            var wrapped = new IllegalStateException("Failed to close vectorAdapter", exception);
            if (failure == null) {
                failure = wrapped;
            } else {
                failure.addSuppressed(wrapped);
            }
        }
        try {
            relationalAdapter.close();
        } catch (RuntimeException exception) {
            if (failure == null) {
                failure = exception;
            } else {
                failure.addSuppressed(exception);
            }
        } catch (Exception exception) {
            var wrapped = new IllegalStateException("Failed to close relationalAdapter", exception);
            if (failure == null) {
                failure = wrapped;
            } else {
                failure.addSuppressed(wrapped);
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private record AtomicView(
        DocumentStore documentStore,
        ChunkStore chunkStore,
        DocumentGraphSnapshotStore documentGraphSnapshotStore,
        DocumentGraphJournalStore documentGraphJournalStore,
        GraphStore graphStore,
        VectorStore vectorStore,
        DocumentStatusStore documentStatusStore
    ) implements AtomicStorageView {
    }

    private enum PreImageMode {
        UNDETERMINED,
        SCOPED,
        FALLBACK
    }

    private static final class AppliedFlags {
        private boolean graph;
        private boolean vector;
    }

    /**
     * Per-call pre-image state for {@link #writeAtomically}: capability (scoped vs snapshot fallback) is frozen at
     * the first capture, scoped captures keep only yet-uncaptured ids across PostgreSQL retries, and each capture
     * result is appended as an independent payload replayed in order during compensation.
     */
    private static final class PreImageAccumulator {
        private final GraphStorageAdapter graphAdapter;
        private final VectorStorageAdapter vectorAdapter;

        private PreImageMode graphMode = PreImageMode.UNDETERMINED;
        private final List<GraphStorageAdapter.PreImage> graphPayloads = new ArrayList<>();
        private final Set<String> capturedEntityIds = new LinkedHashSet<>();
        private final Set<String> capturedRelationIds = new LinkedHashSet<>();
        private GraphStorageAdapter.GraphSnapshot graphFallbackSnapshot;

        private PreImageMode vectorMode = PreImageMode.UNDETERMINED;
        private final List<VectorStorageAdapter.PreImage> vectorPayloads = new ArrayList<>();
        private final Map<String, Set<String>> capturedVectorIdsByNamespace = new LinkedHashMap<>();
        private VectorStorageAdapter.VectorSnapshot vectorFallbackSnapshot;

        private PreImageAccumulator(GraphStorageAdapter graphAdapter, VectorStorageAdapter vectorAdapter) {
            this.graphAdapter = Objects.requireNonNull(graphAdapter, "graphAdapter");
            this.vectorAdapter = Objects.requireNonNull(vectorAdapter, "vectorAdapter");
        }

        private void captureOnce(
            GraphStorageAdapter.StagedGraphWrites graphWrites,
            VectorStorageAdapter.StagedVectorWrites vectorWrites
        ) {
            captureGraph(graphWrites);
            captureVector(vectorWrites);
        }

        private void compensate(AppliedFlags applied, Throwable failure) {
            if (applied.graph) {
                try {
                    restoreGraph();
                } catch (RuntimeException | Error restoreFailure) {
                    addSuppressedIfDistinct(failure, restoreFailure);
                }
            }
            if (applied.vector) {
                try {
                    restoreVector();
                } catch (RuntimeException | Error restoreFailure) {
                    addSuppressedIfDistinct(failure, restoreFailure);
                }
            }
        }

        private String mode() {
            return "graph=" + graphMode.name().toLowerCase(java.util.Locale.ROOT)
                + ",vector=" + vectorMode.name().toLowerCase(java.util.Locale.ROOT);
        }

        private int graphIdCount() {
            return capturedEntityIds.size() + capturedRelationIds.size();
        }

        private int vectorIdCount() {
            return capturedVectorIdsByNamespace.values().stream().mapToInt(Set::size).sum();
        }

        private void captureGraph(GraphStorageAdapter.StagedGraphWrites writes) {
            if (writes.isEmpty() || graphMode == PreImageMode.FALLBACK) {
                return;
            }
            var newEntityIds = notYetCaptured(
                capturedEntityIds,
                writes.entities().stream().map(GraphStore.EntityRecord::id).toList()
            );
            var newRelationIds = notYetCaptured(
                capturedRelationIds,
                writes.relations().stream().map(GraphStore.RelationRecord::id).toList()
            );
            if (newEntityIds.isEmpty() && newRelationIds.isEmpty()) {
                return;
            }
            var payload = graphAdapter.capturePreImage(newEntityIds, newRelationIds);
            capturedEntityIds.addAll(newEntityIds);
            capturedRelationIds.addAll(newRelationIds);
            switch (graphMode) {
                case UNDETERMINED -> {
                    if (payload.isPresent()) {
                        graphMode = PreImageMode.SCOPED;
                        graphPayloads.add(payload.get());
                    } else {
                        graphMode = PreImageMode.FALLBACK;
                        graphFallbackSnapshot = graphAdapter.captureSnapshot();
                    }
                }
                case SCOPED -> {
                    if (payload.isEmpty()) {
                        throw new IllegalStateException(
                            "scoped pre-image capability was lost for " + graphAdapter.getClass().getName()
                        );
                    }
                    graphPayloads.add(payload.get());
                }
                case FALLBACK -> {
                }
            }
        }

        private void captureVector(VectorStorageAdapter.StagedVectorWrites writes) {
            if (writes.isEmpty() || vectorMode == PreImageMode.FALLBACK) {
                return;
            }
            var newIdsByNamespace = new LinkedHashMap<String, List<String>>();
            for (var entry : writes.upserts().entrySet()) {
                var capturedIds = capturedVectorIdsByNamespace.computeIfAbsent(
                    entry.getKey(),
                    ignored -> new LinkedHashSet<>()
                );
                var newIds = notYetCaptured(
                    capturedIds,
                    entry.getValue().stream().map(VectorStorageAdapter.VectorWrite::id).toList()
                );
                if (!newIds.isEmpty()) {
                    newIdsByNamespace.put(entry.getKey(), newIds);
                }
            }
            if (newIdsByNamespace.isEmpty()) {
                return;
            }
            var payload = vectorAdapter.capturePreImage(newIdsByNamespace);
            newIdsByNamespace.forEach((namespace, ids) -> capturedVectorIdsByNamespace.get(namespace).addAll(ids));
            switch (vectorMode) {
                case UNDETERMINED -> {
                    if (payload.isPresent()) {
                        vectorMode = PreImageMode.SCOPED;
                        vectorPayloads.add(payload.get());
                    } else {
                        vectorMode = PreImageMode.FALLBACK;
                        vectorFallbackSnapshot = vectorAdapter.captureSnapshot();
                    }
                }
                case SCOPED -> {
                    if (payload.isEmpty()) {
                        throw new IllegalStateException(
                            "scoped pre-image capability was lost for " + vectorAdapter.getClass().getName()
                        );
                    }
                    vectorPayloads.add(payload.get());
                }
                case FALLBACK -> {
                }
            }
        }

        private void restoreGraph() {
            switch (graphMode) {
                case SCOPED -> {
                    for (var payload : graphPayloads) {
                        graphAdapter.restorePreImage(payload);
                    }
                }
                case FALLBACK -> graphAdapter.restore(graphFallbackSnapshot);
                case UNDETERMINED -> {
                }
            }
        }

        private void restoreVector() {
            switch (vectorMode) {
                case SCOPED -> {
                    for (var payload : vectorPayloads) {
                        vectorAdapter.restorePreImage(payload);
                    }
                }
                case FALLBACK -> vectorAdapter.restore(vectorFallbackSnapshot);
                case UNDETERMINED -> {
                }
            }
        }

        private static List<String> notYetCaptured(Set<String> capturedIds, List<String> ids) {
            var newIds = new ArrayList<String>(ids.size());
            for (var id : ids) {
                if (!capturedIds.contains(id)) {
                    newIds.add(id);
                }
            }
            return List.copyOf(newIds);
        }
    }

    private void rollback(
        SnapshotStore.Snapshot relationalSnapshot,
        GraphStorageAdapter.GraphSnapshot graphSnapshot,
        VectorStorageAdapter.VectorSnapshot vectorSnapshot,
        Throwable failure
    ) {
        try {
            relationalAdapter.restore(relationalSnapshot);
        } catch (RuntimeException | Error restoreFailure) {
            addSuppressedIfDistinct(failure, restoreFailure);
        }
        try {
            graphAdapter.restore(graphSnapshot);
        } catch (RuntimeException | Error restoreFailure) {
            addSuppressedIfDistinct(failure, restoreFailure);
        }
        try {
            vectorAdapter.restore(vectorSnapshot);
        } catch (RuntimeException | Error restoreFailure) {
            addSuppressedIfDistinct(failure, restoreFailure);
        }
    }

    private static void addSuppressedIfDistinct(Throwable target, Throwable suppressed) {
        if (target != suppressed) {
            target.addSuppressed(suppressed);
        }
    }

    private static long elapsedMillis(long startedNanos, long endedNanos) {
        return Math.max(0L, (endedNanos - startedNanos) / 1_000_000L);
    }

    private static final class StagedGraphStore implements GraphStore {
        private final GraphStore delegate;
        private final GraphStore transactionalBase;
        private final Map<String, EntityRecord> stagedEntities = new LinkedHashMap<>();
        private final Map<String, RelationRecord> stagedRelations = new LinkedHashMap<>();

        private StagedGraphStore(GraphStore delegate, GraphStore transactionalBase) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
            this.transactionalBase = transactionalBase;
        }

        @Override
        public void saveEntity(EntityRecord entity) {
            var record = Objects.requireNonNull(entity, "entity");
            if (transactionalBase != null) {
                transactionalBase.saveEntity(record);
            }
            stageEntity(record);
        }

        @Override
        public void saveRelation(RelationRecord relation) {
            var record = Objects.requireNonNull(relation, "relation");
            if (transactionalBase != null) {
                transactionalBase.saveRelation(record);
            }
            stageRelation(record);
        }

        @Override
        public void saveEntities(List<EntityRecord> entities) {
            var records = List.copyOf(Objects.requireNonNull(entities, "entities"));
            if (records.isEmpty()) {
                return;
            }
            if (transactionalBase != null) {
                transactionalBase.saveEntities(records);
            }
            for (var record : records) {
                stageEntity(record);
            }
        }

        @Override
        public void saveRelations(List<RelationRecord> relations) {
            var records = List.copyOf(Objects.requireNonNull(relations, "relations"));
            if (records.isEmpty()) {
                return;
            }
            if (transactionalBase != null) {
                transactionalBase.saveRelations(records);
            }
            for (var record : records) {
                stageRelation(record);
            }
        }

        @Override
        public Optional<EntityRecord> loadEntity(String entityId) {
            var id = Objects.requireNonNull(entityId, "entityId");
            if (stagedEntities.containsKey(id)) {
                return Optional.ofNullable(stagedEntities.get(id));
            }
            return baseStore().loadEntity(id);
        }

        @Override
        public Optional<RelationRecord> loadRelation(String relationId) {
            var id = Objects.requireNonNull(relationId, "relationId");
            if (stagedRelations.containsKey(id)) {
                return Optional.ofNullable(stagedRelations.get(id));
            }
            return baseStore().loadRelation(id);
        }

        @Override
        public List<EntityRecord> loadEntities(List<String> entityIds) {
            var ids = List.copyOf(Objects.requireNonNull(entityIds, "entityIds"));
            if (ids.isEmpty()) {
                return List.of();
            }
            var baseIds = new ArrayList<String>();
            for (var id : ids) {
                if (!stagedEntities.containsKey(id)) {
                    baseIds.add(id);
                }
            }
            var baseIterator = baseIds.isEmpty()
                ? List.<EntityRecord>of().iterator()
                : baseStore().loadEntities(baseIds).iterator();
            var loaded = new ArrayList<EntityRecord>(ids.size());
            for (var id : ids) {
                var staged = stagedEntities.get(id);
                if (staged != null) {
                    loaded.add(staged);
                    continue;
                }
                if (baseIterator.hasNext()) {
                    loaded.add(baseIterator.next());
                }
            }
            return List.copyOf(loaded);
        }

        @Override
        public List<RelationRecord> loadRelations(List<String> relationIds) {
            var ids = List.copyOf(Objects.requireNonNull(relationIds, "relationIds"));
            if (ids.isEmpty()) {
                return List.of();
            }
            var baseIds = new ArrayList<String>();
            for (var id : ids) {
                if (!stagedRelations.containsKey(id)) {
                    baseIds.add(id);
                }
            }
            var baseIterator = baseIds.isEmpty()
                ? List.<RelationRecord>of().iterator()
                : baseStore().loadRelations(baseIds).iterator();
            var loaded = new ArrayList<RelationRecord>(ids.size());
            for (var id : ids) {
                var staged = stagedRelations.get(id);
                if (staged != null) {
                    loaded.add(staged);
                    continue;
                }
                if (baseIterator.hasNext()) {
                    loaded.add(baseIterator.next());
                }
            }
            return List.copyOf(loaded);
        }

        @Override
        public List<EntityRecord> allEntities() {
            var merged = new LinkedHashMap<String, EntityRecord>();
            for (var entity : baseStore().allEntities()) {
                merged.put(entity.id(), entity);
            }
            merged.putAll(stagedEntities);
            return List.copyOf(merged.values());
        }

        @Override
        public List<RelationRecord> allRelations() {
            var merged = new LinkedHashMap<String, RelationRecord>();
            for (var relation : baseStore().allRelations()) {
                merged.put(relation.id(), relation);
            }
            merged.putAll(stagedRelations);
            return List.copyOf(merged.values());
        }

        @Override
        public List<RelationRecord> findRelations(String entityId) {
            var id = Objects.requireNonNull(entityId, "entityId");
            return allRelations().stream()
                .filter(relation -> relation.srcId().equals(id) || relation.tgtId().equals(id))
                .toList();
        }

        @Override
        public Map<String, List<RelationRecord>> findRelations(List<String> entityIds) {
            var ids = List.copyOf(Objects.requireNonNull(entityIds, "entityIds"));
            if (ids.isEmpty()) {
                return java.util.Collections.emptyMap();
            }
            var relationsByEntityId = new LinkedHashMap<String, List<RelationRecord>>();
            for (var entityId : ids) {
                relationsByEntityId.put(entityId, new ArrayList<>());
            }
            for (var relation : allRelations()) {
                var sourceRelations = relationsByEntityId.get(relation.srcId());
                if (sourceRelations != null) {
                    sourceRelations.add(relation);
                }
                if (!relation.srcId().equals(relation.tgtId())) {
                    var targetRelations = relationsByEntityId.get(relation.tgtId());
                    if (targetRelations != null) {
                        targetRelations.add(relation);
                    }
                }
            }
            var immutable = new LinkedHashMap<String, List<RelationRecord>>();
            relationsByEntityId.forEach((entityId, relations) -> immutable.put(entityId, List.copyOf(relations)));
            return java.util.Collections.unmodifiableMap(immutable);
        }

        private GraphStorageAdapter.StagedGraphWrites toWrites() {
            if (stagedEntities.isEmpty() && stagedRelations.isEmpty()) {
                return GraphStorageAdapter.StagedGraphWrites.empty();
            }
            return new GraphStorageAdapter.StagedGraphWrites(
                new ArrayList<>(stagedEntities.values()),
                new ArrayList<>(stagedRelations.values())
            );
        }

        private GraphStore baseStore() {
            return transactionalBase != null ? transactionalBase : delegate;
        }

        private void stageEntity(EntityRecord record) {
            stagedEntities.remove(record.id());
            stagedEntities.put(record.id(), record);
        }

        private void stageRelation(RelationRecord record) {
            stagedRelations.remove(record.id());
            stagedRelations.put(record.id(), record);
        }
    }

    private static final class StagedVectorStore implements HybridVectorStore {
        private final VectorStore delegate;
        private final HybridVectorStore hybridDelegate;
        private final VectorStore transactionalBase;
        private final Map<String, Map<String, VectorStorageAdapter.VectorWrite>> stagedNamespaces = new LinkedHashMap<>();

        private StagedVectorStore(VectorStore delegate, VectorStore transactionalBase) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
            this.hybridDelegate = delegate instanceof HybridVectorStore hybrid ? hybrid : null;
            this.transactionalBase = transactionalBase;
        }

        @Override
        public void saveAll(String namespace, List<VectorRecord> vectors) {
            var ns = Objects.requireNonNull(namespace, "namespace");
            Objects.requireNonNull(vectors, "vectors");
            if (transactionalBase != null && !vectors.isEmpty()) {
                transactionalBase.saveAll(ns, vectors);
            }
            var namespaceRecords = ensureNamespaceRecords(ns);
            for (var vector : vectors) {
                var record = Objects.requireNonNull(vector, "vector");
                var existing = namespaceRecords.get(record.id());
                if (existing != null && existing.hasMetadata()) {
                    namespaceRecords.put(
                        record.id(),
                        new VectorStorageAdapter.VectorWrite(
                            record.id(),
                            record.vector(),
                            existing.searchableText(),
                            existing.keywords()
                        )
                    );
                    continue;
                }
                namespaceRecords.put(record.id(), VectorStorageAdapter.VectorWrite.of(record));
            }
        }

        @Override
        public List<VectorMatch> search(String namespace, List<Double> queryVector, int topK) {
            return search(
                namespace,
                new SearchRequest(queryVector, "", List.of(), SearchMode.SEMANTIC, topK)
            );
        }

        @Override
        public void saveAllEnriched(String namespace, List<EnrichedVectorRecord> records) {
            var ns = Objects.requireNonNull(namespace, "namespace");
            Objects.requireNonNull(records, "records");
            if (transactionalBase instanceof HybridVectorStore hybridBase && !records.isEmpty()) {
                hybridBase.saveAllEnriched(ns, records);
            } else if (transactionalBase != null && !records.isEmpty()) {
                transactionalBase.saveAll(
                    ns,
                    records.stream().map(EnrichedVectorRecord::toVectorRecord).toList()
                );
            }
            var namespaceRecords = ensureNamespaceRecords(ns);
            for (var record : records) {
                var normalized = Objects.requireNonNull(record, "record");
                namespaceRecords.put(normalized.id(), VectorStorageAdapter.VectorWrite.of(normalized));
            }
        }

        @Override
        public List<VectorMatch> search(String namespace, SearchRequest request) {
            var ns = Objects.requireNonNull(namespace, "namespace");
            var searchRequest = Objects.requireNonNull(request, "request");
            if (!stagedNamespaces.containsKey(ns)) {
                return baseSearch(ns, searchRequest);
            }
            var merged = new LinkedHashMap<String, VectorMatch>();
            for (var match : baseSearch(ns, searchRequest)) {
                merged.put(match.id(), match);
            }
            for (var write : stagedNamespaces.get(ns).values()) {
                merged.put(write.id(), new VectorMatch(write.id(), score(write, searchRequest)));
            }
            return topMatches(merged.values(), searchRequest.topK());
        }

        @Override
        public List<VectorRecord> list(String namespace) {
            var ns = Objects.requireNonNull(namespace, "namespace");
            if (!stagedNamespaces.containsKey(ns)) {
                return baseVectorStore().list(ns);
            }
            return mergedWrites(ns).values().stream()
                .map(VectorStorageAdapter.VectorWrite::toVectorRecord)
                .toList();
        }

        private VectorStorageAdapter.StagedVectorWrites toWrites() {
            if (stagedNamespaces.isEmpty()) {
                return VectorStorageAdapter.StagedVectorWrites.empty();
            }
            var upserts = new LinkedHashMap<String, List<VectorStorageAdapter.VectorWrite>>();
            for (var entry : stagedNamespaces.entrySet()) {
                upserts.put(entry.getKey(), List.copyOf(entry.getValue().values()));
            }
            return new VectorStorageAdapter.StagedVectorWrites(upserts);
        }

        private Map<String, VectorStorageAdapter.VectorWrite> ensureNamespaceRecords(String namespace) {
            return stagedNamespaces.computeIfAbsent(namespace, key -> {
                return new LinkedHashMap<>();
            });
        }

        private Map<String, VectorStorageAdapter.VectorWrite> mergedWrites(String namespace) {
            var merged = new LinkedHashMap<String, VectorStorageAdapter.VectorWrite>();
            for (var record : baseVectorStore().list(namespace)) {
                merged.put(record.id(), VectorStorageAdapter.VectorWrite.of(record));
            }
            merged.putAll(stagedNamespaces.getOrDefault(namespace, Map.of()));
            return merged;
        }

        private List<VectorMatch> baseSearch(String namespace, SearchRequest request) {
            var baseStore = baseVectorStore();
            if (request.mode() == SearchMode.SEMANTIC) {
                return baseStore.search(namespace, request.queryVector(), request.topK());
            }
            var hybridBase = baseStore instanceof HybridVectorStore hybrid ? hybrid : hybridDelegate;
            if (hybridBase == null) {
                throw new UnsupportedOperationException("Hybrid vector search requires a HybridVectorStore delegate");
            }
            return hybridBase.search(namespace, request);
        }

        private static double score(VectorStorageAdapter.VectorWrite write, SearchRequest request) {
            return switch (request.mode()) {
                case SEMANTIC -> dotProduct(request.queryVector(), write.vector());
                case KEYWORD -> keywordScore(write, request);
                case HYBRID -> dotProduct(request.queryVector(), write.vector()) + keywordScore(write, request);
            };
        }

        private static double keywordScore(VectorStorageAdapter.VectorWrite write, SearchRequest request) {
            var searchableText = write.searchableText().toLowerCase(java.util.Locale.ROOT);
            var loweredKeywords = write.keywords().stream()
                .map(keyword -> keyword.toLowerCase(java.util.Locale.ROOT))
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
            var tokens = new LinkedHashMap<String, Boolean>();
            for (var token : tokenize(request.queryText())) {
                tokens.put(token, Boolean.TRUE);
            }
            for (var keyword : request.keywords()) {
                var normalized = Objects.requireNonNull(keyword, "keyword").toLowerCase(java.util.Locale.ROOT);
                if (!normalized.isBlank()) {
                    tokens.put(normalized, Boolean.TRUE);
                }
            }
            double score = 0.0d;
            for (var token : tokens.keySet()) {
                if (searchableText.contains(token)) {
                    score += 1.0d;
                }
                if (loweredKeywords.contains(token)) {
                    score += 1.0d;
                }
            }
            return score;
        }

        private static List<String> tokenize(String value) {
            if (value == null || value.isBlank()) {
                return List.of();
            }
            return java.util.Arrays.stream(value.toLowerCase(java.util.Locale.ROOT).split("[^\\p{L}\\p{N}]+"))
                .filter(token -> !token.isBlank())
                .toList();
        }

        private static double dotProduct(List<Double> left, List<Double> right) {
            if (left.size() != right.size()) {
                throw new IllegalArgumentException("vector dimensions must match");
            }
            double score = 0.0d;
            for (int index = 0; index < left.size(); index++) {
                score += left.get(index) * right.get(index);
            }
            return score;
        }

        private static List<VectorMatch> topMatches(java.util.Collection<VectorMatch> matches, int topK) {
            var ascending = Comparator.comparingDouble(VectorMatch::score).thenComparing(VectorMatch::id);
            var heap = new PriorityQueue<VectorMatch>(ascending);
            for (var match : matches) {
                if (heap.size() < topK) {
                    heap.add(match);
                    continue;
                }
                if (ascending.compare(match, heap.peek()) > 0) {
                    heap.poll();
                    heap.add(match);
                }
            }
            return heap.stream()
                .sorted(VECTOR_MATCH_ORDER)
                .toList();
        }

        private VectorStore baseVectorStore() {
            return transactionalBase != null ? transactionalBase : delegate;
        }
    }
}
