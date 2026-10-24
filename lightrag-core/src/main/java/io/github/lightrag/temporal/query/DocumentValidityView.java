package io.github.lightrag.temporal.query;

import io.github.lightrag.temporal.DocumentStatus;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.TimeInterval;

import java.time.Instant;
import java.util.List;

public record DocumentValidityView(
    String documentId,
    DocumentType documentType,
    String title,
    String issuer,
    String documentNumber,
    String versionLabel,
    Boolean inForceAtAsOf,
    Boolean inForceInRange,
    boolean inForceNow,
    List<TimeInterval> overlappingWindows,
    boolean latestInGroup,
    Instant effectiveFrom,
    Instant effectiveTo,
    DocumentStatus status,
    boolean validityUnknown,
    String basisEventId,
    List<DocumentLifecycleEventView> lifecycleEvents
) {
    public DocumentValidityView {
        overlappingWindows = overlappingWindows == null ? List.of() : List.copyOf(overlappingWindows);
        lifecycleEvents = lifecycleEvents == null ? List.of() : List.copyOf(lifecycleEvents);
    }
}
