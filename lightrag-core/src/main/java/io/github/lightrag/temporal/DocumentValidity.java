package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Materialized view of document validity. The lifecycle event stream remains the source of truth.
 */
public record DocumentValidity(
    String workspaceId,
    String documentId,
    String documentFamilyId,
    String topicKey,
    DocumentType documentType,
    String title,
    String issuer,
    String jurisdiction,
    String documentNumber,
    String versionLabel,
    Instant publishedAt,
    List<TimeInterval> inForceWindows,
    TimePrecision precision,
    String timeZone,
    boolean validityUnknown,
    DocumentStatus status,
    long eventHighWatermark,
    String supersedesDocumentId,
    String supersededByDocumentId,
    List<String> amendsDocumentIds,
    String sourceChunkId
) {
    public DocumentValidity {
        workspaceId = requireText(workspaceId, "workspaceId");
        documentId = requireText(documentId, "documentId");
        documentType = documentType == null ? DocumentType.OTHER : documentType;
        inForceWindows = TemporalIntervals.merge(inForceWindows);
        precision = precision == null ? TimePrecision.UNKNOWN : precision;
        status = status == null ? DocumentStatus.UNKNOWN : status;
        amendsDocumentIds = amendsDocumentIds == null ? List.of() : List.copyOf(amendsDocumentIds);
        documentFamilyId = blankToNull(documentFamilyId);
        topicKey = blankToNull(topicKey);
        title = blankToNull(title);
        issuer = blankToNull(issuer);
        jurisdiction = blankToNull(jurisdiction);
        documentNumber = blankToNull(documentNumber);
        versionLabel = blankToNull(versionLabel);
        timeZone = blankToNull(timeZone);
        supersedesDocumentId = blankToNull(supersedesDocumentId);
        supersededByDocumentId = blankToNull(supersededByDocumentId);
        sourceChunkId = blankToNull(sourceChunkId);
    }

    public boolean inForceAt(Instant instant) {
        return TemporalIntervals.anyContains(inForceWindows, instant);
    }

    public boolean inForceOverlapping(Instant from, Instant to) {
        return TemporalIntervals.anyOverlaps(inForceWindows, from, to);
    }

    public boolean hasScope() {
        return documentFamilyId != null || topicKey != null;
    }

    private static String requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        String stripped = value.strip();
        if (stripped.isEmpty()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.DOCUMENT_VALIDITY_INCONSISTENT,
                name + " must not be blank"
            );
        }
        return stripped;
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String stripped = value.strip();
        return stripped.isEmpty() ? null : stripped;
    }
}
