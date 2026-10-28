package io.github.lightrag.query;

import io.github.lightrag.api.QueryRequest;
import io.github.lightrag.storage.StorageProvider;
import io.github.lightrag.temporal.DocumentSelection;
import io.github.lightrag.temporal.DocumentStatusFilter;
import io.github.lightrag.temporal.DocumentValidityStore;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalGraphView;
import io.github.lightrag.temporal.TemporalQuerySpec;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.TimeUnknownPolicy;
import io.github.lightrag.types.ScoredChunk;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Shared plumbing for query paths that must honor {@link TemporalQuerySpec}. An active spec is
 * never silently dropped: a backend that cannot answer it fails with {@code TEMPORAL_UNSUPPORTED}.
 */
final class TemporalQuerySupport {
    private static final int DOCUMENT_PAGE_SIZE = 500;
    private static final int MAX_DOCUMENTS = 100_000;

    private TemporalQuerySupport() {
    }

    static boolean isActive(QueryRequest request) {
        return !Objects.requireNonNull(request, "request").temporal().disablesAllFilters();
    }

    static TemporalGraphView graphView(StorageProvider provider, String workspaceId, String operation) {
        var workspace = requireWorkspace(workspaceId, operation);
        return Objects.requireNonNull(provider.temporalGraphView(workspace), "temporalGraphView");
    }

    static String requireWorkspace(String workspaceId, String operation) {
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
                operation + " requires a single workspace; workspace-set queries cannot honor a temporal filter"
            );
        }
        return workspaceId.strip();
    }

    /**
     * Keeps chunks whose document is selected by the spec. Documents without validity metadata
     * follow {@code timeUnknownPolicy}: {@code INCLUDE} keeps them, anything else drops them.
     */
    static List<ScoredChunk> filterChunksByDocumentValidity(
        StorageProvider provider,
        String workspaceId,
        TemporalQuerySpec spec,
        List<ScoredChunk> chunks
    ) {
        if (spec.disablesAllFilters() || chunks.isEmpty()) {
            return chunks;
        }
        var workspace = requireWorkspace(workspaceId, "document validity filtering");
        var store = Objects.requireNonNull(provider.documentValidityStore(), "documentValidityStore");
        var allowed = allowedDocumentIds(store, workspace, spec);
        if (allowed == null) {
            return chunks;
        }
        Map<String, Boolean> hasValidity = new HashMap<>();
        Instant knownAsOf = spec.effectiveKnownAsOf(Instant.now());
        return chunks.stream()
            .filter(chunk -> {
                var documentId = chunk.chunk().documentId();
                if (allowed.documentIds().contains(documentId)) {
                    return true;
                }
                if (spec.timeUnknownPolicy() != TimeUnknownPolicy.INCLUDE) {
                    return false;
                }
                if (!allowed.complete()) {
                    return true;
                }
                return !hasValidity.computeIfAbsent(
                    documentId,
                    id -> store.findAsOf(workspace, id, knownAsOf).isPresent()
                );
            })
            .toList();
    }

    static ResolvedDocumentSelection allowedDocumentIds(
        DocumentValidityStore store,
        String workspaceId,
        TemporalQuerySpec spec
    ) {
        Instant now = Instant.now();
        Instant knownAsOf = spec.effectiveKnownAsOf(now);
        var selected = new LinkedHashSet<String>();
        if (spec.documentSelection() == DocumentSelection.LATEST_IN_FORCE) {
            var page = store.findLatestInForce(
                workspaceId,
                spec.documentTypes(),
                spec.effectiveAsOf(now),
                knownAsOf,
                spec.documentScope(),
                pageLimit(spec)
            );
            page.items().forEach(document -> selected.add(document.documentId()));
            return new ResolvedDocumentSelection(selected, page.complete() && !page.hasMore());
        }
        if (spec.isPointQuery()) {
            boolean complete = collectInForceAt(store, workspaceId, spec, knownAsOf, selected);
            return new ResolvedDocumentSelection(selected, complete);
        }
        if (spec.hasRange()) {
            boolean complete = collectOverlapping(store, workspaceId, spec, knownAsOf, selected);
            return new ResolvedDocumentSelection(selected, complete);
        }
        if (spec.documentStatusFilter() != DocumentStatusFilter.ANY) {
            boolean complete = collectByStatus(store, workspaceId, spec, knownAsOf, selected);
            return new ResolvedDocumentSelection(selected, complete);
        }
        return null;
    }

    private static boolean collectInForceAt(
        DocumentValidityStore store,
        String workspaceId,
        TemporalQuerySpec spec,
        Instant knownAsOf,
        Set<String> selected
    ) {
        String cursor = null;
        Set<String> visited = new LinkedHashSet<>();
        while (true) {
            var page = store.findInForceAt(
                workspaceId,
                spec.documentTypes(),
                spec.effectiveAsOf(Instant.now()),
                knownAsOf,
                spec.documentScope(),
                cursor,
                pageLimit(spec)
            );
            page.items().forEach(document -> selected.add(document.documentId()));
            if (selected.size() > MAX_DOCUMENTS) {
                return false;
            }
            if (!page.complete()) {
                return false;
            }
            if (!page.hasMore()) {
                return true;
            }
            if (page.nextCursor() == null || !visited.add(page.nextCursor())) {
                return false;
            }
            cursor = page.nextCursor();
        }
    }

    private static boolean collectOverlapping(
        DocumentValidityStore store,
        String workspaceId,
        TemporalQuerySpec spec,
        Instant knownAsOf,
        Set<String> selected
    ) {
        String cursor = null;
        Set<String> visited = new LinkedHashSet<>();
        while (true) {
            var page = store.findOverlapping(
                workspaceId,
                spec.documentTypes(),
                new TimeInterval(spec.from(), spec.to(), TimePrecision.UNKNOWN),
                knownAsOf,
                spec.documentScope(),
                cursor,
                pageLimit(spec)
            );
            page.items().forEach(document -> selected.add(document.documentId()));
            if (selected.size() > MAX_DOCUMENTS) {
                return false;
            }
            if (!page.complete()) {
                return false;
            }
            if (!page.hasMore()) {
                return true;
            }
            if (page.nextCursor() == null || !visited.add(page.nextCursor())) {
                return false;
            }
            cursor = page.nextCursor();
        }
    }

    private static boolean collectByStatus(
        DocumentValidityStore store,
        String workspaceId,
        TemporalQuerySpec spec,
        Instant knownAsOf,
        Set<String> selected
    ) {
        String cursor = null;
        Set<String> visited = new LinkedHashSet<>();
        while (true) {
            var page = store.findByWorkspace(
                workspaceId,
                spec.documentStatusFilter(),
                knownAsOf,
                cursor,
                pageLimit(spec)
            );
            page.items().forEach(document -> selected.add(document.documentId()));
            if (selected.size() > MAX_DOCUMENTS) {
                return false;
            }
            if (!page.complete()) {
                return false;
            }
            if (!page.hasMore()) {
                return true;
            }
            if (page.nextCursor() == null || !visited.add(page.nextCursor())) {
                return false;
            }
            cursor = page.nextCursor();
        }
    }

    static io.github.lightrag.types.Relation toRelation(TemporalGraphView.EdgeTemporalView edge,
        io.github.lightrag.storage.GraphStore.RelationRecord record
    ) {
        return toRelation(edge, record, null);
    }

    static io.github.lightrag.types.Relation toRelation(TemporalGraphView.EdgeTemporalView edge,
        io.github.lightrag.storage.GraphStore.RelationRecord record,
        String fallbackDescription
    ) {
        String sourceIds = io.github.lightrag.indexing.RelationCanonicalizer.joinValues(edge.sources().stream()
            .map(TemporalGraphView.EdgeSourceRef::sourceChunkId).filter(id -> id != null && !id.isBlank())
            .distinct().toList());
        String description = record != null
            ? record.description()
            : (fallbackDescription == null ? "" : fallbackDescription);
        return new io.github.lightrag.types.Relation(edge.edgeId(), edge.srcId(), edge.tgtId(), edge.relationType(),
            description, edge.weight(), sourceIds, "",
            Map.of("temporal.relationType", edge.relationType(), "temporal.status", edge.status().name(),
                "temporal.assertionIds", edge.assertionIds()));
    }

    static List<io.github.lightrag.types.EdgeTemporalEvidence> mergeEvidence(
        List<io.github.lightrag.types.EdgeTemporalEvidence> left,
        List<io.github.lightrag.types.EdgeTemporalEvidence> right
    ) {
        var merged = new LinkedHashSet<>(left);
        merged.addAll(right);
        return List.copyOf(merged);
    }

    static List<ScoredChunk> selectFactChunks(StorageProvider provider, String workspaceId,
        QueryRequest query, List<io.github.lightrag.types.ScoredRelation> relations, List<Double> vector
    ) {
        var scores = new java.util.LinkedHashMap<String, Double>();
        var evidence = new java.util.LinkedHashMap<String, List<io.github.lightrag.types.EdgeTemporalEvidence>>();
        for (var relation : relations) {
            for (var edge : relation.evidence()) {
                for (var source : edge.sources()) {
                    if (source.sourceChunkId() != null && !source.sourceChunkId().isBlank()) {
                        scores.merge(source.sourceChunkId(), relation.score(), Math::max);
                        evidence.merge(source.sourceChunkId(), List.of(edge), TemporalQuerySupport::mergeEvidence);
                    }
                }
            }
        }
        var loaded = provider.chunkStore().loadAll(List.copyOf(scores.keySet()));
        var candidates = new java.util.ArrayList<ScoredChunk>();
        for (var id : scores.keySet()) {
            var chunk = loaded.get(id);
            if (chunk != null) {
                candidates.add(new ScoredChunk(id, new io.github.lightrag.types.Chunk(id, chunk.documentId(),
                    chunk.text(), chunk.tokenCount(), chunk.order(), chunk.metadata()), scores.get(id), evidence.get(id)));
            }
        }
        var accepted = QueryMetadataFilterSupport.filterChunks(query,
            filterChunksByDocumentValidity(provider, workspaceId, query.temporal(), candidates));
        var acceptedById = accepted.stream().collect(java.util.stream.Collectors.toMap(ScoredChunk::chunkId,
            java.util.function.Function.identity()));
        var groups = relations.stream().map(relation -> new KgChunkSelector.Group(relation.relationId(),
            relation.evidence().stream().flatMap(edge -> edge.sources().stream())
                .map(TemporalGraphView.EdgeSourceRef::sourceChunkId).filter(acceptedById::containsKey)
                .distinct().toList(), relation.score())).toList();
        var selection = KgChunkSelector.select(query.chunkPickMethod(), query.relatedChunkNumber(), groups,
            () -> vector, new VectorStoreChunkVectorRanker(provider.vectorStore()));
        return selection.chunkIds().stream().map(acceptedById::get).filter(Objects::nonNull).toList();
    }

    static List<ScoredChunk> expandAndFilter(StorageProvider provider, String workspaceId,
        QueryRequest query, MetadataFilterPlan plan, List<ScoredChunk> chunks, ParentChunkExpander expander
    ) {
        var accepted = QueryMetadataFilterSupport.filterChunks(plan,
            filterChunksByDocumentValidity(provider, workspaceId, query.temporal(), chunks));
        var expanded = expander.expand(accepted.stream().limit(query.chunkTopK()).toList(), query.chunkTopK());
        return QueryMetadataFilterSupport.filterChunks(plan,
            filterChunksByDocumentValidity(provider, workspaceId, query.temporal(), expanded));
    }

    enum DocumentDecision { ALLOW, DENY, UNKNOWN }

    record ResolvedDocumentSelection(Set<String> documentIds, boolean complete) {
        ResolvedDocumentSelection {
            documentIds = Set.copyOf(documentIds);
        }

        DocumentDecision allows(String documentId) {
            return documentIds.contains(documentId) ? DocumentDecision.ALLOW
                : complete ? DocumentDecision.DENY : DocumentDecision.UNKNOWN;
        }
    }

    private static int pageLimit(TemporalQuerySpec spec) {
        return spec.documentTopK() > 0 ? Math.min(spec.documentTopK(), MAX_DOCUMENTS) : DOCUMENT_PAGE_SIZE;
    }
}
