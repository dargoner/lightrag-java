package io.github.lightrag.temporal.extraction;

import io.github.lightrag.temporal.RelationAssertion;

import java.util.List;
import java.util.Optional;

/**
 * Outcome of assertion validation. A rejected decision carries no assertion.
 */
public record ExtractionDecision(
    boolean accepted,
    RelationAssertion assertion,
    List<ExtractionDiagnostic> diagnostics,
    String reason
) {
    public static final String ACCEPTED = "ACCEPTED";

    public ExtractionDecision {
        diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
        reason = reason == null ? (accepted ? ACCEPTED : "REJECTED") : reason;
        if (accepted && assertion == null) {
            throw new IllegalArgumentException("accepted decision requires an assertion");
        }
    }

    public static ExtractionDecision accept(RelationAssertion assertion, List<ExtractionDiagnostic> diagnostics) {
        return new ExtractionDecision(true, assertion, diagnostics, ACCEPTED);
    }

    public static ExtractionDecision reject(String reason, List<ExtractionDiagnostic> diagnostics) {
        return new ExtractionDecision(false, null, diagnostics, reason);
    }

    public Optional<RelationAssertion> assertionOptional() {
        return Optional.ofNullable(assertion);
    }
}
