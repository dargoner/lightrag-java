package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

public record DocumentValiditySnapshot(
    String documentId,
    List<TimeInterval> inForceWindows,
    TimePrecision precision,
    String timeZone,
    boolean validityUnknown,
    String documentLifecycleEventId,
    Instant capturedAt
) {
    public DocumentValiditySnapshot {
        documentId = Objects.requireNonNull(documentId, "documentId").strip();
        if (documentId.isEmpty()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.DOCUMENT_VALIDITY_INCONSISTENT,
                "snapshot documentId must not be blank"
            );
        }
        inForceWindows = TemporalIntervals.merge(inForceWindows);
        precision = precision == null ? TimePrecision.UNKNOWN : precision;
        capturedAt = Objects.requireNonNull(capturedAt, "capturedAt");
    }

    public static DocumentValiditySnapshot of(DocumentValidity validity, Instant capturedAt) {
        return new DocumentValiditySnapshot(
            validity.documentId(),
            validity.inForceWindows(),
            validity.precision(),
            validity.timeZone(),
            validity.validityUnknown(),
            null,
            capturedAt
        );
    }

    public boolean inForceAt(Instant instant) {
        return TemporalIntervals.anyContains(inForceWindows, instant);
    }
}
