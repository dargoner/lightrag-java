package io.github.lightrag.temporal;

import java.util.List;
import java.util.Objects;

public record DocumentProvisionValidity(
    String workspaceId,
    String documentId,
    String provisionId,
    String provisionLabel,
    String chunkId,
    List<TimeInterval> inForceWindows,
    TimePrecision precision,
    String timeZone,
    boolean validityUnknown,
    boolean overrideDocumentWindow,
    String sourceEventId
) {
    public DocumentProvisionValidity {
        workspaceId = Objects.requireNonNull(workspaceId, "workspaceId").strip();
        documentId = Objects.requireNonNull(documentId, "documentId").strip();
        provisionId = Objects.requireNonNull(provisionId, "provisionId").strip();
        if (workspaceId.isEmpty() || documentId.isEmpty() || provisionId.isEmpty()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.DOCUMENT_VALIDITY_INCONSISTENT,
                "provision identity fields must not be blank"
            );
        }
        inForceWindows = TemporalIntervals.merge(inForceWindows);
        precision = precision == null ? TimePrecision.UNKNOWN : precision;
    }

    public boolean inForceAt(java.time.Instant instant) {
        return TemporalIntervals.anyContains(inForceWindows, instant);
    }
}
