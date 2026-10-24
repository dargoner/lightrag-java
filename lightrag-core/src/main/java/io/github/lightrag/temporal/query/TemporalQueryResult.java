package io.github.lightrag.temporal.query;

import java.util.List;

public record TemporalQueryResult(
    List<TemporalFactView> facts,
    List<DocumentValidityView> documents,
    TemporalQueryEcho echo
) {
    public TemporalQueryResult {
        facts = facts == null ? List.of() : List.copyOf(facts);
        documents = documents == null ? List.of() : List.copyOf(documents);
    }
}
