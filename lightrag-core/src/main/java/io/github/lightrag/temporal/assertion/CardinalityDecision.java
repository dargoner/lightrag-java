package io.github.lightrag.temporal.assertion;

import io.github.lightrag.temporal.FactBinding;
import io.github.lightrag.temporal.TemporalDiagnostics;
import java.util.List;

/**
 * Outcome of a cardinality admission check. {@code reason} is the stable diagnostic code when
 * denied and null when allowed.
 */
public record CardinalityDecision(boolean allowed, List<FactBinding> conflicts, String reason) {

    public CardinalityDecision {
        conflicts = conflicts == null ? List.of() : List.copyOf(conflicts);
    }

    public static CardinalityDecision allow() {
        return new CardinalityDecision(true, List.of(), null);
    }

    public static CardinalityDecision conflict(List<FactBinding> conflicts) {
        return new CardinalityDecision(false, conflicts, TemporalDiagnostics.CARDINALITY_CONFLICT);
    }
}
