package io.github.lightrag.types;

import io.github.lightrag.temporal.EdgeStatus;
import io.github.lightrag.temporal.TemporalGraphView;
import io.github.lightrag.temporal.TimeInterval;

import java.util.List;

/** Temporal qualification and accepted assertion provenance for one predicate edge. */
public record EdgeTemporalEvidence(String edgeId, String relationType, List<TimeInterval> validityWindows,
                                   boolean timeUnknown, boolean timeless, boolean unverified,
                                   EdgeStatus status, List<TemporalGraphView.EdgeSourceRef> sources) {
    public EdgeTemporalEvidence {
        validityWindows = validityWindows == null ? List.of() : List.copyOf(validityWindows);
        sources = sources == null ? List.of() : List.copyOf(sources);
    }

    public EdgeTemporalEvidence(String edgeId, String relationType, List<TimeInterval> validityWindows,
                                boolean timeUnknown, boolean timeless, boolean unverified, EdgeStatus status) {
        this(edgeId, relationType, validityWindows, timeUnknown, timeless, unverified, status, List.of());
    }

    public static EdgeTemporalEvidence from(TemporalGraphView.EdgeTemporalView edge) {
        return new EdgeTemporalEvidence(edge.edgeId(), edge.relationType(), edge.validityWindows(),
            edge.timeUnknown(), edge.timeless(), edge.unverifiedValidity(), edge.status(), edge.sources());
    }
}
