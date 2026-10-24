package io.github.lightrag.temporal.query;

import io.github.lightrag.temporal.DocumentEventType;

import java.time.Instant;

public record DocumentLifecycleEventView(
    String eventId,
    DocumentEventType eventType,
    Instant effectiveAt,
    Instant effectiveTo,
    Instant recordedAt,
    String sourceDocumentId,
    String targetProvisionId,
    String correctsEventId,
    boolean validityUnknown,
    String reason
) {
}
