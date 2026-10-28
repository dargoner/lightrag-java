package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Temporal, workspace-scoped graph view. All traversal must receive the temporal spec.
 */
public interface TemporalGraphView {

    NeighborPage neighbors(
        String workspaceId,
        String nodeId,
        Direction direction,
        String relationType,
        TemporalQuerySpec spec,
        int limit,
        String cursor
    );

    long degree(String workspaceId, String nodeId, Direction direction, TemporalQuerySpec spec);

    PathPage expand(String workspaceId, List<String> startNodes, int hops, TemporalQuerySpec spec, int limit);

    Optional<EdgeTemporalView> edgeView(String workspaceId, String edgeId, TemporalQuerySpec spec);

    /**
     * Resolves every predicate edge between two endpoints without rewriting either endpoint. The
     * default refuses: wrapping {@link #neighbors} would not be a budgeted physical read. Only an
     * implementation that bounds raw assertion reads may override it.
     */
    default PairEdgePage edgesBetween(
        String workspaceId,
        String firstNodeId,
        String secondNodeId,
        TemporalQuerySpec spec,
        int limit,
        String cursor
    ) {
        throw new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
            "edgesBetween is not supported by " + getClass().getSimpleName()
        );
    }

    /**
     * Budgeted variant used by a request-scoped resolver. The default delegates and ignores the
     * budget; implementations that can meter raw reads must override it.
     */
    default PairEdgePage edgesBetween(
        String workspaceId,
        String firstNodeId,
        String secondNodeId,
        TemporalQuerySpec spec,
        int limit,
        String cursor,
        TemporalResolutionBudget budget
    ) {
        return edgesBetween(workspaceId, firstNodeId, secondNodeId, spec, limit, cursor);
    }

    boolean supportsHistoricalTopology();

    /**
     * One page of aggregated pair edges. {@code scannedEdges} counts edge candidates produced by
     * the pair scan, never raw assertion rows; raw reads are metered by the internal budget.
     */
    record PairEdgePage(
        List<EdgeTemporalView> edges,
        String nextCursor,
        boolean hasMore,
        boolean complete,
        int scannedEdges
    ) {
        public PairEdgePage {
            edges = edges == null ? List.of() : List.copyOf(edges);
        }
    }

    record NeighborPage(List<EdgeTemporalView> edges, String nextCursor, boolean hasMore, int filteredOut, int unknownExcluded) {
        public NeighborPage {
            edges = edges == null ? List.of() : List.copyOf(edges);
        }
    }

    record PathPage(List<List<String>> paths, boolean complete, int filteredOut) {
        public PathPage {
            paths = paths == null ? List.of() : List.copyOf(paths);
        }
    }

    record EdgeTemporalView(
        String edgeId,
        String relationType,
        Directionality directionality,
        String srcId,
        String tgtId,
        List<TimeInterval> validityWindows,
        List<String> assertionIds,
        boolean timeUnknown,
        EdgeStatus status,
        double weight,
        Instant updatedAt,
        List<EdgeSourceRef> sources,
        boolean timeless,
        boolean unverifiedValidity
    ) {
        public EdgeTemporalView(String edgeId, String relationType, Directionality directionality,
                                String srcId, String tgtId, List<TimeInterval> validityWindows,
                                List<String> assertionIds, boolean timeUnknown, EdgeStatus status,
                                double weight, Instant updatedAt) {
            this(edgeId, relationType, directionality, srcId, tgtId, validityWindows, assertionIds,
                timeUnknown, status, weight, updatedAt, List.of(), false, false);
        }

        public EdgeTemporalView(String edgeId, String relationType, Directionality directionality,
                                String srcId, String tgtId, List<TimeInterval> validityWindows,
                                List<String> assertionIds, boolean timeUnknown, EdgeStatus status,
                                double weight, Instant updatedAt, List<EdgeSourceRef> sources) {
            this(edgeId, relationType, directionality, srcId, tgtId, validityWindows, assertionIds,
                timeUnknown, status, weight, updatedAt, sources, false, false);
        }

        public EdgeTemporalView {
            validityWindows = TemporalIntervals.merge(validityWindows);
            assertionIds = assertionIds == null ? List.of() : List.copyOf(assertionIds);
            sources = sources == null ? List.of() : List.copyOf(sources);
            status = status == null ? EdgeStatus.ACTIVE : status;
        }

        public boolean validAt(Instant instant) {
            return TemporalIntervals.anyContains(validityWindows, instant);
        }
    }
    /**
     * Accepted assertion that proves an edge. The first four fields stay source identities; the
     * revision, content proof and evidence list are only filled from what the assertion stored at
     * ingest time, never from the current document text at query time.
     */
    record EdgeSourceRef(
        String edgeId,
        String assertionId,
        String sourceDocumentId,
        String sourceChunkId,
        String sourceRevisionId,
        String sourceTextSha256,
        List<AssertionEvidence> evidence
    ) {
        public EdgeSourceRef(String edgeId, String assertionId, String sourceDocumentId, String sourceChunkId) {
            this(edgeId, assertionId, sourceDocumentId, sourceChunkId, null, null, List.of());
        }

        public EdgeSourceRef {
            evidence = evidence == null ? List.of() : List.copyOf(evidence);
        }
    }

}
