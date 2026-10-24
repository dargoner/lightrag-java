package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.List;
import java.util.Set;

public record AssertionQuery(
    Instant knownAsOf,
    boolean includeSuperseded,
    String relationType,
    Set<String> edgeIds,
    Instant validFrom,
    Instant validTo,
    boolean includeUnknownTime
) {
    public AssertionQuery {
        relationType = relationType == null || relationType.isBlank() ? null : relationType.strip();
        edgeIds = edgeIds == null ? Set.of() : Set.copyOf(edgeIds);
        includeUnknownTime = true;
    }

    public static AssertionQuery current() {
        return new AssertionQuery(null, false, null, Set.of(), null, null, true);
    }

    public AssertionQuery withKnownAsOf(Instant value) {
        return new AssertionQuery(value, includeSuperseded, relationType, edgeIds, validFrom, validTo, includeUnknownTime);
    }
}
