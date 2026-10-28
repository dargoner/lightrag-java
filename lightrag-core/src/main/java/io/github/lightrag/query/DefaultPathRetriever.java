package io.github.lightrag.query;

import io.github.lightrag.api.QueryRequest;
import io.github.lightrag.storage.GraphStore;
import io.github.lightrag.temporal.Direction;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalGraphView;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.types.QueryContext;
import io.github.lightrag.types.reasoning.PathRetrievalResult;
import io.github.lightrag.types.reasoning.RelationEndpoint;
import io.github.lightrag.types.reasoning.ReasoningPath;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

public final class DefaultPathRetriever implements PathRetriever {
    private final GraphStore graphStore;
    private final int perHopExpansionLimit;
    private final java.util.function.Supplier<TemporalGraphView> temporalViewSupplier;
    private final String workspaceId;

    public DefaultPathRetriever(GraphStore graphStore, int perHopExpansionLimit) {
        this(graphStore, perHopExpansionLimit, null, null);
    }

    /**
     * @param temporalViewSupplier supplies the temporal view on demand so non-temporal queries
     *                             never touch a backend that does not implement it; {@code null}
     *                             makes temporal multi-hop fail loudly
     * @param workspaceId           single workspace scope backing the supplied view
     */
    public DefaultPathRetriever(
        GraphStore graphStore,
        int perHopExpansionLimit,
        java.util.function.Supplier<TemporalGraphView> temporalViewSupplier,
        String workspaceId
    ) {
        this.graphStore = Objects.requireNonNull(graphStore, "graphStore");
        if (perHopExpansionLimit <= 0) {
            throw new IllegalArgumentException("perHopExpansionLimit must be positive");
        }
        this.perHopExpansionLimit = perHopExpansionLimit;
        this.temporalViewSupplier = temporalViewSupplier;
        this.workspaceId = workspaceId == null || workspaceId.isBlank() ? null : workspaceId.strip();
    }

    @Override
    public PathRetrievalResult retrieve(QueryRequest request, QueryContext seedContext) {
        Objects.requireNonNull(request, "request");
        var context = Objects.requireNonNull(seedContext, "seedContext");
        var paths = new LinkedHashMap<String, ReasoningPath>();
        int seedLimit = Math.max(1, request.pathTopK());
        for (int index = 0; index < Math.min(seedLimit, context.matchedEntities().size()); index++) {
            var seed = context.matchedEntities().get(index);
            expand(
                request,
                seed.entityId(),
                request.maxHop(),
                List.of(seed.entityId()),
                List.of(),
                new LinkedHashSet<>(),
                List.of(),
                paths
            );
        }
        return new PathRetrievalResult(context.matchedEntities(), context.matchedRelations(), List.copyOf(paths.values()));
    }

    private void expand(
        QueryRequest request,
        String currentEntityId,
        int remainingHop,
        List<String> entityIds,
        List<RelationEndpoint> relationEndpoints,
        LinkedHashSet<String> chunkIds,
        List<io.github.lightrag.types.EdgeTemporalEvidence> edges,
        Map<String, ReasoningPath> paths
    ) {
        if (remainingHop <= 0) {
            return;
        }
        var expansions = TemporalQuerySupport.isActive(request)
            ? temporalExpansions(request, currentEntityId)
            : staticExpansions(currentEntityId);
        int accepted = 0;
        for (var expansion : expansions) {
            if (accepted >= perHopExpansionLimit) {
                break;
            }
            var relationEndpoint = new RelationEndpoint(expansion.srcId(), expansion.tgtId());
            if (entityIds.contains(expansion.nextEntityId()) || relationEndpoints.contains(relationEndpoint)) {
                continue;
            }
            var nextEntityIds = new ArrayList<>(entityIds);
            nextEntityIds.add(expansion.nextEntityId());
            var nextRelationEndpoints = new ArrayList<>(relationEndpoints);
            nextRelationEndpoints.add(relationEndpoint);
            var nextChunkIds = new LinkedHashSet<>(chunkIds);
            nextChunkIds.addAll(expansion.sourceChunkIds());
            var nextEdges = TemporalQuerySupport.mergeEvidence(edges, expansion.edges());
            var path = new ReasoningPath(
                List.copyOf(nextEntityIds),
                List.copyOf(nextRelationEndpoints),
                List.copyOf(nextChunkIds),
                nextRelationEndpoints.size(),
                0.0d,
                nextEdges
            );
            paths.putIfAbsent(pathKey(path), path);
            accepted++;
            expand(
                request,
                expansion.nextEntityId(),
                remainingHop - 1,
                nextEntityIds,
                nextRelationEndpoints,
                nextChunkIds,
                nextEdges,
                paths
            );
        }
    }

    private List<HopExpansion> staticExpansions(String currentEntityId) {
        var expansions = new ArrayList<HopExpansion>();
        for (var relation : graphStore.findRelations(currentEntityId)) {
            String nextEntityId = currentEntityId.equals(relation.srcId())
                ? relation.tgtId()
                : relation.srcId();
            expansions.add(new HopExpansion(
                relation.srcId(),
                relation.tgtId(),
                nextEntityId,
                relation.sourceChunkIds(),
                List.of()
            ));
        }
        return expansions;
    }

    private List<HopExpansion> temporalExpansions(QueryRequest request, String currentEntityId) {
        var temporalView = temporalViewSupplier == null ? null : temporalViewSupplier.get();
        if (temporalView == null) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
                "multi-hop traversal requires a temporal graph view"
            );
        }
        var workspace = TemporalQuerySupport.requireWorkspace(workspaceId, "multi-hop traversal");
        var spec = request.temporal();
        var page = temporalView.neighbors(
            workspace,
            currentEntityId,
            Direction.BOTH,
            null,
            spec,
            perHopExpansionLimit,
            null
        );
        var expansions = new ArrayList<HopExpansion>(page.edges().size());
        for (var edge : page.edges()) {
            var nextEntityId = currentEntityId.equals(edge.srcId()) ? edge.tgtId() : edge.srcId();
            expansions.add(new HopExpansion(
                edge.srcId(),
                edge.tgtId(),
                nextEntityId,
                edge.sources().stream().map(TemporalGraphView.EdgeSourceRef::sourceChunkId)
                    .filter(id -> id != null && !id.isBlank()).distinct().toList(),
                List.of(io.github.lightrag.types.EdgeTemporalEvidence.from(edge))
            ));
        }
        return expansions;
    }

    private record HopExpansion(
        String srcId,
        String tgtId,
        String nextEntityId,
        List<String> sourceChunkIds,
        List<io.github.lightrag.types.EdgeTemporalEvidence> edges
    ) {
    }

    private static String pathKey(ReasoningPath path) {
        return String.join("->", path.entityIds()) + "|" + path.edges().stream()
            .map(io.github.lightrag.types.EdgeTemporalEvidence::edgeId).collect(Collectors.joining(","));
    }
}
