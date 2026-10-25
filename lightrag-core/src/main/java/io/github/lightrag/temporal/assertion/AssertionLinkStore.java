package io.github.lightrag.temporal.assertion;

import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalValidationException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Supersede link storage. A link is identified by (workspaceId, previousAssertionId, nextAssertionId)
 * and is never deleted. Multiple successors may link the same predecessor (window splits).
 */
public interface AssertionLinkStore {

    record SupersedeLink(
        String workspaceId,
        String previousAssertionId,
        String nextAssertionId,
        Instant linkedAt,
        String reason,
        String supersedeOpId
    ) {
        public SupersedeLink {
            workspaceId = requireText(workspaceId, "workspaceId");
            previousAssertionId = requireText(previousAssertionId, "previousAssertionId");
            nextAssertionId = requireText(nextAssertionId, "nextAssertionId");
            linkedAt = Objects.requireNonNull(linkedAt, "linkedAt");
            reason = reason == null || reason.isBlank() ? "CORRECTION" : reason.strip();
            supersedeOpId = requireText(supersedeOpId, "supersedeOpId");
        }
    }

    void record(SupersedeLink link);

    boolean isLinked(String workspaceId, String previousAssertionId, String nextAssertionId);

    List<SupersedeLink> linksInto(String workspaceId, String previousAssertionId);

    List<SupersedeLink> linksOutOf(String workspaceId, String nextAssertionId);

    /** Returns every supersede link in the workspace for snapshot capture. */
    default List<SupersedeLink> links(String workspaceId) {
        throw new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
            "listing supersede links is not supported by " + getClass().getSimpleName()
        );
    }

    /**
     * Atomically replaces the workspace supersede links. Implementations must not validate that
     * endpoints exist twice: assertions are restored immediately before this call.
     */
    default void replaceLinks(String workspaceId, List<SupersedeLink> links) {
        throw new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
            "replacing supersede links is not supported by " + getClass().getSimpleName()
        );
    }

    private static String requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        String stripped = value.strip();
        if (stripped.isEmpty()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_MISSING_TIME,
                name + " must not be blank"
            );
        }
        return stripped;
    }
}
