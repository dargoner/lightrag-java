package io.github.lightrag.storage;

import io.github.lightrag.storage.memory.InMemoryChunkStore;
import io.github.lightrag.storage.memory.InMemoryDocumentGraphJournalStore;
import io.github.lightrag.storage.memory.InMemoryDocumentGraphSnapshotStore;
import io.github.lightrag.storage.memory.InMemoryDocumentStore;
import io.github.lightrag.storage.memory.InMemoryDocumentStatusStore;
import io.github.lightrag.storage.memory.InMemoryEmbeddingSpaceStore;
import io.github.lightrag.storage.memory.InMemoryGraphStore;
import io.github.lightrag.storage.memory.InMemoryLlmCacheStore;
import io.github.lightrag.storage.memory.InMemoryTaskStageStore;
import io.github.lightrag.storage.memory.InMemoryTaskDocumentStore;
import io.github.lightrag.storage.memory.InMemoryTaskStore;
import io.github.lightrag.storage.memory.InMemoryVectorStore;
import io.github.lightrag.storage.memory.InMemoryVersionedVectorStore;
import io.github.lightrag.temporal.DocumentValidityStore;
import io.github.lightrag.temporal.RelationAssertionStore;
import io.github.lightrag.temporal.RelationProjectionOutbox;
import io.github.lightrag.temporal.RelationProjectionStore;
import io.github.lightrag.temporal.SourceReplacementStore;
import io.github.lightrag.temporal.StoreBackedTemporalStateStore;
import io.github.lightrag.temporal.TemporalGraphView;
import io.github.lightrag.temporal.TemporalStateStore;
import io.github.lightrag.temporal.assertion.InMemoryRelationAssertionStore;
import io.github.lightrag.temporal.assertion.InMemorySourceReplacementStore;
import io.github.lightrag.temporal.document.InMemoryDocumentValidityStore;
import io.github.lightrag.temporal.projection.DefaultTemporalGraphView;
import io.github.lightrag.temporal.projection.InMemoryRelationProjectionOutbox;
import io.github.lightrag.temporal.projection.InMemoryRelationProjectionStore;

import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.concurrent.ConcurrentNavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

public final class InMemoryStorageProvider implements AtomicStorageProvider {
    private final ReadWriteLock lock;
    private final InMemoryDocumentStore documentStore;
    private final InMemoryChunkStore chunkStore;
    private final InMemoryGraphStore graphStore;
    private final InMemoryVectorStore vectorStore;
    private final InMemoryVersionedVectorStore versionedVectorStore;
    private final InMemoryDocumentStatusStore documentStatusStore;
    private final InMemoryTaskStore taskStore;
    private final InMemoryTaskStageStore taskStageStore;
    private final InMemoryTaskDocumentStore taskDocumentStore;
    private final InMemoryLlmCacheStore llmCacheStore;
    private final InMemoryEmbeddingSpaceStore embeddingSpaceStore;
    private final DocumentGraphSnapshotStore documentGraphSnapshotStore;
    private final DocumentGraphJournalStore documentGraphJournalStore;
    private final java.util.Set<String> trackedDocumentGraphIds;
    private final SnapshotStore snapshotStore;
    private final InMemoryRelationAssertionStore relationAssertionStore;
    private final InMemoryDocumentValidityStore documentValidityStore;
    private final InMemoryRelationProjectionStore relationProjectionStore;
    private final InMemoryRelationProjectionOutbox relationProjectionOutbox;
    private final InMemorySourceReplacementStore sourceReplacementStore;
    private final TemporalStateStore temporalStateStore;

    public InMemoryStorageProvider() {
        this(new InMemorySnapshotStore());
    }

    public InMemoryStorageProvider(SnapshotStore snapshotStore) {
        this.lock = new ReentrantReadWriteLock(true);
        this.documentStore = new InMemoryDocumentStore(lock);
        this.chunkStore = new InMemoryChunkStore(lock);
        this.graphStore = new InMemoryGraphStore(lock);
        this.vectorStore = new InMemoryVectorStore(lock);
        this.versionedVectorStore = new InMemoryVersionedVectorStore(vectorStore);
        this.documentStatusStore = new InMemoryDocumentStatusStore(lock);
        this.taskStore = new InMemoryTaskStore(lock);
        this.taskStageStore = new InMemoryTaskStageStore(lock);
        this.taskDocumentStore = new InMemoryTaskDocumentStore(lock);
        // The cache is content-addressed and outside the atomic snapshot, so it must not share the
        // provider lock: merge-time summary calls run on worker threads while writeAtomically holds
        // the exclusive lock, and sharing it deadlocks those workers against the committing thread.
        this.llmCacheStore = new InMemoryLlmCacheStore(new ReentrantReadWriteLock(true));
        this.embeddingSpaceStore = new InMemoryEmbeddingSpaceStore(lock);
        this.trackedDocumentGraphIds = new ConcurrentSkipListSet<>();
        this.documentGraphSnapshotStore = DocumentGraphStateSupport.trackedSnapshotStore(
            new InMemoryDocumentGraphSnapshotStore(lock),
            trackedDocumentGraphIds
        );
        this.documentGraphJournalStore = DocumentGraphStateSupport.trackedJournalStore(
            new InMemoryDocumentGraphJournalStore(lock),
            trackedDocumentGraphIds
        );
        this.snapshotStore = Objects.requireNonNull(snapshotStore, "snapshotStore");
        this.relationAssertionStore = new InMemoryRelationAssertionStore();
        this.documentValidityStore = new InMemoryDocumentValidityStore();
        this.relationProjectionStore = new InMemoryRelationProjectionStore();
        this.relationProjectionOutbox = new InMemoryRelationProjectionOutbox();
        this.sourceReplacementStore = new InMemorySourceReplacementStore();
        this.temporalStateStore = new StoreBackedTemporalStateStore(
            relationAssertionStore,
            relationAssertionStore,
            documentValidityStore,
            relationProjectionStore,
            relationProjectionOutbox
        );
    }

    public static InMemoryStorageProvider create() {
        return new InMemoryStorageProvider();
    }

    public static InMemoryStorageProvider create(SnapshotStore snapshotStore) {
        return new InMemoryStorageProvider(snapshotStore);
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
    public GraphStore graphStore() {
        return graphStore;
    }

    @Override
    public VectorStore vectorStore() {
        return vectorStore;
    }

    @Override
    public VersionedVectorStore versionedVectorStore() {
        return versionedVectorStore;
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
    public EmbeddingSpaceStore embeddingSpaceStore() {
        return embeddingSpaceStore;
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
        Objects.requireNonNull(workspaceId, "workspaceId");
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
    public RelationAssertionStore relationAssertionStore() {
        return relationAssertionStore;
    }

    @Override
    public DocumentValidityStore documentValidityStore() {
        return documentValidityStore;
    }

    @Override
    public RelationProjectionStore relationProjectionStore() {
        return relationProjectionStore;
    }

    @Override
    public RelationProjectionOutbox relationProjectionOutbox() {
        return relationProjectionOutbox;
    }

    @Override
    public SourceReplacementStore sourceReplacementStore() {
        return sourceReplacementStore;
    }

    @Override
    public TemporalStateStore temporalStateStore() {
        return temporalStateStore;
    }

    @Override
    public <T> T writeAtomically(AtomicOperation<T> operation) {
        var writeLock = lock.writeLock();
        writeLock.lock();
        var snapshot = snapshot();
        var markerSnapshot = embeddingSpaceStore.snapshot();
        var versionSnapshot = versionedVectorStore.snapshotVersions();
        try {
            return Objects.requireNonNull(operation, "operation").execute(new AtomicView(
                documentStore,
                chunkStore,
                documentGraphSnapshotStore,
                documentGraphJournalStore,
                graphStore,
                vectorStore,
                documentStatusStore,
                embeddingSpaceStore
            ));
        } catch (RuntimeException failure) {
            embeddingSpaceStore.restore(markerSnapshot);
            versionedVectorStore.restoreVersions(versionSnapshot);
            restore(snapshot, failure);
            throw failure;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public void restore(SnapshotStore.Snapshot snapshot) {
        var writeLock = lock.writeLock();
        writeLock.lock();
        try {
            restoreStores(Objects.requireNonNull(snapshot, "snapshot"));
        } finally {
            writeLock.unlock();
        }
    }

    private SnapshotStore.Snapshot snapshot() {
        var documentSnapshots = documentStore.snapshot();
        var documentStatuses = documentStatusStore.snapshot();
        var documentGraphState = DocumentGraphStateSupport.capture(
            documentGraphSnapshotStore,
            documentGraphJournalStore,
            trackedDocumentGraphIds,
            documentSnapshots,
            documentStatuses
        );
        return new SnapshotStore.Snapshot(
            documentSnapshots,
            chunkStore.snapshot(),
            graphStore.snapshotEntities(),
            graphStore.snapshotRelations(),
            vectorStore.snapshot(),
            documentStatuses,
            documentGraphState.documentSnapshots(),
            documentGraphState.chunkSnapshots(),
            documentGraphState.documentJournals(),
            documentGraphState.chunkJournals()
        );
    }

    private void restore(SnapshotStore.Snapshot snapshot, RuntimeException failure) {
        RuntimeException rollbackFailure = null;

        try {
            vectorStore.restore(snapshot.vectors());
        } catch (RuntimeException exception) {
            rollbackFailure = exception;
        }

        try {
            graphStore.restore(snapshot.entities(), snapshot.relations());
        } catch (RuntimeException exception) {
            if (rollbackFailure == null) {
                rollbackFailure = exception;
            } else {
                rollbackFailure.addSuppressed(exception);
            }
        }

        try {
            chunkStore.restore(snapshot.chunks());
        } catch (RuntimeException exception) {
            if (rollbackFailure == null) {
                rollbackFailure = exception;
            } else {
                rollbackFailure.addSuppressed(exception);
            }
        }

        try {
            documentStore.restore(snapshot.documents());
        } catch (RuntimeException exception) {
            if (rollbackFailure == null) {
                rollbackFailure = exception;
            } else {
                rollbackFailure.addSuppressed(exception);
            }
        }

        try {
            documentStatusStore.restore(snapshot.documentStatuses());
        } catch (RuntimeException exception) {
            if (rollbackFailure == null) {
                rollbackFailure = exception;
            } else {
                rollbackFailure.addSuppressed(exception);
            }
        }

        try {
            DocumentGraphStateSupport.restore(
                documentGraphSnapshotStore,
                documentGraphJournalStore,
                trackedDocumentGraphIds,
                snapshot
            );
        } catch (RuntimeException exception) {
            if (rollbackFailure == null) {
                rollbackFailure = exception;
            } else {
                rollbackFailure.addSuppressed(exception);
            }
        }

        if (rollbackFailure != null) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    private void restoreStores(SnapshotStore.Snapshot snapshot) {
        vectorStore.restore(snapshot.vectors());
        graphStore.restore(snapshot.entities(), snapshot.relations());
        chunkStore.restore(snapshot.chunks());
        documentStore.restore(snapshot.documents());
        documentStatusStore.restore(snapshot.documentStatuses());
        DocumentGraphStateSupport.restore(
            documentGraphSnapshotStore,
            documentGraphJournalStore,
            trackedDocumentGraphIds,
            snapshot
        );
    }

    private record AtomicView(
        DocumentStore documentStore,
        ChunkStore chunkStore,
        DocumentGraphSnapshotStore documentGraphSnapshotStore,
        DocumentGraphJournalStore documentGraphJournalStore,
        GraphStore graphStore,
        VectorStore vectorStore,
        DocumentStatusStore documentStatusStore,
        EmbeddingSpaceStore embeddingSpaceStore
    ) implements AtomicStorageView {
    }

    private static final class InMemorySnapshotStore implements SnapshotStore {
        private final ConcurrentNavigableMap<String, Snapshot> snapshots = new ConcurrentSkipListMap<>();

        @Override
        public void save(Path path, Snapshot snapshot) {
            snapshots.put(normalize(path), copySnapshot(snapshot));
        }

        @Override
        public Snapshot load(Path path) {
            var snapshot = snapshots.get(normalize(path));
            if (snapshot == null) {
                throw new NoSuchElementException("No snapshot stored for path: " + path);
            }
            return copySnapshot(snapshot);
        }

        @Override
        public List<Path> list() {
            return snapshots.keySet().stream()
                .sorted(Comparator.naturalOrder())
                .map(Path::of)
                .toList();
        }

        private static String normalize(Path path) {
            return Objects.requireNonNull(path, "path").normalize().toString();
        }

        private static Snapshot copySnapshot(Snapshot snapshot) {
            var source = Objects.requireNonNull(snapshot, "snapshot");
            return new Snapshot(
                source.documents(),
                source.chunks(),
                source.entities(),
                source.relations(),
                Map.copyOf(source.vectors()),
                source.documentStatuses(),
                source.documentGraphSnapshots(),
                source.chunkGraphSnapshots(),
                source.documentGraphJournals(),
                source.chunkGraphJournals()
            );
        }
    }
}
