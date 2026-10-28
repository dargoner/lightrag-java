package io.github.lightrag.query;

import io.github.lightrag.api.KgChunkPickMethod;
import io.github.lightrag.api.QueryMode;
import io.github.lightrag.api.QueryRequest;
import io.github.lightrag.model.EmbeddingModel;
import io.github.lightrag.model.HeuristicTokenCounter;
import io.github.lightrag.storage.ChunkStore;
import io.github.lightrag.storage.GraphStore;
import io.github.lightrag.storage.InMemoryStorageProvider;
import io.github.lightrag.storage.VectorStore;
import io.github.lightrag.temporal.AssertionParticipant;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.EdgeStatus;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.TemporalGraphView;
import io.github.lightrag.temporal.TemporalQuerySpec;
import io.github.lightrag.types.Chunk;
import io.github.lightrag.types.EdgeTemporalEvidence;
import io.github.lightrag.types.ScoredChunk;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TemporalEvidenceFlowTest {
    private static final Instant AS_OF = Instant.parse("2024-06-01T00:00:00Z");

    @Test
    void localAndGlobalUseAssertionSourcesWhenOrdinaryGraphSourcesAreReversed() {
        var storage = InMemoryStorageProvider.create();
        for (String id : List.of("a", "b")) {
            storage.graphStore().saveEntity(new GraphStore.EntityRecord(id, id, "entity", "", List.of(), List.of("wrong")));
        }
        for (String id : List.of("chunk-a", "chunk-b", "wrong")) {
            storage.chunkStore().save(new ChunkStore.ChunkRecord(id, "doc", id, 1, 0, Map.of()));
        }
        for (String type : List.of("owns", "supports")) {
            String chunk = type.equals("owns") ? "chunk-a" : "chunk-b";
            String edgeId = FactIdentity.edgeId("ws", type, Directionality.DIRECTED, "a", "b");
            storage.relationAssertionStore().append(assertion(type, edgeId, chunk));
            storage.graphStore().saveRelation(new GraphStore.RelationRecord(edgeId, "a", "b", type, "description",
                1.0d, List.of(type.equals("owns") ? "chunk-b" : "chunk-a")));
            storage.vectorStore().saveAll("relations", List.of(new VectorStore.VectorRecord(edgeId, List.of(1.0d, 0.0d))));
        }
        storage.vectorStore().saveAll("entities", List.of(new VectorStore.VectorRecord("a", List.of(1.0d, 0.0d))));
        EmbeddingModel embedding = texts -> texts.stream().map(text -> List.of(1.0d, 0.0d)).toList();
        var counter = new HeuristicTokenCounter();
        List<QueryStrategy> strategies = List.of(
            new LocalQueryStrategy(embedding, storage, new ContextAssembler(), counter, "ws"),
            new GlobalQueryStrategy(embedding, storage, new ContextAssembler(), counter, "ws")
        );
        var request = QueryRequest.builder().query("question").topK(5).chunkTopK(5)
            .chunkPickMethod(KgChunkPickMethod.WEIGHT).relatedChunkNumber(5)
            .temporal(TemporalQuerySpec.builder().asOf(AS_OF).knownAsOf(AS_OF).build()).build();
        for (var strategy : strategies) {
            var context = strategy.retrieve(request);
            assertThat(context.matchedChunks()).extracting(ScoredChunk::chunkId)
                .containsExactlyInAnyOrder("chunk-a", "chunk-b");
            var references = QueryReferences.fromChunks(context.matchedChunks(), true);
            for (var result : references.contexts()) {
                assertThat(result.edges()).hasSize(1);
                assertThat(result.edges().get(0).relationType())
                    .isEqualTo(result.sourceId().equals("chunk-a") ? "owns" : "supports");
                assertThat(result.edges().get(0).sources()).extracting(TemporalGraphView.EdgeSourceRef::sourceChunkId)
                    .containsExactly(result.sourceId());
            }
        }
        var seed = strategies.get(0).retrieve(request);
        var paths = new DefaultPathRetriever(storage.graphStore(), 5, () -> storage.temporalGraphView("ws"), "ws")
            .retrieve(QueryRequest.Builder.from(request).maxHop(1).pathTopK(1).build(), seed).paths();
        assertThat(paths).hasSize(2);
        assertThat(paths).allSatisfy(path -> {
            assertThat(path.edges()).hasSize(1);
            assertThat(path.supportingChunkIds()).hasSize(1).doesNotContain("wrong");
        });
    }

    @Test
    void sharedChunkRetainsEveryEdgeThroughMergeAndReferencesWithoutReferenceLabels() {
        var first = evidence("one");
        var second = evidence("two");
        var chunk = new Chunk("shared", "doc", "original", 1, 0, Map.of());
        var merged = ChunkMerges.roundRobinChunks(List.of(
            List.of(new ScoredChunk("shared", chunk, 1.0d, List.of(first))),
            List.of(new ScoredChunk("shared", chunk, 0.5d, List.of(second)))
        ));
        assertThat(QueryReferences.fromChunks(merged, false).contexts().get(0).edges())
            .containsExactly(first, second);
    }

    @Test
    void incompleteSelectionDoesNotDeclareUnseenDocumentsDenied() {
        var incomplete = new TemporalQuerySupport.ResolvedDocumentSelection(java.util.Set.of("selected"), false);
        assertThat(incomplete.allows("unseen")).isEqualTo(TemporalQuerySupport.DocumentDecision.UNKNOWN);
        var complete = new TemporalQuerySupport.ResolvedDocumentSelection(java.util.Set.of("selected"), true);
        assertThat(complete.allows("unseen")).isEqualTo(TemporalQuerySupport.DocumentDecision.DENY);
        assertThat(complete.allows("selected")).isEqualTo(TemporalQuerySupport.DocumentDecision.ALLOW);
    }

    @Test
    void documentGateRunsBeforeGroupQuotaAndAfterParentExpansion() {
        var storage = InMemoryStorageProvider.create();
        storage.documentValidityStore().upsert(new io.github.lightrag.temporal.DocumentValidity(
            "ws", "expired", null, null, io.github.lightrag.temporal.DocumentType.OTHER,
            null, null, null, null, null, null,
            List.of(new io.github.lightrag.temporal.TimeInterval(Instant.parse("2020-01-01T00:00:00Z"),
                Instant.parse("2023-01-01T00:00:00Z"), io.github.lightrag.temporal.TimePrecision.DAY)),
            io.github.lightrag.temporal.TimePrecision.DAY, "UTC", false,
            io.github.lightrag.temporal.DocumentStatus.REPEALED, 0L, null, null, List.of(), null));
        storage.chunkStore().save(new ChunkStore.ChunkRecord("bad", "expired", "old", 1, 0, Map.of()));
        storage.chunkStore().save(new ChunkStore.ChunkRecord("good", "unknown", "new", 1, 1, Map.of()));
        var edge = new EdgeTemporalEvidence("edge", "owns", List.of(), true, false, false, EdgeStatus.ACTIVE,
            List.of(new TemporalGraphView.EdgeSourceRef("edge", "a1", "expired", "bad"),
                new TemporalGraphView.EdgeSourceRef("edge", "a2", "unknown", "good")));
        var relation = new io.github.lightrag.types.Relation("edge", "a", "b", "owns", "", 1.0d, List.of("bad", "good"));
        var request = QueryRequest.builder().query("question").chunkTopK(1).relatedChunkNumber(1)
            .chunkPickMethod(KgChunkPickMethod.WEIGHT).temporal(TemporalQuerySpec.builder().asOf(AS_OF).build()).build();
        var selected = TemporalQuerySupport.selectFactChunks(storage, "ws", request,
            List.of(new io.github.lightrag.types.ScoredRelation("edge", relation, 1.0d, List.of(edge))), List.of());
        assertThat(selected).extracting(ScoredChunk::chunkId).containsExactly("good");
        storage.chunkStore().save(new ChunkStore.ChunkRecord("child", "unknown", "child", 1, 0,
            Map.of(io.github.lightrag.indexing.ParentChildChunkBuilder.METADATA_PARENT_CHUNK_ID, "bad")));
        var child = storage.chunkStore().load("child").orElseThrow();
        var candidates = List.of(new ScoredChunk("child", new Chunk("child", child.documentId(), child.text(),
            1, 0, child.metadata()), 1.0d, List.of(edge)));
        assertThat(TemporalQuerySupport.expandAndFilter(storage, "ws", request,
            QueryMetadataFilterSupport.buildPlan(request), candidates, new ParentChunkExpander(storage.chunkStore())))
            .isEmpty();
    }

    @Test
    void mixDirectChunkLaneHonorsTheDocumentGate() {
        var storage = InMemoryStorageProvider.create();
        for (String id : List.of("a", "b")) {
            storage.graphStore().saveEntity(new GraphStore.EntityRecord(id, id, "entity", "", List.of(), List.of("live-chunk")));
        }
        storage.chunkStore().save(new ChunkStore.ChunkRecord("live-chunk", "live", "live", 1, 0, Map.of()));
        storage.chunkStore().save(new ChunkStore.ChunkRecord("expired-chunk", "dead", "old", 1, 0, Map.of()));
        storage.documentValidityStore().upsert(validity("live", "2024-01-01T00:00:00Z", "2024-12-31T00:00:00Z"));
        storage.documentValidityStore().upsert(validity("dead", "2020-01-01T00:00:00Z", "2023-01-01T00:00:00Z"));
        String edgeId = FactIdentity.edgeId("ws", "owns", Directionality.DIRECTED, "a", "b");
        storage.relationAssertionStore().append(assertion("owns", edgeId, "live-chunk"));
        storage.graphStore().saveRelation(new GraphStore.RelationRecord(edgeId, "a", "b", "owns", "description", 1.0d,
            List.of("live-chunk")));
        storage.vectorStore().saveAll("entities", List.of(new VectorStore.VectorRecord("a", List.of(1.0d, 0.0d))));
        storage.vectorStore().saveAll("relations", List.of(new VectorStore.VectorRecord(edgeId, List.of(1.0d, 0.0d))));
        storage.vectorStore().saveAll("chunks", List.of(
            new VectorStore.VectorRecord("live-chunk", List.of(1.0d, 0.0d)),
            new VectorStore.VectorRecord("expired-chunk", List.of(1.0d, 0.0d))
        ));
        EmbeddingModel embedding = texts -> texts.stream().map(text -> List.of(1.0d, 0.0d)).toList();
        var counter = new HeuristicTokenCounter();
        var assembler = new ContextAssembler();
        var strategy = new MixQueryStrategy(embedding, storage,
            new LocalQueryStrategy(embedding, storage, assembler, counter, "ws"), assembler, counter, "ws");
        var request = QueryRequest.builder().query("question").mode(QueryMode.MIX).topK(5).chunkTopK(5)
            .temporal(TemporalQuerySpec.builder().asOf(AS_OF).build()).build();
        assertThat(strategy.retrieve(request).matchedChunks()).extracting(ScoredChunk::chunkId)
            .containsExactly("live-chunk");
    }

    private static io.github.lightrag.temporal.DocumentValidity validity(String documentId, String from, String to) {
        return new io.github.lightrag.temporal.DocumentValidity(
            "ws", documentId, null, null, io.github.lightrag.temporal.DocumentType.OTHER,
            null, null, null, null, null, null,
            List.of(new io.github.lightrag.temporal.TimeInterval(Instant.parse(from), Instant.parse(to),
                io.github.lightrag.temporal.TimePrecision.DAY)),
            io.github.lightrag.temporal.TimePrecision.DAY, "UTC", false,
            io.github.lightrag.temporal.DocumentStatus.EFFECTIVE, 0L, null, null, List.of(), null);
    }

    private static RelationAssertion assertion(String type, String edgeId, String chunk) {
        return RelationAssertion.builder().assertionId(type).factId("fact-" + type).idempotencyKey(type)
            .workspaceId("ws").relationType(type).directionality(Directionality.DIRECTED)
            .addParticipant(new AssertionParticipant(AssertionParticipant.SUBJECT, "a", 0, null))
            .addParticipant(new AssertionParticipant(AssertionParticipant.OBJECT, "b", 1, null))
            .validFrom(Instant.parse("2024-01-01T00:00:00Z"))
            .recordedAt(Instant.parse("2024-01-01T00:00:00Z"))
            .sourceDocumentId("doc").sourceChunkId(chunk).projectedEdgeId(edgeId).build();
    }

    private static EdgeTemporalEvidence evidence(String id) {
        return new EdgeTemporalEvidence(id, "relation", List.of(), true, false, false, EdgeStatus.ACTIVE,
            List.of(new TemporalGraphView.EdgeSourceRef(id, "assertion-" + id, "doc", "shared")));
    }
}
