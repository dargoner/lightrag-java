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

    boolean supportsHistoricalTopology();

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
        Instant updatedAt
    ) {
        public EdgeTemporalView {
            validityWindows = TemporalIntervals.merge(validityWindows);
            assertionIds = assertionIds == null ? List.of() : List.copyOf(assertionIds);
            status = status == null ? EdgeStatus.ACTIVE : status;
        }

        public boolean validAt(Instant instant) {
            return TemporalIntervals.anyContains(validityWindows, instant);
        }
    }
}
