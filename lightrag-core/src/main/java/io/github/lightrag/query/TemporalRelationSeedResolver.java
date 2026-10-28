package io.github.lightrag.query;

import io.github.lightrag.storage.GraphStore;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalGraphView;
import io.github.lightrag.temporal.TemporalPairResolutionLimits;
import io.github.lightrag.temporal.TemporalQuerySpec;
import io.github.lightrag.temporal.TemporalResolutionBudget;
import io.github.lightrag.temporal.TemporalValidationException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Resolves vector-recalled ordinary relation hits (endpoint-only ids) to the predicate-level
 * temporal edges of the same entity pair.
 *
 * <p>One instance belongs to one query: a pair is scanned once and cached, and every pair shares
 * the request-wide physical-read budget. A stale seed is skipped and reported instead of failing
 * the query silently; an incomplete pair scan fails instead of yielding a partial edge set.
 */
final class TemporalRelationSeedResolver {

    static final String REASON_SEED_STALE = "relation_seed_stale";
    static final String REASON_PAIR_SCAN_INCOMPLETE = "relation_pair_scan_incomplete";

    record ResolvedEdgeSeed(TemporalGraphView.EdgeTemporalView edge, double score, String description) {}

    private final TemporalGraphView view;
    private final String workspaceId;
    private final TemporalQuerySpec spec;
    private final TemporalResolutionBudget budget;
    private final Map<PairKey, List<TemporalGraphView.EdgeTemporalView>> pairCache = new LinkedHashMap<>();
    private final List<String> diagnostics = new ArrayList<>();

    TemporalRelationSeedResolver(
        TemporalGraphView view,
        String workspaceId,
        TemporalQuerySpec spec,
        TemporalPairResolutionLimits limits
    ) {
        this.view = Objects.requireNonNull(view, "view");
        this.workspaceId = Objects.requireNonNull(workspaceId, "workspaceId");
        this.spec = spec == null ? TemporalQuerySpec.none() : spec;
        this.budget = new TemporalResolutionBudget(Objects.requireNonNull(limits, "limits"));
    }

    List<String> diagnostics() {
        return List.copyOf(diagnostics);
    }

    /**
     * Returns one seed per temporal edge id. Scores take the maximum over every ordinary seed that
     * resolves to the edge; repeated seeds never add score.
     */
    Map<String, ResolvedEdgeSeed> resolve(
        Map<String, Double> relationScores,
        Map<String, GraphStore.RelationRecord> recordsById
    ) {
        Map<PairKey, Double> pairScores = new LinkedHashMap<>();
        Map<PairKey, GraphStore.RelationRecord> pairDescriptions = new LinkedHashMap<>();
        for (var entry : relationScores.entrySet()) {
            GraphStore.RelationRecord record = recordsById.get(entry.getKey());
            if (record == null) {
                diagnostics.add(REASON_SEED_STALE);
                continue;
            }
            PairKey pair = PairKey.of(workspaceId, record.srcId(), record.tgtId());
            pairScores.merge(pair, entry.getValue(), Math::max);
            pairDescriptions.merge(
                pair,
                record,
                (left, right) -> left.description().length() >= right.description().length() ? left : right
            );
        }

        Map<EdgeKey, ResolvedEdgeSeed> resolved = new LinkedHashMap<>();
        for (var entry : pairScores.entrySet()) {
            PairKey pair = entry.getKey();
            double score = entry.getValue();
            GraphStore.RelationRecord seed = pairDescriptions.get(pair);
            for (TemporalGraphView.EdgeTemporalView edge : edgesOf(pair)) {
                if (!pair.matches(edge)) {
                    throw new TemporalValidationException(
                        TemporalDiagnostics.TEMPORAL_SCAN_INCOMPLETE,
                        "pair resolution returned an edge for another entity pair"
                    );
                }
                EdgeKey key = new EdgeKey(workspaceId, edge.edgeId());
                ResolvedEdgeSeed existing = resolved.get(key);
                if (existing == null || score > existing.score()) {
                    resolved.put(key, new ResolvedEdgeSeed(
                        edge, score, seed == null ? "" : seed.description()
                    ));
                }
            }
        }
        Map<String, ResolvedEdgeSeed> byEdgeId = new LinkedHashMap<>();
        resolved.forEach((key, seed) -> byEdgeId.put(key.edgeId(), seed));
        return byEdgeId;
    }

    private List<TemporalGraphView.EdgeTemporalView> edgesOf(PairKey pair) {
        List<TemporalGraphView.EdgeTemporalView> cached = pairCache.get(pair);
        if (cached != null) {
            return cached;
        }
        // The resolver asks for the whole bounded pair snapshot once; paging over an already
        // aggregated snapshot would rescan the hub on every page.
        TemporalGraphView.PairEdgePage page = view.edgesBetween(
            workspaceId,
            pair.firstNodeId(),
            pair.secondNodeId(),
            spec,
            Integer.MAX_VALUE,
            null,
            budget
        );
        if (!page.complete() || page.hasMore()) {
            diagnostics.add(REASON_PAIR_SCAN_INCOMPLETE);
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_SCAN_INCOMPLETE,
                "pair scan for " + pair.firstNodeId() + " <-> " + pair.secondNodeId() + " was incomplete"
            );
        }
        List<TemporalGraphView.EdgeTemporalView> edges = List.copyOf(page.edges());
        pairCache.put(pair, edges);
        return edges;
    }

    record PairKey(String workspaceId, String firstNodeId, String secondNodeId) {
        static PairKey of(String workspaceId, String left, String right) {
            return left.compareTo(right) <= 0
                ? new PairKey(workspaceId, left, right)
                : new PairKey(workspaceId, right, left);
        }

        boolean matches(TemporalGraphView.EdgeTemporalView edge) {
            return (edge.srcId().equals(firstNodeId) && edge.tgtId().equals(secondNodeId))
                || (edge.srcId().equals(secondNodeId) && edge.tgtId().equals(firstNodeId));
        }
    }

    record EdgeKey(String workspaceId, String edgeId) {}
}
