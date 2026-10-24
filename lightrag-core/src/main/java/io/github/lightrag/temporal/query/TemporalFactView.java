package io.github.lightrag.temporal.query;

import java.util.List;

public record TemporalFactView(
    String factGroupId,
    String relationType,
    List<TemporalFactHit> hits,
    List<String> attributeConflicts,
    List<String> evidenceChunkIds,
    List<String> edgeIds,
    String ontologyVersion,
    double score
) {
    public TemporalFactView {
        hits = hits == null ? List.of() : List.copyOf(hits);
        attributeConflicts = attributeConflicts == null ? List.of() : List.copyOf(attributeConflicts);
        evidenceChunkIds = evidenceChunkIds == null ? List.of() : List.copyOf(evidenceChunkIds);
        edgeIds = edgeIds == null ? List.of() : List.copyOf(edgeIds);
    }
}
