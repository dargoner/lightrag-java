package io.github.lightrag.query;

import io.github.lightrag.api.QueryMode;
import io.github.lightrag.api.QueryRequest;
import io.github.lightrag.model.EmbeddingModel;
import io.github.lightrag.model.HeuristicTokenCounter;
import io.github.lightrag.storage.ChunkStore;
import io.github.lightrag.storage.DocumentStore;
import io.github.lightrag.storage.DocumentStatusStore;
import io.github.lightrag.storage.GraphStore;
import io.github.lightrag.storage.InMemoryStorageProvider;
import io.github.lightrag.storage.OneShotRetrievalStore;
import io.github.lightrag.storage.SnapshotStore;
import io.github.lightrag.storage.StorageProvider;
import io.github.lightrag.storage.TaskStageStore;
import io.github.lightrag.storage.TaskStore;
import io.github.lightrag.storage.VectorStore;
import io.github.lightrag.temporal.Direction;
import io.github.lightrag.temporal.DocumentProvisionValidity;
import io.github.lightrag.temporal.DocumentStatus;
import io.github.lightrag.temporal.DocumentStatusFilter;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.DocumentValidity;
import io.github.lightrag.temporal.DocumentValidityStore;
import io.github.lightrag.temporal.EdgeStatus;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalGraphView;
import io.github.lightrag.temporal.TemporalQuerySpec;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.types.Entity;
import io.github.lightrag.types.QueryContext;
import io.github.lightrag.types.ScoredChunk;
import io.github.lightrag.types.ScoredEntity;
import io.github.lightrag.types.reasoning.PathRetrievalResult;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TemporalShortcutWiringTest {
    private static final HeuristicTokenCounter TOKEN_COUNTER = new HeuristicTokenCounter();
    private static final Instant AS_OF_2024 = Instant.parse("2024-06-01T00:00:00Z");

    @Test
    void localTemporalRetrievalReadsAdjacencyFromTheView() {
        var storage = InMemoryStorageProvider.create();
        seedCorpus(storage);
        var view = new FakeTemporalView();
        view.add("alice", edge("edge-1", "alice", "bob"));
        var provider = new TemporalTestProvider(storage, view, documentValidityStore());
        var strategy = new LocalQueryStrategy(embedding(), provider, new ContextAssembler(), TOKEN_COUNTER, "ws-1");

        var context = strategy.retrieve(localRequest());

        assertThat(context.matchedRelations())
            .extracting(match -> match.relationId())
            .containsExactly("edge-1");
        assertThat(context.matchedRelations().get(0).relation().description())
            .isEqualTo("Alice collaborates with Bob");
        assertThat(context.matchedEntities())
            .extracting(match -> match.entityId())
            .containsExactly("alice", "bob");
        assertThat(context.matchedChunks())
            .extracting(match -> match.chunkId())
            .containsExactly("chunk-1");
    }

    @Test
    void temporalQueryDisablesOneShotWhenTheStoreCannotFilterTime() {
        var storage = InMemoryStorageProvider.create();
        seedCorpus(storage);
        var view = new FakeTemporalView();
        view.add("alice", edge("edge-1", "alice", "bob"));
        var oneShot = new UnsupportedTemporalOneShotStore();
        var provider = new TemporalTestProvider(storage, view, documentValidityStore(), oneShot);
        var strategy = new LocalQueryStrategy(embedding(), provider, new ContextAssembler(), TOKEN_COUNTER, "ws-1");

        var context = strategy.retrieve(localRequest());

        assertThat(oneShot.localCalls).isZero();
        assertThat(context.matchedRelations())
            .extracting(match -> match.relationId())
            .containsExactly("edge-1");
    }

    @Test
    void temporalFilteringSupportAloneDoesNotBypassAssertionProvenance() {
        var storage = InMemoryStorageProvider.create();
        seedCorpus(storage);
        var view = new FakeTemporalView();
        view.add("alice", edge("edge-1", "alice", "bob"));
        var oneShot = new TemporalAwareOneShotStore();
        var provider = new TemporalTestProvider(storage, view, documentValidityStore(), oneShot);
        var strategy = new LocalQueryStrategy(embedding(), provider, new ContextAssembler(), TOKEN_COUNTER, "ws-1");

        var context = strategy.retrieve(localRequest());

        assertThat(oneShot.lastSpec).isNull();
        assertThat(context.matchedRelations())
            .extracting(match -> match.relationId())
            .containsExactly("edge-1");
    }

    @Test
    void temporalQueryFailsLoudlyWithoutATemporalView() {
        var storage = InMemoryStorageProvider.create();
        seedCorpus(storage);
        var provider = new TemporalTestProvider(storage, null, documentValidityStore());
        var strategy = new LocalQueryStrategy(embedding(), provider, new ContextAssembler(), TOKEN_COUNTER, "ws-1");

        assertThatThrownBy(() -> strategy.retrieve(localRequest()))
            .isInstanceOf(TemporalValidationException.class)
            .satisfies(error -> assertThat(((TemporalValidationException) error).code())
                .isEqualTo(TemporalDiagnostics.TEMPORAL_UNSUPPORTED));
    }

    @Test
    void temporalQueryFailsLoudlyWithoutASingleWorkspaceScope() {
        var storage = InMemoryStorageProvider.create();
        seedCorpus(storage);
        var view = new FakeTemporalView();
        view.add("alice", edge("edge-1", "alice", "bob"));
        var provider = new TemporalTestProvider(storage, view, documentValidityStore());
        var strategy = new LocalQueryStrategy(embedding(), provider, new ContextAssembler(), TOKEN_COUNTER);

        assertThatThrownBy(() -> strategy.retrieve(localRequest()))
            .isInstanceOf(TemporalValidationException.class)
            .hasMessageContaining("single workspace");
    }

    @Test
    void mixDirectChunksAreFilteredByDocumentValidity() {
        var storage = InMemoryStorageProvider.create();
        seedChunks(storage);
        var view = new FakeTemporalView();
        var provider = new TemporalTestProvider(storage, view, documentValidityStore());
        var local = new LocalQueryStrategy(embedding(), provider, new ContextAssembler(), TOKEN_COUNTER, "ws-1");
        var global = new GlobalQueryStrategy(embedding(), provider, new ContextAssembler(), TOKEN_COUNTER, "ws-1");
        var hybrid = new HybridQueryStrategy(local, global, new ContextAssembler(), TOKEN_COUNTER);
        var mix = new MixQueryStrategy(embedding(), provider, hybrid, new ContextAssembler(), TOKEN_COUNTER, "ws-1");

        var context = mix.retrieve(QueryRequest.builder()
            .query("alice question")
            .mode(QueryMode.MIX)
            .topK(1)
            .chunkTopK(5)
            .temporal(TemporalQuerySpec.builder().asOf(AS_OF_2024).build())
            .build());

        assertThat(context.matchedChunks())
            .extracting(chunk -> chunk.chunkId())
            .containsExactly("chunk-1");
    }

    @Test
    void temporalNaiveIsUpgradedToLocal() {
        var upgraded = QueryEngine.upgradeTemporalNaive(QueryRequest.builder()
            .query("alice question")
            .mode(QueryMode.NAIVE)
            .temporal(TemporalQuerySpec.builder().asOf(AS_OF_2024).build())
            .build());

        assertThat(upgraded.mode()).isEqualTo(QueryMode.LOCAL);
        assertThat(upgraded.temporal().asOf()).isEqualTo(AS_OF_2024);
        assertThat(QueryEngine.upgradeTemporalNaive(QueryRequest.builder()
            .query("alice question")
            .mode(QueryMode.NAIVE)
            .build()).mode()).isEqualTo(QueryMode.NAIVE);
    }

    @Test
    void multiHopExpansionHonorsEdgeWindows() {
        var storage = InMemoryStorageProvider.create();
        var view = new FakeTemporalView();
        view.add("alice", edge("edge-ab", "alice", "bob", Instant.parse("2025-01-01T00:00:00Z")));
        view.add("bob", edge("edge-bc", "bob", "carol", Instant.parse("2025-01-01T00:00:00Z")));
        var retriever = new DefaultPathRetriever(storage.graphStore(), 5, () -> view, "ws-1");

        var historical = retriever.retrieve(
            requestAt(AS_OF_2024),
            context(List.of("alice"))
        );
        assertThat(historical.paths())
            .anySatisfy(path -> assertThat(path.entityIds()).containsExactly("alice", "bob", "carol"));

        var current = retriever.retrieve(
            requestAt(Instant.parse("2026-01-01T00:00:00Z")),
            context(List.of("alice"))
        );
        assertThat(current.paths()).isEmpty();
    }

    private static QueryRequest requestAt(Instant asOf) {
        return QueryRequest.builder()
            .query("alice question")
            .mode(QueryMode.LOCAL)
            .pathTopK(1)
            .maxHop(2)
            .temporal(TemporalQuerySpec.builder().asOf(asOf).build())
            .build();
    }

    private static QueryRequest localRequest() {
        return QueryRequest.builder()
            .query("alice question")
            .mode(QueryMode.LOCAL)
            .topK(1)
            .chunkTopK(1)
            .temporal(TemporalQuerySpec.builder().asOf(AS_OF_2024).build())
            .build();
    }

    private static QueryContext context(List<String> entityIds) {
        var entities = new ArrayList<ScoredEntity>();
        var relations = new ArrayList<io.github.lightrag.types.ScoredRelation>();
        for (var entityId : entityIds) {
            entities.add(new ScoredEntity(entityId, new Entity(entityId, entityId, "person", "", List.of(), List.of()), 1.0d));
        }
        return new QueryContext(entities, relations, List.of(), "");
    }

    private static FakeEmbeddingModel embedding() {
        return new FakeEmbeddingModel(Map.of("alice question", List.of(1.0d, 0.0d)));
    }

    private static void seedCorpus(InMemoryStorageProvider storage) {
        seedChunks(storage);
        storage.graphStore().saveEntity(new GraphStore.EntityRecord(
            "alice", "Alice", "person", "Researcher", List.of(), List.of("chunk-1")
        ));
        storage.graphStore().saveEntity(new GraphStore.EntityRecord(
            "bob", "Bob", "person", "Engineer", List.of(), List.of("chunk-1")
        ));
        storage.graphStore().saveRelation(new GraphStore.RelationRecord(
            "edge-1",
            "alice",
            "bob",
            "works_with",
            "Alice collaborates with Bob",
            0.8d,
            "chunk-1",
            ""
        ));
        storage.vectorStore().saveAll("entities", List.of(
            new VectorStore.VectorRecord("alice", List.of(1.0d, 0.0d))
        ));
    }

    private static void seedChunks(InMemoryStorageProvider storage) {
        storage.chunkStore().save(new ChunkStore.ChunkRecord("chunk-1", "doc-1", "Alice works with Bob", 4, 0, Map.of()));
        storage.chunkStore().save(new ChunkStore.ChunkRecord("chunk-2", "doc-2", "Retired note", 3, 0, Map.of()));
        storage.vectorStore().saveAll("chunks", List.of(
            new VectorStore.VectorRecord("chunk-1", List.of(1.0d, 0.0d)),
            new VectorStore.VectorRecord("chunk-2", List.of(1.0d, 0.0d))
        ));
    }

    private static DocumentValidityStore documentValidityStore() {
        var active = new DocumentValidity(
            "ws-1", "doc-1", null, null, DocumentType.OTHER, null, null, null, null, null, null,
            List.of(new TimeInterval(Instant.parse("2020-01-01T00:00:00Z"), null, TimePrecision.DAY)),
            TimePrecision.DAY, "UTC", false, DocumentStatus.EFFECTIVE, 0L,
            null, null, List.of(), null
        );
        var expired = new DocumentValidity(
            "ws-1", "doc-2", null, null, DocumentType.OTHER, null, null, null, null, null, null,
            List.of(new TimeInterval(
                Instant.parse("2020-01-01T00:00:00Z"),
                Instant.parse("2023-01-01T00:00:00Z"),
                TimePrecision.DAY
            )),
            TimePrecision.DAY, "UTC", false, DocumentStatus.REPEALED, 0L,
            null, null, List.of(), null
        );
        return new FakeDocumentValidityStore(List.of(active, expired));
    }

    private static TemporalGraphView.EdgeTemporalView edge(String edgeId, String src, String tgt) {
        return edge(edgeId, src, tgt, null);
    }

    private static TemporalGraphView.EdgeTemporalView edge(String edgeId, String src, String tgt, Instant expiresAt) {
        return new TemporalGraphView.EdgeTemporalView(
            edgeId,
            "works_with",
            io.github.lightrag.temporal.Directionality.DIRECTED,
            src,
            tgt,
            List.of(new TimeInterval(
                Instant.parse("2020-01-01T00:00:00Z"),
                expiresAt,
                TimePrecision.DAY
            )),
            List.of("assertion-" + edgeId),
            false,
            EdgeStatus.ACTIVE,
            0.8d,
            Instant.parse("2020-01-01T00:00:00Z"),
            List.of(new TemporalGraphView.EdgeSourceRef(edgeId, "assertion-" + edgeId, "doc-1", "chunk-1"))
        );
    }

    private record FakeEmbeddingModel(Map<String, List<Double>> vectorsByText) implements EmbeddingModel {
        @Override
        public List<List<Double>> embedAll(List<String> texts) {
            return texts.stream()
                .map(text -> vectorsByText.getOrDefault(text, List.of(0.0d, 0.0d)))
                .toList();
        }
    }

    private static final class FakeTemporalView implements TemporalGraphView {
        private final Map<String, List<EdgeTemporalView>> adjacency = new LinkedHashMap<>();

        private void add(String nodeId, EdgeTemporalView edge) {
            adjacency.computeIfAbsent(nodeId, key -> new ArrayList<>()).add(edge);
        }

        @Override
        public NeighborPage neighbors(
            String workspaceId,
            String nodeId,
            Direction direction,
            String relationType,
            TemporalQuerySpec spec,
            int limit,
            String cursor
        ) {
            var asOf = spec.effectiveAsOf(Instant.now());
            var edges = adjacency.getOrDefault(nodeId, List.of()).stream()
                .filter(edge -> edge.validAt(asOf))
                .limit(limit)
                .toList();
            return new NeighborPage(edges, null, false, 0, 0);
        }

        @Override
        public long degree(String workspaceId, String nodeId, Direction direction, TemporalQuerySpec spec) {
            var asOf = spec.effectiveAsOf(Instant.now());
            return adjacency.getOrDefault(nodeId, List.of()).stream()
                .filter(edge -> edge.validAt(asOf))
                .count();
        }

        @Override
        public PathPage expand(String workspaceId, List<String> startNodes, int hops, TemporalQuerySpec spec, int limit) {
            return new PathPage(List.of(), true, 0);
        }

        @Override
        public Optional<EdgeTemporalView> edgeView(String workspaceId, String edgeId, TemporalQuerySpec spec) {
            var asOf = spec.effectiveAsOf(Instant.now());
            return adjacency.values().stream()
                .flatMap(List::stream)
                .filter(edge -> edge.edgeId().equals(edgeId))
                .filter(edge -> edge.validAt(asOf))
                .findFirst();
        }

        @Override
        public boolean supportsHistoricalTopology() {
            return true;
        }
    }

    private static final class FakeDocumentValidityStore implements DocumentValidityStore {
        private final List<DocumentValidity> documents;

        private FakeDocumentValidityStore(List<DocumentValidity> documents) {
            this.documents = List.copyOf(documents);
        }

        @Override
        public DocumentValidity upsert(DocumentValidity validity) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<DocumentValidity> find(String workspaceId, String documentId) {
            return documents.stream()
                .filter(document -> document.workspaceId().equals(workspaceId))
                .filter(document -> document.documentId().equals(documentId))
                .findFirst();
        }

        @Override
        public DocumentPage findByWorkspace(
            String workspaceId,
            DocumentStatusFilter filter,
            Instant knownAsOf,
            String cursor,
            int limit
        ) {
            var items = documents.stream()
                .filter(document -> document.workspaceId().equals(workspaceId))
                .filter(document -> switch (filter) {
                    case ANY -> true;
                    case REPEALED -> document.status() == DocumentStatus.REPEALED;
                    case IN_FORCE -> document.inForceAt(Instant.now());
                })
                .limit(limit)
                .toList();
            return new DocumentPage(items, null, false, items.size(), true);
        }

        @Override
        public DocumentPage findInForceAt(
            String workspaceId,
            Set<DocumentType> types,
            Instant asOf,
            Instant knownAsOf,
            io.github.lightrag.temporal.DocumentScope scope,
            String cursor,
            int limit
        ) {
            var items = documents.stream()
                .filter(document -> document.workspaceId().equals(workspaceId))
                .filter(document -> types.isEmpty() || types.contains(document.documentType()))
                .filter(document -> document.inForceAt(asOf))
                .limit(limit)
                .toList();
            return new DocumentPage(items, null, false, items.size(), true);
        }

        @Override
        public DocumentPage findOverlapping(
            String workspaceId,
            Set<DocumentType> types,
            TimeInterval overlap,
            Instant knownAsOf,
            io.github.lightrag.temporal.DocumentScope scope,
            String cursor,
            int limit
        ) {
            var items = documents.stream()
                .filter(document -> document.workspaceId().equals(workspaceId))
                .filter(document -> document.inForceOverlapping(overlap.from(), overlap.to()))
                .limit(limit)
                .toList();
            return new DocumentPage(items, null, false, items.size(), true);
        }

        @Override
        public DocumentPage findLatestInForce(
            String workspaceId,
            Set<DocumentType> types,
            Instant asOf,
            Instant knownAsOf,
            io.github.lightrag.temporal.DocumentScope scope,
            int limit
        ) {
            return findInForceAt(workspaceId, types, asOf, knownAsOf, scope, null, limit);
        }

        @Override
        public List<DocumentProvisionValidity> provisions(String workspaceId, String documentId) {
            return List.of();
        }

        @Override
        public io.github.lightrag.temporal.DocumentLifecycleEvent appendEvent(
            io.github.lightrag.temporal.DocumentLifecycleEvent event
        ) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<io.github.lightrag.temporal.DocumentLifecycleEvent> events(
            String workspaceId,
            String documentId,
            Instant knownAsOf,
            long cursorSequence,
            int limit
        ) {
            return List.of();
        }
    }

    private static final class UnsupportedTemporalOneShotStore implements OneShotRetrievalStore {
        private int localCalls;

        @Override
        public LocalRetrievalResult retrieveLocal(List<VectorStore.VectorMatch> entityMatches) {
            localCalls++;
            return new LocalRetrievalResult(List.of(), List.of(), List.of());
        }

        @Override
        public GlobalRetrievalResult retrieveGlobal(List<VectorStore.VectorMatch> relationMatches) {
            return new GlobalRetrievalResult(List.of(), List.of(), List.of());
        }

        @Override
        public DirectChunkRetrievalResult retrieveChunks(List<VectorStore.VectorMatch> chunkMatches) {
            return new DirectChunkRetrievalResult(List.of());
        }
    }

    private static final class TemporalAwareOneShotStore implements OneShotRetrievalStore {
        private TemporalQuerySpec lastSpec;

        @Override
        public boolean supportsTemporalRetrieval() {
            return true;
        }

        @Override
        public LocalRetrievalResult retrieveLocal(List<VectorStore.VectorMatch> entityMatches) {
            throw new AssertionError("temporal-aware store must receive the spec");
        }

        @Override
        public LocalRetrievalResult retrieveLocal(
            List<VectorStore.VectorMatch> entityMatches,
            TemporalQuerySpec spec
        ) {
            lastSpec = spec;
            var relation = new io.github.lightrag.types.Relation(
                "one-shot-edge", "alice", "bob", "works_with", "from the store", 0.9d, List.of("chunk-1")
            );
            return new LocalRetrievalResult(
                List.of(new ScoredEntity("alice", new Entity("alice", "Alice", "person", "", List.of(), List.of()), 1.0d)),
                List.of(new io.github.lightrag.types.ScoredRelation("one-shot-edge", relation, 1.0d)),
                List.of(new ScoredChunk("chunk-1", new io.github.lightrag.types.Chunk(
                    "chunk-1", "doc-1", "Alice works with Bob", 4, 0, Map.of()
                ), 1.0d))
            );
        }

        @Override
        public GlobalRetrievalResult retrieveGlobal(List<VectorStore.VectorMatch> relationMatches) {
            return new GlobalRetrievalResult(List.of(), List.of(), List.of());
        }

        @Override
        public DirectChunkRetrievalResult retrieveChunks(List<VectorStore.VectorMatch> chunkMatches) {
            return new DirectChunkRetrievalResult(List.of());
        }
    }

    private static final class TemporalTestProvider implements StorageProvider, OneShotRetrievalStore {
        private final InMemoryStorageProvider delegate;
        private final TemporalGraphView view;
        private final DocumentValidityStore documentValidityStore;
        private final OneShotRetrievalStore oneShot;

        private TemporalTestProvider(
            InMemoryStorageProvider delegate,
            TemporalGraphView view,
            DocumentValidityStore documentValidityStore
        ) {
            this(delegate, view, documentValidityStore, null);
        }

        private TemporalTestProvider(
            InMemoryStorageProvider delegate,
            TemporalGraphView view,
            DocumentValidityStore documentValidityStore,
            OneShotRetrievalStore oneShot
        ) {
            this.delegate = delegate;
            this.view = view;
            this.documentValidityStore = documentValidityStore;
            this.oneShot = oneShot;
        }

        @Override
        public DocumentStore documentStore() {
            return delegate.documentStore();
        }

        @Override
        public ChunkStore chunkStore() {
            return delegate.chunkStore();
        }

        @Override
        public GraphStore graphStore() {
            return delegate.graphStore();
        }

        @Override
        public VectorStore vectorStore() {
            return delegate.vectorStore();
        }

        @Override
        public DocumentStatusStore documentStatusStore() {
            return delegate.documentStatusStore();
        }

        @Override
        public TaskStore taskStore() {
            return delegate.taskStore();
        }

        @Override
        public TaskStageStore taskStageStore() {
            return delegate.taskStageStore();
        }

        @Override
        public SnapshotStore snapshotStore() {
            return delegate.snapshotStore();
        }

        @Override
        public TemporalGraphView temporalGraphView(String workspaceId) {
            if (view == null) {
                return StorageProvider.super.temporalGraphView(workspaceId);
            }
            return view;
        }

        @Override
        public DocumentValidityStore documentValidityStore() {
            return documentValidityStore;
        }

        @Override
        public boolean supportsTemporalRetrieval() {
            return oneShot != null && oneShot.supportsTemporalRetrieval();
        }

        @Override
        public boolean supportsMixRetrieval() {
            return oneShot != null && oneShot.supportsMixRetrieval();
        }

        @Override
        public LocalRetrievalResult retrieveLocal(List<VectorStore.VectorMatch> entityMatches) {
            return oneShot.retrieveLocal(entityMatches);
        }

        @Override
        public LocalRetrievalResult retrieveLocal(
            List<VectorStore.VectorMatch> entityMatches,
            TemporalQuerySpec spec
        ) {
            return oneShot.retrieveLocal(entityMatches, spec);
        }

        @Override
        public GlobalRetrievalResult retrieveGlobal(List<VectorStore.VectorMatch> relationMatches) {
            return oneShot.retrieveGlobal(relationMatches);
        }

        @Override
        public DirectChunkRetrievalResult retrieveChunks(List<VectorStore.VectorMatch> chunkMatches) {
            return oneShot.retrieveChunks(chunkMatches);
        }
    }
}
