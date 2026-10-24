package io.github.lightrag.temporal.document;

import io.github.lightrag.temporal.DocumentEventType;
import io.github.lightrag.temporal.DocumentLifecycleEvent;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Shared document-level REPEAL/SUPERSEDE matching. Provision-scoped endings never end the document,
 * and corrections must be materialized before matching so a corrected repeal only counts inside its
 * corrected interval.
 */
public final class DocumentEndingEvents {

    private DocumentEndingEvents() {
    }

    public static List<DocumentLifecycleEvent> endingEvents(
        List<DocumentLifecycleEvent> events,
        Instant knownAsOf
    ) {
        if (events == null || events.isEmpty()) {
            return List.of();
        }
        List<DocumentLifecycleEvent> visible = new ArrayList<>();
        for (DocumentLifecycleEvent event : events) {
            if (knownAsOf == null || !event.recordedAt().isAfter(knownAsOf)) {
                visible.add(event);
            }
        }
        List<DocumentLifecycleEvent> result = new ArrayList<>();
        for (DocumentLifecycleEvent event : DocumentLifecycleReducer.materializeCorrections(visible)) {
            if (!event.isDocumentScoped() || event.effectiveAt() == null) {
                continue;
            }
            if (event.eventType() == DocumentEventType.REPEAL
                || event.eventType() == DocumentEventType.SUPERSEDE) {
                result.add(event);
            }
        }
        return List.copyOf(result);
    }

    /**
     * True when an ending event falls inside the queried window. {@code pointAt} matches endings at
     * or before the point; a range matches endings at or after {@code rangeFrom} and before
     * {@code rangeTo}; both null matches any ending.
     */
    public static boolean matches(
        Instant effectiveAt,
        Instant pointAt,
        Instant rangeFrom,
        Instant rangeTo
    ) {
        Objects.requireNonNull(effectiveAt, "effectiveAt");
        if (pointAt != null) {
            return !effectiveAt.isAfter(pointAt);
        }
        if (rangeFrom != null) {
            return !effectiveAt.isBefore(rangeFrom) && (rangeTo == null || effectiveAt.isBefore(rangeTo));
        }
        return true;
    }

    public static boolean hasEndingEvent(
        List<DocumentLifecycleEvent> events,
        Instant knownAsOf,
        Instant pointAt,
        Instant rangeFrom,
        Instant rangeTo
    ) {
        for (DocumentLifecycleEvent event : endingEvents(events, knownAsOf)) {
            if (matches(event.effectiveAt(), pointAt, rangeFrom, rangeTo)) {
                return true;
            }
        }
        return false;
    }
}
