package io.github.lightrag.temporal.document;

import io.github.lightrag.temporal.DocumentEventType;
import io.github.lightrag.temporal.DocumentLifecycleEvent;
import io.github.lightrag.temporal.DocumentProvisionValidity;
import io.github.lightrag.temporal.DocumentScope;
import io.github.lightrag.temporal.DocumentStatus;
import io.github.lightrag.temporal.DocumentStatusFilter;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.DocumentValidity;
import io.github.lightrag.temporal.DocumentValidityStore;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimePrecision;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * In-memory append-only lifecycle event store with a deterministically recomputed validity view.
 */
public final class InMemoryDocumentValidityStore implements DocumentValidityStore {

    private final Map<String, Map<String, DocumentRecord>> documents = new LinkedHashMap<>();

    @Override
    public synchronized DocumentValidity upsert(DocumentValidity validity) {
        Objects.requireNonNull(validity, "validity");
        DocumentRecord record = record(validity.workspaceId(), validity.documentId(), true);
        record.metadata = validity;
        if (record.events.isEmpty()) {
            record.materialized = validity;
            record.provisions = List.of();
            record.watermark = validity.eventHighWatermark();
            return validity;
        }
        View view = view(record, null);
        record.materialized = view.validity();
        record.provisions = view.provisions();
        record.watermark = view.validity().eventHighWatermark();
        return view.validity();
    }

    public synchronized DocumentValidity upsertMetadata(DocumentValidity metadata) {
        return upsert(metadata);
    }

    @Override
    public synchronized boolean insertIfAbsent(DocumentValidity validity) {
        Objects.requireNonNull(validity, "validity");
        Map<String, DocumentRecord> byDocument = documents.get(validity.workspaceId());
        if (byDocument != null && byDocument.containsKey(validity.documentId())) {
            return false;
        }
        upsert(validity);
        return true;
    }

    @Override
    public synchronized boolean deleteAll(String workspaceId, String documentId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(documentId, "documentId");
        Map<String, DocumentRecord> byDocument = documents.get(workspaceId);
        if (byDocument == null) {
            return false;
        }
        boolean removed = byDocument.remove(documentId) != null;
        if (byDocument.isEmpty()) {
            documents.remove(workspaceId);
        }
        return removed;
    }

    @Override
    public synchronized Optional<DocumentValidity> find(String workspaceId, String documentId) {
        DocumentRecord record = record(workspaceId, documentId, false);
        if (record == null) {
            return Optional.empty();
        }
        if (record.events.isEmpty()) {
            return Optional.ofNullable(record.materialized != null ? record.materialized : record.metadata);
        }
        return Optional.of(view(record, null).validity());
    }

    @Override
    public synchronized Optional<DocumentValidity> findAsOf(
        String workspaceId,
        String documentId,
        Instant knownAsOf
    ) {
        DocumentRecord record = record(workspaceId, documentId, false);
        if (record == null) {
            return Optional.empty();
        }
        if (record.events.isEmpty()) {
            return Optional.ofNullable(record.materialized != null ? record.materialized : record.metadata);
        }
        View view = view(record, knownAsOf);
        return view == null ? Optional.empty() : Optional.of(view.validity());
    }

    @Override
    public synchronized DocumentPage findByWorkspace(
        String workspaceId,
        DocumentStatusFilter filter,
        Instant knownAsOf,
        String cursor,
        int limit
    ) {
        DocumentStatusFilter effectiveFilter = filter == null ? DocumentStatusFilter.ANY : filter;
        Instant reference = reference(knownAsOf);
        List<DocumentValidity> matched = new ArrayList<>();
        for (DocumentRecord record : records(workspaceId)) {
            View view = view(record, knownAsOf);
            if (view == null) {
                continue;
            }
            DocumentValidity validity = view.validity();
            boolean include = switch (effectiveFilter) {
                case ANY -> true;
                case IN_FORCE -> inForceAt(view, reference);
                case REPEALED -> !inForceAt(view, reference) && hasEndingEvent(record, knownAsOf, reference);
            };
            if (include) {
                matched.add(validity);
            }
        }
        matched.sort(Comparator.comparing(DocumentValidity::documentId));
        return page(matched, cursor, limit);
    }

    @Override
    public synchronized DocumentPage findInForceAt(
        String workspaceId,
        Set<DocumentType> types,
        Instant asOf,
        Instant knownAsOf,
        DocumentScope scope,
        String cursor,
        int limit
    ) {
        Objects.requireNonNull(asOf, "asOf");
        List<DocumentValidity> matched = new ArrayList<>();
        for (DocumentRecord record : records(workspaceId)) {
            View view = view(record, knownAsOf);
            if (view == null || !matchesTypes(view.validity(), types) || !matchesScope(view.validity(), scope)) {
                continue;
            }
            if (inForceAt(view, asOf)) {
                matched.add(view.validity());
            }
        }
        matched.sort(Comparator.comparing(DocumentValidity::documentId));
        return page(matched, cursor, limit);
    }

    @Override
    public synchronized DocumentPage findOverlapping(
        String workspaceId,
        Set<DocumentType> types,
        TimeInterval overlap,
        Instant knownAsOf,
        DocumentScope scope,
        String cursor,
        int limit
    ) {
        Objects.requireNonNull(overlap, "overlap");
        List<DocumentValidity> matched = new ArrayList<>();
        for (DocumentRecord record : records(workspaceId)) {
            View view = view(record, knownAsOf);
            if (view == null || !matchesTypes(view.validity(), types) || !matchesScope(view.validity(), scope)) {
                continue;
            }
            if (inForceOverlapping(view, overlap.from(), overlap.to())) {
                matched.add(view.validity());
            }
        }
        matched.sort(Comparator.comparing(DocumentValidity::documentId));
        return page(matched, cursor, limit);
    }

    @Override
    public synchronized DocumentPage findLatestInForce(
        String workspaceId,
        Set<DocumentType> types,
        Instant asOf,
        Instant knownAsOf,
        DocumentScope scope,
        int limit
    ) {
        Objects.requireNonNull(asOf, "asOf");
        if (scope == null || scope.isEmpty()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.SCOPE_REQUIRED,
                "latest in force requires a non-empty document scope"
            );
        }
        Map<ScopeKey, List<View>> groups = new LinkedHashMap<>();
        for (DocumentRecord record : records(workspaceId)) {
            View view = view(record, knownAsOf);
            if (view == null || !matchesTypes(view.validity(), types) || !scope.matches(view.validity())) {
                continue;
            }
            if (!inForceAt(view, asOf)) {
                continue;
            }
            DocumentValidity validity = view.validity();
            ScopeKey key = new ScopeKey(validity.documentFamilyId(), validity.topicKey());
            groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(view);
        }

        List<DocumentValidity> latest = new ArrayList<>();
        for (List<View> group : groups.values()) {
            Instant newest = null;
            for (View view : group) {
                Instant start = containingWindowStart(view, asOf);
                if (start != null && (newest == null || start.isAfter(newest))) {
                    newest = start;
                }
            }
            if (newest == null) {
                continue;
            }
            for (View view : group) {
                if (newest.equals(containingWindowStart(view, asOf))) {
                    latest.add(view.validity());
                }
            }
        }
        latest.sort(Comparator
            .comparing(DocumentValidity::documentFamilyId, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(DocumentValidity::topicKey, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(DocumentValidity::documentId));
        int total = latest.size();
        if (limit > 0 && total > limit) {
            // The store honoured the requested cap, but the caller must not read this as a
            // complete page nor take the truncated size as the total number of matches.
            return new DocumentPage(new ArrayList<>(latest.subList(0, limit)), null, true, total, true);
        }
        return new DocumentPage(latest, null, false, total, true);
    }

    @Override
    public synchronized List<DocumentProvisionValidity> provisions(String workspaceId, String documentId) {
        DocumentRecord record = record(workspaceId, documentId, false);
        if (record == null || record.events.isEmpty()) {
            return List.of();
        }
        return view(record, null).provisions();
    }

    @Override
    public synchronized List<DocumentProvisionValidity> provisionsAsOf(
        String workspaceId,
        String documentId,
        Instant knownAsOf
    ) {
        DocumentRecord record = record(workspaceId, documentId, false);
        if (record == null || record.events.isEmpty()) {
            return List.of();
        }
        View view = view(record, knownAsOf);
        return view == null ? List.of() : view.provisions();
    }

    @Override
    public synchronized DocumentLifecycleEvent appendEvent(DocumentLifecycleEvent event) {
        return append(event, false);
    }

    public synchronized DocumentLifecycleEvent importEvent(DocumentLifecycleEvent event) {
        return append(event, true);
    }

    @Override
    public synchronized void replaceAll(
        String workspaceId,
        List<DocumentValidity> validities,
        List<DocumentLifecycleEvent> events,
        List<DocumentProvisionValidity> provisions
    ) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(validities, "validities");
        Objects.requireNonNull(events, "events");
        documents.remove(workspaceId);
        for (DocumentValidity validity : validities) {
            if (!workspaceId.equals(validity.workspaceId())) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.DOCUMENT_VALIDITY_INCONSISTENT,
                    "document " + validity.documentId() + " belongs to workspace "
                        + validity.workspaceId() + " instead of " + workspaceId
                );
            }
            upsert(validity);
        }
        List<DocumentLifecycleEvent> ordered = new ArrayList<>(events);
        ordered.sort(Comparator
            .comparing(DocumentLifecycleEvent::documentId)
            .thenComparingLong(DocumentLifecycleEvent::sequence));
        for (DocumentLifecycleEvent event : ordered) {
            if (!workspaceId.equals(event.workspaceId())) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.DOCUMENT_VALIDITY_INCONSISTENT,
                    "event " + event.eventId() + " belongs to workspace "
                        + event.workspaceId() + " instead of " + workspaceId
                );
            }
            importEvent(event);
        }
        // Provision rows are derived by the reducer; the captured list is intentionally ignored.
    }

    @Override
    public synchronized List<DocumentLifecycleEvent> events(
        String workspaceId,
        String documentId,
        Instant knownAsOf,
        long cursorSequence,
        int limit
    ) {
        DocumentRecord record = record(workspaceId, documentId, false);
        if (record == null) {
            return List.of();
        }
        List<DocumentLifecycleEvent> result = new ArrayList<>();
        for (DocumentLifecycleEvent event : record.events) {
            if (knownAsOf != null && event.recordedAt().isAfter(knownAsOf)) {
                continue;
            }
            if (event.sequence() <= cursorSequence) {
                continue;
            }
            result.add(event);
        }
        result.sort(Comparator.comparingLong(DocumentLifecycleEvent::sequence)
            .thenComparing(DocumentLifecycleEvent::recordedAt)
            .thenComparing(DocumentLifecycleEvent::eventId));
        if (limit > 0 && result.size() > limit) {
            return List.copyOf(result.subList(0, limit));
        }
        return List.copyOf(result);
    }

    private DocumentLifecycleEvent append(DocumentLifecycleEvent event, boolean importing) {
        Objects.requireNonNull(event, "event");
        DocumentRecord record = record(event.workspaceId(), event.documentId(), true);
        for (DocumentLifecycleEvent existing : record.events) {
            if (existing.eventId().equals(event.eventId()) || existing.eventKey().equals(event.eventKey())) {
                return existing;
            }
        }
        if (!importing
            && event.eventType() == DocumentEventType.PUBLISH
            && event.targetProvisionId() == null
            && record.events.stream().anyMatch(existing ->
                existing.eventType() == DocumentEventType.PUBLISH && existing.targetProvisionId() == null)) {
            throw new TemporalValidationException(
                TemporalDiagnostics.DUPLICATE_PUBLISH_BASELINE,
                "document already has a PUBLISH baseline: " + event.documentId()
            );
        }
        long sequence = event.sequence();
        if (!record.events.isEmpty()) {
            long maxSequence = record.events.stream().mapToLong(DocumentLifecycleEvent::sequence).max().orElse(-1L);
            if (sequence <= maxSequence) {
                sequence = maxSequence + 1;
            }
        }
        DocumentLifecycleEvent stored = sequence == event.sequence() ? event : withSequence(event, sequence);
        if (stored.eventType() == DocumentEventType.CORRECT) {
            DocumentLifecycleReducer.validateCorrectionOldValues(record.events, stored);
        }
        List<DocumentLifecycleEvent> candidate = new ArrayList<>(record.events);
        candidate.add(stored);
        DocumentLifecycleReducer.reduce(candidate, latestRecordedAt(candidate));

        record.events.add(stored);
        View view = view(record, null);
        record.materialized = view.validity();
        record.provisions = view.provisions();
        record.watermark = view.validity().eventHighWatermark();
        return stored;
    }

    private View view(DocumentRecord record, Instant knownAsOf) {
        if (record.events.isEmpty()) {
            return record.metadata == null ? null : new View(record.metadata, List.of());
        }
        List<DocumentLifecycleEvent> visible = new ArrayList<>();
        for (DocumentLifecycleEvent event : record.events) {
            if (knownAsOf == null || !event.recordedAt().isAfter(knownAsOf)) {
                visible.add(event);
            }
        }
        DocumentWindowResult result = DocumentLifecycleReducer.reduce(visible, knownAsOf);
        return new View(buildValidity(record, visible, result), buildProvisions(record, result));
    }

    private DocumentValidity buildValidity(
        DocumentRecord record,
        List<DocumentLifecycleEvent> visible,
        DocumentWindowResult result
    ) {
        DocumentValidity metadata = record.metadata;
        TimePrecision precision = metadata != null && metadata.precision() != TimePrecision.UNKNOWN
            ? metadata.precision()
            : baselinePrecision(visible);
        long watermark = visible.stream().mapToLong(DocumentLifecycleEvent::sequence).max().orElse(0L);
        return new DocumentValidity(
            record.workspaceId,
            record.documentId,
            metadata == null ? null : metadata.documentFamilyId(),
            metadata == null ? null : metadata.topicKey(),
            metadata == null ? DocumentType.OTHER : metadata.documentType(),
            metadata == null ? null : metadata.title(),
            metadata == null ? null : metadata.issuer(),
            metadata == null ? null : metadata.jurisdiction(),
            metadata == null ? null : metadata.documentNumber(),
            metadata == null ? null : metadata.versionLabel(),
            metadata == null ? null : metadata.publishedAt(),
            result.windows(),
            precision,
            metadata == null ? null : metadata.timeZone(),
            result.validityUnknown(),
            deriveStatus(visible, result.windows(), result.validityUnknown(), metadata),
            watermark,
            metadata == null ? null : metadata.supersedesDocumentId(),
            metadata == null ? null : metadata.supersededByDocumentId(),
            metadata == null ? List.of() : metadata.amendsDocumentIds(),
            metadata == null ? null : metadata.sourceChunkId()
        );
    }

    private List<DocumentProvisionValidity> buildProvisions(DocumentRecord record, DocumentWindowResult result) {
        String timeZone = record.metadata == null ? null : record.metadata.timeZone();
        List<DocumentProvisionValidity> provisions = new ArrayList<>();
        for (Map.Entry<String, DocumentWindowResult.ProvisionWindow> entry : result.provisions().entrySet()) {
            DocumentWindowResult.ProvisionWindow provision = entry.getValue();
            provisions.add(new DocumentProvisionValidity(
                record.workspaceId,
                record.documentId,
                entry.getKey(),
                null,
                null,
                provision.windows(),
                provision.precision(),
                timeZone,
                provision.validityUnknown(),
                provision.overrideDocumentWindow(),
                provision.sourceEventId()
            ));
        }
        provisions.sort(Comparator.comparing(DocumentProvisionValidity::provisionId));
        return List.copyOf(provisions);
    }

    private static DocumentStatus deriveStatus(
        List<DocumentLifecycleEvent> visible,
        List<TimeInterval> windows,
        boolean unknown,
        DocumentValidity metadata
    ) {
        DocumentLifecycleEvent last = null;
        for (DocumentLifecycleEvent event : visible) {
            if (!event.isDocumentScoped() || event.eventType() == DocumentEventType.CORRECT) {
                continue;
            }
            if (last == null
                || event.sequence() > last.sequence()
                || (event.sequence() == last.sequence() && event.recordedAt().isAfter(last.recordedAt()))) {
                last = event;
            }
        }
        if (last == null) {
            if (windows.isEmpty() && unknown) {
                return DocumentStatus.UNKNOWN;
            }
            return metadata != null ? metadata.status() : (windows.isEmpty() ? DocumentStatus.DRAFT : DocumentStatus.EFFECTIVE);
        }
        return switch (last.eventType()) {
            case REPEAL -> DocumentStatus.REPEALED;
            case SUPERSEDE -> DocumentStatus.SUPERSEDED;
            case SUSPEND -> DocumentStatus.SUSPENDED;
            default -> windows.isEmpty()
                ? (unknown ? DocumentStatus.UNKNOWN : DocumentStatus.DRAFT)
                : DocumentStatus.EFFECTIVE;
        };
    }

    private static TimePrecision baselinePrecision(List<DocumentLifecycleEvent> visible) {
        DocumentLifecycleEvent baseline = null;
        for (DocumentLifecycleEvent event : visible) {
            if (event.eventType() == DocumentEventType.PUBLISH && event.targetProvisionId() == null
                && (baseline == null
                    || event.recordedAt().isBefore(baseline.recordedAt())
                    || (event.recordedAt().equals(baseline.recordedAt()) && event.sequence() < baseline.sequence()))) {
                baseline = event;
            }
        }
        return baseline == null ? TimePrecision.UNKNOWN : baseline.precision();
    }

    private static boolean matchesTypes(DocumentValidity validity, Set<DocumentType> types) {
        return types == null || types.isEmpty() || types.contains(validity.documentType());
    }

    private static boolean matchesScope(DocumentValidity validity, DocumentScope scope) {
        return scope == null || scope.matches(validity);
    }

    private static boolean overlaps(List<TimeInterval> windows, Instant from, Instant to) {
        if (windows == null || windows.isEmpty()) {
            return false;
        }
        Instant rangeTo = to == null ? Instant.MAX : to;
        if (!from.isBefore(rangeTo)) {
            return false;
        }
        for (TimeInterval window : windows) {
            if (window.overlaps(from, rangeTo)) {
                return true;
            }
        }
        return false;
    }

    private static boolean inForceAt(View view, Instant instant) {
        if (view.validity().inForceAt(instant)) {
            return true;
        }
        for (DocumentProvisionValidity provision : view.provisions()) {
            if (provision.overrideDocumentWindow() && provision.inForceAt(instant)) {
                return true;
            }
        }
        return false;
    }

    private static boolean inForceOverlapping(View view, Instant from, Instant to) {
        if (view.validity().inForceOverlapping(from, to)) {
            return true;
        }
        for (DocumentProvisionValidity provision : view.provisions()) {
            if (provision.overrideDocumentWindow() && overlaps(provision.inForceWindows(), from, to)) {
                return true;
            }
        }
        return false;
    }

    private static Instant containingWindowStart(View view, Instant asOf) {
        Instant start = null;
        for (TimeInterval window : view.validity().inForceWindows()) {
            if (window.contains(asOf) && (start == null || window.from().isAfter(start))) {
                start = window.from();
            }
        }
        for (DocumentProvisionValidity provision : view.provisions()) {
            if (!provision.overrideDocumentWindow()) {
                continue;
            }
            for (TimeInterval window : provision.inForceWindows()) {
                if (window.contains(asOf) && (start == null || window.from().isAfter(start))) {
                    start = window.from();
                }
            }
        }
        return start;
    }

    private static Instant reference(Instant knownAsOf) {
        // "Current" reads must evaluate against the wall clock, not the last event's recording time.
        return knownAsOf != null ? knownAsOf : Instant.now();
    }

    private static boolean hasEndingEvent(DocumentRecord record, Instant knownAsOf, Instant reference) {
        return DocumentEndingEvents.hasEndingEvent(record.events, knownAsOf, reference, null, null);
    }

    private static Instant latestRecordedAt(Collection<DocumentLifecycleEvent> events) {
        Instant latest = null;
        for (DocumentLifecycleEvent event : events) {
            if (latest == null || event.recordedAt().isAfter(latest)) {
                latest = event.recordedAt();
            }
        }
        return latest;
    }

    private static DocumentLifecycleEvent withSequence(DocumentLifecycleEvent event, long sequence) {
        return new DocumentLifecycleEvent(
            event.eventId(),
            event.workspaceId(),
            event.documentId(),
            sequence,
            event.eventKey(),
            event.eventType(),
            event.effectiveAt(),
            event.effectiveTo(),
            event.recordedAt(),
            event.precision(),
            event.sourceDocumentId(),
            event.targetProvisionId(),
            event.overrideDocumentWindow(),
            event.correctsEventId(),
            event.corrections(),
            event.validityUnknown(),
            event.reason(),
            event.operator()
        );
    }

    private static DocumentPage page(List<DocumentValidity> items, String cursor, int limit) {
        int offset = 0;
        if (cursor != null && !cursor.isBlank()) {
            try {
                offset = Integer.parseInt(cursor);
            } catch (NumberFormatException ex) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.DOCUMENT_VALIDITY_INCONSISTENT,
                    "invalid page cursor: " + cursor
                );
            }
        }
        if (offset < 0) {
            offset = 0;
        }
        if (offset >= items.size()) {
            return new DocumentPage(List.of(), null, false, items.size(), true);
        }
        int end = limit > 0 ? Math.min(items.size(), offset + limit) : items.size();
        String nextCursor = end < items.size() ? String.valueOf(end) : null;
        return new DocumentPage(items.subList(offset, end), nextCursor, end < items.size(), items.size(), true);
    }

    private Collection<DocumentRecord> records(String workspaceId) {
        Map<String, DocumentRecord> byDocument = documents.get(workspaceId);
        return byDocument == null ? List.of() : byDocument.values();
    }

    private DocumentRecord record(String workspaceId, String documentId, boolean create) {
        Map<String, DocumentRecord> byDocument = documents.get(workspaceId);
        if (byDocument == null) {
            if (!create) {
                return null;
            }
            byDocument = new LinkedHashMap<>();
            documents.put(workspaceId, byDocument);
        }
        DocumentRecord record = byDocument.get(documentId);
        if (record == null && create) {
            record = new DocumentRecord(workspaceId, documentId);
            byDocument.put(documentId, record);
        }
        return record;
    }

    private record View(DocumentValidity validity, List<DocumentProvisionValidity> provisions) {
    }

    private record ScopeKey(String documentFamilyId, String topicKey) {
    }

    private static final class DocumentRecord {

        private final String workspaceId;
        private final String documentId;
        private final List<DocumentLifecycleEvent> events = new ArrayList<>();
        private DocumentValidity metadata;
        private DocumentValidity materialized;
        private List<DocumentProvisionValidity> provisions = List.of();
        private long watermark;

        private DocumentRecord(String workspaceId, String documentId) {
            this.workspaceId = workspaceId;
            this.documentId = documentId;
        }
    }
}
