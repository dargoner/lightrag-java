package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Append-only lifecycle event for a document or one of its provisions.
 */
public record DocumentLifecycleEvent(
    String eventId,
    String workspaceId,
    String documentId,
    long sequence,
    String eventKey,
    DocumentEventType eventType,
    Instant effectiveAt,
    Instant effectiveTo,
    Instant recordedAt,
    TimePrecision precision,
    String sourceDocumentId,
    String targetProvisionId,
    boolean overrideDocumentWindow,
    String correctsEventId,
    List<EventCorrection> corrections,
    boolean validityUnknown,
    String reason,
    String operator
) {
    public DocumentLifecycleEvent {
        eventId = requireText(eventId, "eventId");
        workspaceId = requireText(workspaceId, "workspaceId");
        documentId = requireText(documentId, "documentId");
        eventKey = requireText(eventKey, "eventKey");
        eventType = Objects.requireNonNull(eventType, "eventType");
        recordedAt = Objects.requireNonNull(recordedAt, "recordedAt");
        precision = precision == null ? TimePrecision.UNKNOWN : precision;
        sourceDocumentId = blankToNull(sourceDocumentId);
        targetProvisionId = blankToNull(targetProvisionId);
        correctsEventId = blankToNull(correctsEventId);
        corrections = corrections == null ? List.of() : List.copyOf(corrections);
        reason = blankToNull(reason);
        operator = blankToNull(operator);
        if (sequence < 0) {
            throw new TemporalValidationException(
                TemporalDiagnostics.DOCUMENT_VALIDITY_INCONSISTENT,
                "event sequence must be non-negative"
            );
        }
        if (effectiveTo != null && effectiveAt != null && !effectiveAt.isBefore(effectiveTo)) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_INVALID_INTERVAL,
                "effectiveTo must be after effectiveAt"
            );
        }
        if (eventType != DocumentEventType.PUBLISH && effectiveAt == null) {
            throw new TemporalValidationException(
                TemporalDiagnostics.DOCUMENT_VALIDITY_INCONSISTENT,
                eventType + " requires effectiveAt"
            );
        }
        if (overrideDocumentWindow && (targetProvisionId == null || eventType == DocumentEventType.PUBLISH)) {
            throw new TemporalValidationException(
                TemporalDiagnostics.DOCUMENT_VALIDITY_INCONSISTENT,
                "overrideDocumentWindow is only allowed on non-PUBLISH provision events"
            );
        }
        if (eventType == DocumentEventType.CORRECT) {
            if (correctsEventId == null || corrections.isEmpty()) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.CORRECTION_TARGET_MISSING,
                    "CORRECT requires correctsEventId and at least one correction"
                );
            }
        } else if (correctsEventId != null || !corrections.isEmpty()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.CORRECTION_FIELD_UNSUPPORTED,
                "only CORRECT may carry correctsEventId or corrections"
            );
        }
        if (eventType == DocumentEventType.PUBLISH && targetProvisionId != null) {
            throw new TemporalValidationException(
                TemporalDiagnostics.PROVISION_PUBLISH_UNSUPPORTED,
                "provision-level PUBLISH is not supported"
            );
        }
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isDocumentScoped() {
        return targetProvisionId == null;
    }

    public DocumentLifecycleEvent withCorrections(List<EventCorrection> replacement) {
        return new DocumentLifecycleEvent(
            eventId, workspaceId, documentId, sequence, eventKey, eventType,
            effectiveAt, effectiveTo, recordedAt, precision, sourceDocumentId,
            targetProvisionId, overrideDocumentWindow, correctsEventId,
            replacement, validityUnknown, reason, operator
        );
    }

    public DocumentLifecycleEvent withEffective(
        Instant newEffectiveAt,
        Instant newEffectiveTo,
        boolean newOverride,
        TimePrecision newPrecision
    ) {
        return new DocumentLifecycleEvent(
            eventId, workspaceId, documentId, sequence, eventKey, eventType,
            newEffectiveAt, newEffectiveTo, recordedAt, newPrecision, sourceDocumentId,
            targetProvisionId, newOverride, correctsEventId,
            corrections, validityUnknown, reason, operator
        );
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
