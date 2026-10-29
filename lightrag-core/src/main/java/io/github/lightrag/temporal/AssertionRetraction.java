package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.Objects;

/**
 * Persisted audit row of one assertion retraction.
 *
 * @param workspaceId workspace scope
 * @param assertionId retracted assertion
 * @param retractedAt effective retraction time; identical to the assertion's {@code retractedAt}
 * @param audit       reason and operation identity supplied by the caller
 */
public record AssertionRetraction(
    String workspaceId,
    String assertionId,
    Instant retractedAt,
    RetractionAudit audit
) {

    public AssertionRetraction {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(assertionId, "assertionId");
        Objects.requireNonNull(retractedAt, "retractedAt");
        Objects.requireNonNull(audit, "audit");
    }
}
