package io.github.lightrag.query;

import io.github.lightrag.api.KgChunkPickMethod;
import io.github.lightrag.api.QueryRequest;
import io.github.lightrag.indexing.DescriptionSummarizer;
import io.github.lightrag.indexing.FilePathLimits;
import io.github.lightrag.api.GraphExtractionExample;
import io.github.lightrag.indexing.IndexingPipeline;
import io.github.lightrag.indexing.IndexingProgressListener;
import io.github.lightrag.indexing.KnowledgeExtractor;
import io.github.lightrag.indexing.SourceIdLimits;
import io.github.lightrag.indexing.refinement.ExtractionRefinementOptions;
import io.github.lightrag.model.ChatModel;
import io.github.lightrag.model.EmbeddingModel;
import io.github.lightrag.model.HeuristicTokenCounter;
import io.github.lightrag.ontology.Ontology;
import io.github.lightrag.ontology.OntologyEntityType;
import io.github.lightrag.ontology.OntologyExtractionOverlay;
import io.github.lightrag.ontology.OntologyRelationContract;
import io.github.lightrag.ontology.OntologyRelationType;
import io.github.lightrag.storage.InMemoryStorageProvider;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.DocumentStatus;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.DocumentValidity;
import io.github.lightrag.temporal.TemporalProfile;
import io.github.lightrag.temporal.TemporalProfileKind;
import io.github.lightrag.temporal.TemporalQuerySpec;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.ValidityRequirement;
import io.github.lightrag.temporal.ValiditySource;
import io.github.lightrag.types.Chunk;
import io.github.lightrag.types.Document;
import io.github.lightrag.types.ScoredChunk;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * TD-01: GLOBAL vector hits carry endpoint-only ordinary relation ids, while predicate edges carry
 * temporal ids. The resolution must go through the workspace/spec-constrained view on a graph and
 * assertion set produced by the normal ingest path; the ids here are never rewritten by hand.
 */
class GlobalTemporalResolutionTest {

    private static final String WORKSPACE = "ws";
    private static final String DOCUMENT = "doc-1";
    private static final Instant AS_OF = Instant.parse("2026-06-01T00:00:00Z");
    private static final Instant IN_FORCE_FROM = Instant.parse("2026-04-01T00:00:00Z");
    private static final Instant IN_FORCE_TO = Instant.parse("2031-03-31T00:00:00Z");

    private static final TemporalProfile DOCUMENT_SCOPED = new TemporalProfile(
        TemporalProfileKind.STATE_WINDOW,
        ValidityRequirement.REQUIRED,
        TimePrecision.DAY,
        true,
        true,
        ValiditySource.DOCUMENT_ONLY,
        Set.of(DocumentType.REGULATION)
    );

    @Test
    void globalQueryResolvesOrdinaryRelationHitToItsPredicateEdgeAfterNormalIngest() {
        var storage = InMemoryStorageProvider.create();
        storage.documentValidityStore().upsert(documentValidity());
        var pipeline = pipeline(storage, ontology("发布"), extraction("""
            {"entities":[{"name":"甲公司","type":"organization","description":"甲公司","aliases":[]},
                         {"name":"乙公司","type":"organization","description":"乙公司","aliases":[]}],
             "relations":[{"source_entity":"甲公司","target_entity":"乙公司","relationship_keywords":"发布",
                           "relationship_description":"甲公司发布乙公司","weight":1.0}]}
            """));
        pipeline.ingest(List.of(new Document(DOCUMENT, "标题", "甲公司发布乙公司", Map.of())));

        var relations = relationsOf(retrieve(storage));

        assertThat(relations)
            .extracting(relation -> relation.relation().keywords() + ":"
                + relation.evidence().get(0).sources().get(0).sourceChunkId())
            .containsExactly("发布:" + DOCUMENT + ":0");
    }

    @Test
    void everyPredicateAndDirectionOfTheSameEntityPairKeepsItsOwnEdgeAndSources() {
        var storage = InMemoryStorageProvider.create();
        storage.documentValidityStore().upsert(documentValidity());
        var pipeline = pipeline(storage, ontology("发布", "合作", "监管"), extraction("""
            {"entities":[{"name":"甲公司","type":"organization","description":"甲公司","aliases":[]},
                         {"name":"乙公司","type":"organization","description":"乙公司","aliases":[]}],
             "relations":[{"source_entity":"甲公司","target_entity":"乙公司","relationship_keywords":"发布",
                           "relationship_description":"甲公司发布乙公司","weight":1.0},
                          {"source_entity":"甲公司","target_entity":"乙公司","relationship_keywords":"合作",
                           "relationship_description":"甲公司与乙公司合作","weight":0.8},
                          {"source_entity":"乙公司","target_entity":"甲公司","relationship_keywords":"监管",
                           "relationship_description":"乙公司监管甲公司","weight":0.6}]}
            """));
        pipeline.ingest(List.of(new Document(DOCUMENT, "标题", "甲公司与乙公司的多项关系", Map.of())));

        var relations = relationsOf(retrieve(storage));

        assertThat(relations)
            .extracting(relation -> relation.relation().keywords())
            .containsExactlyInAnyOrder("发布", "合作", "监管");
        assertThat(relations)
            .allSatisfy(relation -> assertThat(relation.evidence())
                .allSatisfy(evidence -> assertThat(evidence.sources())
                    .extracting(source -> source.sourceChunkId())
                    .containsExactly(DOCUMENT + ":0")));
    }

    private static io.github.lightrag.types.QueryContext retrieve(InMemoryStorageProvider storage) {
        EmbeddingModel embedding = texts -> texts.stream().map(text -> List.of(1.0d, 1.0d)).toList();
        var strategy = new GlobalQueryStrategy(
            embedding, storage, new ContextAssembler(), new HeuristicTokenCounter(), WORKSPACE
        );
        var request = QueryRequest.builder()
            .query("甲公司与乙公司")
            .topK(5)
            .chunkTopK(5)
            .chunkPickMethod(KgChunkPickMethod.WEIGHT)
            .relatedChunkNumber(5)
            .temporal(TemporalQuerySpec.builder().asOf(AS_OF).build())
            .build();
        var context = strategy.retrieve(request);
        assertThat(context.matchedChunks())
            .extracting(ScoredChunk::chunkId)
            .contains(DOCUMENT + ":0");
        QueryReferences.fromChunks(context.matchedChunks(), true).contexts()
            .forEach(result -> assertThat(result.edges()).isNotEmpty());
        return context;
    }

    @Test
    void incompletePairScanFailsInsteadOfYieldingAPartialEdgeSet() {
        var view = new IncompletePairView();
        var record = relationsOfRecord();
        var resolver = new TemporalRelationSeedResolver(
            view, WORKSPACE, TemporalQuerySpec.builder().asOf(AS_OF).build(),
            io.github.lightrag.temporal.TemporalPairResolutionLimits.defaults()
        );

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> resolver.resolve(
                Map.of("rel-pair", 0.5d), Map.of("rel-pair", record)
            ))
            .isInstanceOf(io.github.lightrag.temporal.TemporalValidationException.class)
            .hasMessageContaining("was incomplete");
        assertThat(resolver.diagnostics())
            .contains(TemporalRelationSeedResolver.REASON_PAIR_SCAN_INCOMPLETE);
    }

    private static io.github.lightrag.storage.GraphStore.RelationRecord relationsOfRecord() {
        return new io.github.lightrag.storage.GraphStore.RelationRecord(
            "rel-pair", "甲公司", "乙公司", "发布", "", 1.0d, "", ""
        );
    }

    private static final class IncompletePairView implements io.github.lightrag.temporal.TemporalGraphView {
        @Override
        public PairEdgePage edgesBetween(
            String workspaceId, String firstNodeId, String secondNodeId, TemporalQuerySpec spec,
            int limit, String cursor, io.github.lightrag.temporal.TemporalResolutionBudget budget
        ) {
            return new PairEdgePage(List.of(), "stuck", true, true, 0);
        }

        @Override
        public NeighborPage neighbors(
            String workspaceId, String nodeId, io.github.lightrag.temporal.Direction direction,
            String relationType, TemporalQuerySpec spec, int limit, String cursor
        ) {
            return new NeighborPage(List.of(), "stuck", true, 0, 0);
        }

        @Override
        public long degree(String workspaceId, String nodeId, io.github.lightrag.temporal.Direction direction,
                           TemporalQuerySpec spec) {
            return 0L;
        }

        @Override
        public PathPage expand(String workspaceId, List<String> startNodes, int hops,
                               TemporalQuerySpec spec, int limit) {
            return new PathPage(List.of(), true, 0);
        }

        @Override
        public java.util.Optional<EdgeTemporalView> edgeView(String workspaceId, String edgeId,
                                                             TemporalQuerySpec spec) {
            return java.util.Optional.empty();
        }

        @Override
        public boolean supportsHistoricalTopology() {
            return true;
        }
    }

    private static List<io.github.lightrag.types.ScoredRelation> relationsOf(io.github.lightrag.types.QueryContext context) {
        assertThat(context.matchedRelations()).isNotEmpty();
        return context.matchedRelations();
    }

    private static IndexingPipeline pipeline(
        InMemoryStorageProvider storage,
        Ontology ontology,
        ChatModel extractionModel
    ) {
        EmbeddingModel embedding = texts -> texts.stream().map(text -> List.of(1.0d, 1.0d)).toList();
        return new IndexingPipeline(
            extractionModel,
            extractionModel,
            embedding,
            storage,
            null,
            document -> List.of(new Chunk(document.id() + ":0", document.id(), document.content(), 4, 0, Map.of())),
            null,
            100,
            1,
            1,
            KnowledgeExtractor.DEFAULT_ENTITY_EXTRACT_MAX_GLEANING,
            KnowledgeExtractor.DEFAULT_MAX_EXTRACT_INPUT_TOKENS,
            KnowledgeExtractor.DEFAULT_LANGUAGE,
            KnowledgeExtractor.DEFAULT_ENTITY_TYPES,
            true,
            List.of(),
            List.of(),
            false,
            0.80d,
            ExtractionRefinementOptions.disabled(),
            IndexingProgressListener.noop(),
            DescriptionSummarizer.withoutLlm(),
            SourceIdLimits.DEFAULT_MAX_SOURCE_IDS,
            SourceIdLimits.DEFAULT_MAX_SOURCE_IDS,
            SourceIdLimits.Method.KEEP,
            FilePathLimits.DEFAULT_MAX_FILE_PATHS,
            KnowledgeExtractor.DEFAULT_MAX_EXTRACTION_RECORDS,
            KnowledgeExtractor.DEFAULT_MAX_EXTRACTION_ENTITIES,
            null,
            true,
            OntologyExtractionOverlay.empty(),
            ontology,
            WORKSPACE
        );
    }

    private static ChatModel extraction(String json) {
        return request -> json;
    }

    private static Ontology ontology(String... relationTypes) {
        var entityType = new OntologyEntityType("organization", null, List.of(), null, List.of(), false);
        var relations = java.util.Arrays.stream(relationTypes)
            .map(label -> new OntologyRelationType(
                label,
                null,
                List.of(),
                List.of(),
                null,
                new OntologyRelationContract(
                    Directionality.DIRECTED, null, List.of(), List.of(), null, DOCUMENT_SCOPED, null
                )
            ))
            .toList();
        return new Ontology(List.of(entityType), relations, null, Map.of());
    }

    private static DocumentValidity documentValidity() {
        return new DocumentValidity(
            WORKSPACE,
            DOCUMENT,
            null,
            null,
            DocumentType.REGULATION,
            null,
            null,
            null,
            null,
            null,
            null,
            List.of(new TimeInterval(IN_FORCE_FROM, IN_FORCE_TO, TimePrecision.DAY)),
            TimePrecision.DAY,
            "UTC",
            false,
            DocumentStatus.EFFECTIVE,
            0L,
            null,
            null,
            List.of(),
            null
        );
    }
}
