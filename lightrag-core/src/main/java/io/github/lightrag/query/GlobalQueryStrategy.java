package io.github.lightrag.query;

import io.github.lightrag.api.QueryRequest;
import io.github.lightrag.model.EmbeddingModel;
import io.github.lightrag.model.TokenCounter;
import io.github.lightrag.storage.ChunkStore;
import io.github.lightrag.storage.GraphStore;
import io.github.lightrag.storage.OneShotRetrievalStore;
import io.github.lightrag.storage.StorageProvider;
import io.github.lightrag.temporal.TemporalPairResolutionLimits;
import io.github.lightrag.temporal.TemporalQuerySpec;
import io.github.lightrag.text.QueryLogSignatures;
import io.github.lightrag.types.Chunk;
import io.github.lightrag.types.Entity;
import io.github.lightrag.types.QueryContext;
import io.github.lightrag.types.Relation;
import io.github.lightrag.types.ScoredChunk;
import io.github.lightrag.types.ScoredEntity;
import io.github.lightrag.types.ScoredRelation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class GlobalQueryStrategy implements QueryStrategy {
    private static final Logger log = LoggerFactory.getLogger(GlobalQueryStrategy.class);
    private static final String RELATION_NAMESPACE = "relations";

    private final EmbeddingModel embeddingModel;
    private final StorageProvider storageProvider;
    private final ContextAssembler contextAssembler;
    private final ParentChunkExpander parentChunkExpander;
    private final QueryBudgeting budgeting;
    private final String workspaceId;

    public GlobalQueryStrategy(
        EmbeddingModel embeddingModel,
        StorageProvider storageProvider,
        ContextAssembler contextAssembler,
        TokenCounter tokenCounter
    ) {
        this(embeddingModel, storageProvider, contextAssembler, tokenCounter, null);
    }

    public GlobalQueryStrategy(
        EmbeddingModel embeddingModel,
        StorageProvider storageProvider,
        ContextAssembler contextAssembler,
        TokenCounter tokenCounter,
        String workspaceId
    ) {
        this.embeddingModel = Objects.requireNonNull(embeddingModel, "embeddingModel");
        this.storageProvider = Objects.requireNonNull(storageProvider, "storageProvider");
        this.contextAssembler = Objects.requireNonNull(contextAssembler, "contextAssembler");
        this.parentChunkExpander = new ParentChunkExpander(storageProvider.chunkStore());
        this.budgeting = new QueryBudgeting(tokenCounter);
        this.workspaceId = workspaceId == null || workspaceId.isBlank() ? null : workspaceId.strip();
    }

    @Override
    public QueryContext retrieve(QueryRequest request) {
        var query = Objects.requireNonNull(request, "request");
        var startedAt = System.nanoTime();
        var metadataPlan = QueryMetadataFilterSupport.buildPlan(query);
        var embeddingText = embeddingText(query);
        if (embeddingText == null) {
            return emptyContext();
        }
        var embedStartedAt = System.nanoTime();
        var queryVector = embeddingModel.embedAll(List.of(embeddingText)).get(0);
        var embedMs = elapsedMillis(embedStartedAt);
        var relationScores = new LinkedHashMap<String, Double>();
        var vectorSearchStartedAt = System.nanoTime();
        var relationMatches = VectorSearches.search(
            storageProvider.vectorStore(),
            RELATION_NAMESPACE,
            queryVector,
            query.query(),
            query.hlKeywords(),
            QueryMetadataFilterSupport.toVectorFilter(metadataPlan),
            query.topK()
        );
        for (var match : relationMatches) {
            relationScores.merge(match.id(), match.score(), Math::max);
        }
        var vectorSearchMs = elapsedMillis(vectorSearchStartedAt);

        var graphStartedAt = System.nanoTime();
        var retrieval = retrieveGlobal(query, relationMatches, relationScores);
        var matchedRelations = budgeting.limitRelations(retrieval.result().relations(), query.maxRelationTokens());
        var matchedEntities = budgeting.limitEntities(retrieval.result().entities(), query.maxEntityTokens());
        var graphMs = elapsedMillis(graphStartedAt);
        var chunkStartedAt = System.nanoTime();
        var chunkCandidates = retrieval.result().chunks().isEmpty()
            ? selectKgChunks(matchedRelations, query, queryVector)
            : retainChunks(retrieval.result().chunks(), matchedRelations);
        var matchedChunks = TemporalQuerySupport.expandAndFilter(storageProvider, workspaceId, query,
            metadataPlan, chunkCandidates, parentChunkExpander);
        var chunkMs = elapsedMillis(chunkStartedAt);

        var context = new QueryContext(
            matchedEntities,
            matchedRelations,
            matchedChunks,
            ""
        );
        var assembleStartedAt = System.nanoTime();
        var assembledContext = contextAssembler.assemble(context);
        var assembleMs = elapsedMillis(assembleStartedAt);
        var elapsedMs = elapsedMillis(startedAt);
        log.info(
            "LightRAG global retrieve completed: mode={}, querySignature={}, embeddingTextSignature={}, hlKeywordCount={}, topK={}, chunkTopK={}, oneShot={}, embedMs={}, vectorSearchMs={}, graphMs={}, chunkMs={}, assembleMs={}, elapsedMs={}, entityCount={}, relationCount={}, chunkCount={}",
            query.mode(),
            QueryLogSignatures.of(query.query()),
            QueryLogSignatures.of(embeddingText),
            QueryLogSignatures.count(query.hlKeywords()),
            query.topK(),
            query.chunkTopK(),
            retrieval.oneShotUsed(),
            embedMs,
            vectorSearchMs,
            graphMs,
            chunkMs,
            assembleMs,
            elapsedMs,
            matchedEntities.size(),
            matchedRelations.size(),
            matchedChunks.size()
        );
        return new QueryContext(
            context.matchedEntities(),
            context.matchedRelations(),
            context.matchedChunks(),
            assembledContext
        );
    }

    private GlobalRetrieval retrieveGlobal(
        QueryRequest query,
        List<io.github.lightrag.storage.VectorStore.VectorMatch> relationMatches,
        LinkedHashMap<String, Double> relationScores
    ) {
        var temporal = query.temporal();
        var temporalActive = !temporal.disablesAllFilters();
        if (storageProvider instanceof OneShotRetrievalStore oneShotRetrievalStore) {
            if (!temporalActive) {
                return new GlobalRetrieval(oneShotRetrievalStore.retrieveGlobal(relationMatches), true);
            }
        }
        if (temporalActive) {
            return new GlobalRetrieval(retrieveTemporalGlobal(query, temporal, relationScores), false);
        }

        var matchedRelations = storageProvider.graphStore().loadRelations(List.copyOf(relationScores.keySet())).stream()
            .map(relation -> new ScoredRelation(relation.id(), toRelation(relation), relationScores.getOrDefault(relation.id(), 0.0d)))
            .sorted(scoreOrder(ScoredRelation::score, ScoredRelation::relationId))
            .toList();

        var entityScores = new LinkedHashMap<String, Double>();
        for (var relation : matchedRelations) {
            entityScores.merge(relation.relation().srcId(), relation.score(), Math::max);
            entityScores.merge(relation.relation().tgtId(), relation.score(), Math::max);
        }

        var matchedEntities = storageProvider.graphStore().loadEntities(List.copyOf(entityScores.keySet())).stream()
            .map(entity -> new ScoredEntity(entity.id(), toEntity(entity), entityScores.getOrDefault(entity.id(), 0.0d)))
            .sorted(scoreOrder(ScoredEntity::score, ScoredEntity::entityId))
            .toList();
        return new GlobalRetrieval(new OneShotRetrievalStore.GlobalRetrievalResult(matchedEntities, matchedRelations, List.of()), false);
    }

    /**
     * Resolves vector-recalled ordinary relation hits to the predicate-level temporal edges of the
     * same entity pair, then loads their graph records. Ordinary relation ids are endpoint-only and
     * aggregating, so they are never treated as temporal edge ids nor recomputed into them: the
     * pair is resolved through the workspace- and spec-constrained view, which also applies the
     * temporal filter and reports an incomplete scan instead of an empty page. Edges that only
     * exist in the assertion layer are emitted from the view itself.
     */
    private OneShotRetrievalStore.GlobalRetrievalResult retrieveTemporalGlobal(
        QueryRequest query,
        TemporalQuerySpec spec,
        LinkedHashMap<String, Double> relationScores
    ) {
        var workspace = TemporalQuerySupport.requireWorkspace(workspaceId, "global query");
        var view = TemporalQuerySupport.graphView(storageProvider, workspace, "global query");
        var hitRecords = storageProvider.graphStore().loadRelations(List.copyOf(relationScores.keySet())).stream()
            .collect(java.util.stream.Collectors.toMap(GraphStore.RelationRecord::id, record -> record, (left, right) -> left));
        var resolver = new TemporalRelationSeedResolver(
            view, workspace, spec, TemporalPairResolutionLimits.defaults()
        );
        var resolvedSeeds = resolver.resolve(relationScores, hitRecords);
        if (!resolver.diagnostics().isEmpty()) {
            log.debug(
                "temporal_relation_seed_event=diagnostics workspaceId={} diagnostics={}",
                workspace,
                resolver.diagnostics()
            );
        }
        var edgeIds = resolvedSeeds.keySet().stream().toList();
        var recordsById = storageProvider.graphStore().loadRelations(edgeIds).stream()
            .collect(java.util.stream.Collectors.toMap(GraphStore.RelationRecord::id, record -> record, (left, right) -> left));
        var entityScores = new LinkedHashMap<String, Double>();
        var matchedRelations = resolvedSeeds.values().stream()
            .map(seed -> {
                var edge = seed.edge();
                entityScores.merge(edge.srcId(), seed.score(), Math::max);
                entityScores.merge(edge.tgtId(), seed.score(), Math::max);
                var relation = TemporalQuerySupport.toRelation(
                    edge, recordsById.get(edge.edgeId()), seed.description()
                );
                return new ScoredRelation(edge.edgeId(), relation, seed.score(),
                    List.of(io.github.lightrag.types.EdgeTemporalEvidence.from(edge)));
            })
            .sorted(scoreOrder(ScoredRelation::score, ScoredRelation::relationId))
            .toList();
        var matchedEntities = storageProvider.graphStore().loadEntities(List.copyOf(entityScores.keySet())).stream()
            .map(entity -> new ScoredEntity(entity.id(), toEntity(entity), entityScores.getOrDefault(entity.id(), 0.0d)))
            .sorted(scoreOrder(ScoredEntity::score, ScoredEntity::entityId))
            .toList();
        return new OneShotRetrievalStore.GlobalRetrievalResult(matchedEntities, matchedRelations, List.of());
    }

    private record GlobalRetrieval(OneShotRetrievalStore.GlobalRetrievalResult result, boolean oneShotUsed) {
    }

    /**
     * Picks KG-related chunks through {@link KgChunkSelector} (upstream
     * {@code _find_related_text_unit_from_entities}) instead of unioning every source
     * chunk of the matched relations. Upstream's relation path also excludes chunks
     * already delivered by the entity path; Java retrieves entities and relations in
     * separate strategies, so there is nothing to exclude here. Selected ids are loaded
     * with a single batch call and emitted in selection order.
     */
    private List<ScoredChunk> selectKgChunks(
        List<ScoredRelation> matchedRelations,
        QueryRequest query,
        List<Double> queryVector
    ) {
        if (TemporalQuerySupport.isActive(query)) {
            return TemporalQuerySupport.selectFactChunks(storageProvider, workspaceId, query, matchedRelations, queryVector);
        }
        var selection = KgChunkSelector.select(
            query.chunkPickMethod(),
            query.relatedChunkNumber(),
            matchedRelations.stream()
                .map(relation -> new KgChunkSelector.Group(relation.relationId(), relation.relation().sourceChunkIds(), relation.score()))
                .toList(),
            () -> queryVector,
            new VectorStoreChunkVectorRanker(storageProvider.vectorStore())
        );
        log.info(
            "LightRAG global KG chunk selection: requestedMethod={}, method={}, relatedChunkNumber={}, selected={}, candidates={}, frequencyTotal={}",
            query.chunkPickMethod(),
            selection.method(),
            query.relatedChunkNumber(),
            selection.chunkIds().size(),
            selection.frequency().size(),
            selection.frequencyTotal()
        );
        var chunkScores = new LinkedHashMap<String, Double>();
        for (var relation : matchedRelations) {
            for (var chunkId : relation.relation().sourceChunkIds()) {
                chunkScores.merge(chunkId, relation.score(), Math::max);
            }
        }
        return loadChunksInOrder(selection.chunkIds(), chunkScores);
    }

    private List<ScoredChunk> loadChunksInOrder(List<String> chunkIds, Map<String, Double> scoreByChunkId) {
        if (chunkIds.isEmpty()) {
            return List.of();
        }
        var chunksById = storageProvider.chunkStore().loadAll(chunkIds);
        var ordered = new ArrayList<ScoredChunk>(chunkIds.size());
        for (var chunkId : chunkIds) {
            var chunk = chunksById.get(chunkId);
            if (chunk != null) {
                ordered.add(new ScoredChunk(chunkId, toChunk(chunk), scoreByChunkId.getOrDefault(chunkId, 0.0d)));
            }
        }
        return List.copyOf(ordered);
    }

    private static List<ScoredChunk> retainChunks(List<ScoredChunk> chunks, List<ScoredRelation> matchedRelations) {
        var chunkIds = new java.util.LinkedHashSet<String>();
        for (var relation : matchedRelations) {
            chunkIds.addAll(relation.relation().sourceChunkIds());
        }
        return chunks.stream()
            .filter(chunk -> chunkIds.contains(chunk.chunkId()))
            .toList();
    }

    private static Entity toEntity(GraphStore.EntityRecord entity) {
        return new Entity(
            entity.id(),
            entity.name(),
            entity.type(),
            entity.description(),
            entity.aliases(),
            entity.sourceChunkIds(),
            entity.filePath(),
            entity.attributes()
        );
    }

    private static Relation toRelation(GraphStore.RelationRecord relation) {
        return new Relation(
            relation.id(),
            relation.srcId(),
            relation.tgtId(),
            relation.keywords(),
            relation.description(),
            relation.weight(),
            relation.sourceId(),
            relation.filePath(),
            relation.attributes()
        );
    }

    private static Chunk toChunk(ChunkStore.ChunkRecord chunk) {
        return new Chunk(
            chunk.id(),
            chunk.documentId(),
            chunk.text(),
            chunk.tokenCount(),
            chunk.order(),
            chunk.metadata()
        );
    }

    private QueryContext emptyContext() {
        var context = new QueryContext(List.of(), List.of(), List.of(), "");
        return new QueryContext(
            context.matchedEntities(),
            context.matchedRelations(),
            context.matchedChunks(),
            contextAssembler.assemble(context)
        );
    }

    private static String embeddingText(QueryRequest request) {
        if (!request.hlKeywords().isEmpty()) {
            return String.join(", ", request.hlKeywords());
        }
        if ((request.mode() == io.github.lightrag.api.QueryMode.HYBRID
            || request.mode() == io.github.lightrag.api.QueryMode.MIX)
            && !request.llKeywords().isEmpty()) {
            return null;
        }
        return request.query();
    }

    private static <T> Comparator<T> scoreOrder(
        java.util.function.ToDoubleFunction<T> scoreExtractor,
        java.util.function.Function<T, String> idExtractor
    ) {
        return Comparator.comparingDouble(scoreExtractor).reversed().thenComparing(idExtractor);
    }

    private static long elapsedMillis(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000L;
    }
}
