package io.github.lightrag.temporal.document;

import io.github.lightrag.temporal.DocumentEventType;
import io.github.lightrag.temporal.DocumentLifecycleEvent;
import io.github.lightrag.temporal.EventCorrection;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalIntervals;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimePrecision;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure, deterministic reducer that rebuilds document and provision windows from lifecycle events.
 */
public final class DocumentLifecycleReducer {

    private static final Comparator<DocumentLifecycleEvent> RECORDED_ORDER =
        Comparator.comparing(DocumentLifecycleEvent::recordedAt)
            .thenComparingLong(DocumentLifecycleEvent::sequence)
            .thenComparing(DocumentLifecycleEvent::eventId);

    private static final Comparator<DocumentLifecycleEvent> EFFECTIVE_ORDER =
        Comparator.comparing(DocumentLifecycleEvent::effectiveAt)
            .thenComparingLong(DocumentLifecycleEvent::sequence)
            .thenComparing(DocumentLifecycleEvent::eventId);

    private DocumentLifecycleReducer() {
    }

    public static DocumentWindowResult reduce(List<DocumentLifecycleEvent> events, Instant knownAsOf) {
        List<DocumentLifecycleEvent> input = events == null ? List.of() : List.copyOf(events);
        if (input.isEmpty()) {
            return new DocumentWindowResult(null, null, List.of(), false, Map.of(), List.of());
        }
        String workspaceId = input.get(0).workspaceId();
        String documentId = input.get(0).documentId();
        for (DocumentLifecycleEvent event : input) {
            if (!workspaceId.equals(event.workspaceId()) || !documentId.equals(event.documentId())) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.DOCUMENT_VALIDITY_INCONSISTENT,
                    "events must share one workspace and document"
                );
            }
        }

        List<DocumentLifecycleEvent> visible = new ArrayList<>();
        for (DocumentLifecycleEvent event : input) {
            if (knownAsOf == null || !event.recordedAt().isAfter(knownAsOf)) {
                visible.add(event);
            }
        }
        visible.sort(RECORDED_ORDER);

        String baselineEventId = null;
        DocumentLifecycleEvent earliestPublish = null;
        for (DocumentLifecycleEvent event : visible) {
            if (event.eventType() == DocumentEventType.PUBLISH && event.targetProvisionId() == null
                && (earliestPublish == null || RECORDED_ORDER.compare(event, earliestPublish) < 0)) {
                earliestPublish = event;
                baselineEventId = event.eventId();
            }
        }

        List<DocumentLifecycleEvent> materialized = materializeCorrections(visible);
        Map<String, DocumentLifecycleEvent> materializedById = new HashMap<>();
        for (DocumentLifecycleEvent event : materialized) {
            materializedById.put(event.eventId(), event);
        }
        DocumentLifecycleEvent baseline = baselineEventId == null ? null : materializedById.get(baselineEventId);
        boolean anyMaterializedPublishWithoutStart = baseline != null && baseline.effectiveAt() == null;

        List<DocumentWindowResult.Audit> audit = new ArrayList<>();
        List<DocumentLifecycleEvent> normalized = new ArrayList<>();
        for (DocumentLifecycleEvent event : materialized) {
            if (event.eventType() == DocumentEventType.PUBLISH
                && event.targetProvisionId() == null
                && baselineEventId != null
                && !event.eventId().equals(baselineEventId)) {
                audit.add(new DocumentWindowResult.Audit(
                    TemporalDiagnostics.DUPLICATE_PUBLISH_BASELINE,
                    event.eventId(),
                    "duplicate document PUBLISH baseline"
                ));
                if (event.effectiveAt() != null) {
                    normalized.add(asAmend(event));
                }
                continue;
            }
            normalized.add(event);
        }

        List<DocumentLifecycleEvent> undated = new ArrayList<>();
        List<DocumentLifecycleEvent> dated = new ArrayList<>();
        for (DocumentLifecycleEvent event : normalized) {
            if (event.eventType() == DocumentEventType.PUBLISH && event.effectiveAt() == null) {
                undated.add(event);
            } else {
                dated.add(event);
            }
        }
        undated.sort(RECORDED_ORDER);
        dated.sort(EFFECTIVE_ORDER);
        List<DocumentLifecycleEvent> ordered = new ArrayList<>(undated.size() + dated.size());
        ordered.addAll(undated);
        ordered.addAll(dated);

        List<DocumentLifecycleEvent> documentEvents = new ArrayList<>();
        Map<String, List<DocumentLifecycleEvent>> provisionEvents = new LinkedHashMap<>();
        for (DocumentLifecycleEvent event : ordered) {
            if (event.isDocumentScoped()) {
                documentEvents.add(event);
            } else {
                provisionEvents.computeIfAbsent(event.targetProvisionId(), key -> new ArrayList<>()).add(event);
            }
        }

        ScopeResult documentScope = reduceScope(documentEvents, null, false);
        Map<String, DocumentWindowResult.ProvisionWindow> provisions = new LinkedHashMap<>();
        for (Map.Entry<String, List<DocumentLifecycleEvent>> entry : provisionEvents.entrySet()) {
            String provisionId = entry.getKey();
            DocumentLifecycleEvent last = lastProvisionEvent(ordered, provisionId);
            boolean override = last != null && last.overrideDocumentWindow();
            TimePrecision precision = last == null ? TimePrecision.UNKNOWN : last.precision();
            String sourceEventId = last == null ? null : last.eventId();
            ScopeResult scoped = reduceScope(
                entry.getValue(),
                override ? null : Instant.MIN,
                anyMaterializedPublishWithoutStart
            );
            List<TimeInterval> windows = scoped.windows();
            if (override) {
                audit.add(new DocumentWindowResult.Audit(
                    DocumentWindowResult.AUDIT_PROVISION_OVERRIDE,
                    sourceEventId,
                    "provision " + provisionId + " overrides the document window"
                ));
            } else {
                windows = TemporalIntervals.intersect(windows, documentScope.windows());
            }
            provisions.put(provisionId, new DocumentWindowResult.ProvisionWindow(
                windows,
                scoped.unknown(),
                override,
                precision,
                sourceEventId
            ));
        }

        return new DocumentWindowResult(
            workspaceId,
            documentId,
            documentScope.windows(),
            anyMaterializedPublishWithoutStart,
            provisions,
            audit
        );
    }

    static void validateCorrectionOldValues(List<DocumentLifecycleEvent> existing, DocumentLifecycleEvent correct) {
        if (correct.eventType() != DocumentEventType.CORRECT) {
            return;
        }
        DocumentLifecycleEvent target = null;
        for (DocumentLifecycleEvent event : materializeCorrections(existing)) {
            if (event.eventId().equals(correct.correctsEventId())) {
                target = event;
                break;
            }
        }
        if (target == null) {
            return;
        }
        for (EventCorrection correction : correct.corrections()) {
            if (correction.oldValueJson() == null) {
                continue;
            }
            boolean matches = switch (correction.field()) {
                case EventCorrection.FIELD_EFFECTIVE_AT ->
                    Objects.equals(parseInstant(correction.oldValueJson()), target.effectiveAt());
                case EventCorrection.FIELD_EFFECTIVE_TO ->
                    Objects.equals(parseInstant(correction.oldValueJson()), target.effectiveTo());
                case EventCorrection.FIELD_OVERRIDE_DOCUMENT_WINDOW ->
                    Objects.equals(parseBoolean(correction.oldValueJson()), target.overrideDocumentWindow());
                case EventCorrection.FIELD_PRECISION ->
                    Objects.equals(parsePrecision(correction.oldValueJson()), target.precision());
                default -> throw new TemporalValidationException(
                    TemporalDiagnostics.CORRECTION_FIELD_UNSUPPORTED,
                    "unsupported correction field: " + correction.field()
                );
            };
            if (!matches) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.CORRECTION_OLD_VALUE_MISMATCH,
                    "oldValueJson does not match the materialized value of " + target.eventId()
                );
            }
        }
    }

    static List<DocumentLifecycleEvent> materializeCorrections(List<DocumentLifecycleEvent> visible) {
        Map<String, DocumentLifecycleEvent> allById = new HashMap<>();
        for (DocumentLifecycleEvent event : visible) {
            if (allById.putIfAbsent(event.eventId(), event) != null) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.DOCUMENT_VALIDITY_INCONSISTENT,
                    "duplicate eventId: " + event.eventId()
                );
            }
        }
        List<DocumentLifecycleEvent> corrects = new ArrayList<>();
        for (DocumentLifecycleEvent event : visible) {
            if (event.eventType() == DocumentEventType.CORRECT) {
                corrects.add(event);
            }
        }
        corrects.sort(RECORDED_ORDER);

        Map<String, PatchedEvent> patches = new LinkedHashMap<>();
        for (DocumentLifecycleEvent correct : corrects) {
            DocumentLifecycleEvent target = allById.get(correct.correctsEventId());
            if (target == null) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.CORRECTION_TARGET_MISSING,
                    "CORRECT target is not visible: " + correct.correctsEventId()
                );
            }
            if (target.eventType() == DocumentEventType.CORRECT) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.CORRECTION_CYCLE,
                    "CORRECT must target an original event: " + correct.correctsEventId()
                );
            }
            if (!Objects.equals(target.targetProvisionId(), correct.targetProvisionId())
                || !target.workspaceId().equals(correct.workspaceId())
                || !target.documentId().equals(correct.documentId())) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.CORRECTION_SCOPE_MISMATCH,
                    "CORRECT and target must share a scope"
                );
            }
            PatchedEvent patch = patches.computeIfAbsent(target.eventId(), id -> new PatchedEvent(target));
            for (EventCorrection correction : correct.corrections()) {
                patch.apply(correction);
            }
        }

        List<DocumentLifecycleEvent> result = new ArrayList<>();
        for (DocumentLifecycleEvent event : visible) {
            if (event.eventType() == DocumentEventType.CORRECT) {
                continue;
            }
            PatchedEvent patch = patches.get(event.eventId());
            result.add(patch == null ? event : patch.build());
        }
        return result;
    }

    private static ScopeResult reduceScope(List<DocumentLifecycleEvent> events, Instant baseStart, boolean inheritUnknown) {
        Instant openStart = baseStart;
        Instant pendingEnd = null;
        boolean ended = false;
        boolean unknown = inheritUnknown;
        TimePrecision precision = TimePrecision.UNKNOWN;
        List<TimeInterval> windows = new ArrayList<>();

        for (DocumentLifecycleEvent event : events) {
            precision = event.precision();
            switch (event.eventType()) {
                case PUBLISH -> {
                    if (event.targetProvisionId() != null) {
                        throw new TemporalValidationException(
                            TemporalDiagnostics.PROVISION_PUBLISH_UNSUPPORTED,
                            "provision-level PUBLISH is not supported"
                        );
                    }
                    if (event.effectiveAt() == null) {
                        unknown = true;
                        pendingEnd = event.effectiveTo();
                        continue;
                    }
                    if (openStart != null) {
                        windows.add(close(openStart, minEnd(pendingEnd, event.effectiveAt()), precision));
                    }
                    openStart = event.effectiveAt();
                    pendingEnd = event.effectiveTo();
                    ended = false;
                }
                case AMEND -> {
                    if (openStart != null) {
                        windows.add(close(openStart, minEnd(pendingEnd, event.effectiveAt()), precision));
                    }
                    openStart = event.effectiveAt();
                    pendingEnd = event.effectiveTo();
                    ended = false;
                }
                case SUSPEND -> {
                    if (openStart != null) {
                        windows.add(close(openStart, minEnd(pendingEnd, event.effectiveAt()), precision));
                    }
                    openStart = null;
                }
                case RESUME -> {
                    if (ended) {
                        throw new TemporalValidationException(
                            TemporalDiagnostics.RESUME_AFTER_REPEAL,
                            "cannot resume a repealed or superseded scope"
                        );
                    }
                    if (openStart == null) {
                        if (pendingEnd != null && !pendingEnd.isAfter(event.effectiveAt())) {
                            throw new TemporalValidationException(
                                TemporalDiagnostics.RESUME_AFTER_NATURAL_END,
                                "cannot resume after the natural end"
                            );
                        }
                        openStart = event.effectiveAt();
                    }
                }
                case REPEAL, SUPERSEDE -> {
                    if (openStart != null) {
                        windows.add(close(openStart, minEnd(pendingEnd, event.effectiveAt()), precision));
                    }
                    openStart = null;
                    pendingEnd = null;
                    ended = true;
                }
                case CORRECT -> throw new TemporalValidationException(
                    TemporalDiagnostics.CORRECTION_NOT_MATERIALIZED,
                    "CORRECT events must be materialized before reduction"
                );
            }
        }
        if (openStart != null) {
            windows.add(close(openStart, pendingEnd, precision));
        }
        return new ScopeResult(TemporalIntervals.merge(windows), unknown);
    }

    private static TimeInterval close(Instant start, Instant end, TimePrecision precision) {
        if (end != null && !end.isAfter(start)) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_INVALID_INTERVAL,
                "cannot close window: " + start + " >= " + end
            );
        }
        return new TimeInterval(start, end, precision);
    }

    private static Instant minEnd(Instant pendingEnd, Instant eventAt) {
        if (pendingEnd == null || eventAt.isBefore(pendingEnd)) {
            return eventAt;
        }
        return pendingEnd;
    }

    private static DocumentLifecycleEvent lastProvisionEvent(List<DocumentLifecycleEvent> ordered, String provisionId) {
        DocumentLifecycleEvent last = null;
        for (DocumentLifecycleEvent event : ordered) {
            if (provisionId.equals(event.targetProvisionId())) {
                last = event;
            }
        }
        return last;
    }

    private static DocumentLifecycleEvent asAmend(DocumentLifecycleEvent event) {
        return new DocumentLifecycleEvent(
            event.eventId(),
            event.workspaceId(),
            event.documentId(),
            event.sequence(),
            event.eventKey(),
            DocumentEventType.AMEND,
            event.effectiveAt(),
            event.effectiveTo(),
            event.recordedAt(),
            event.precision(),
            event.sourceDocumentId(),
            null,
            false,
            null,
            List.of(),
            event.validityUnknown(),
            event.reason(),
            event.operator()
        );
    }

    static Instant parseInstant(String json) {
        String value = unquote(json);
        if (value.isEmpty() || "null".equalsIgnoreCase(value)) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException first) {
            try {
                return Instant.ofEpochMilli(Long.parseLong(value));
            } catch (NumberFormatException second) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.CORRECTION_FIELD_UNSUPPORTED,
                    "invalid instant value: " + json
                );
            }
        }
    }

    static boolean parseBoolean(String json) {
        String value = unquote(json);
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value)) {
            return false;
        }
        throw new TemporalValidationException(
            TemporalDiagnostics.CORRECTION_FIELD_UNSUPPORTED,
            "invalid boolean value: " + json
        );
    }

    static TimePrecision parsePrecision(String json) {
        String value = unquote(json);
        try {
            return TimePrecision.valueOf(value.toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new TemporalValidationException(
                TemporalDiagnostics.CORRECTION_FIELD_UNSUPPORTED,
                "invalid precision value: " + json
            );
        }
    }

    private static String unquote(String json) {
        if (json == null) {
            return "";
        }
        String value = json.strip();
        if (value.length() >= 2 && value.charAt(0) == '"' && value.charAt(value.length() - 1) == '"') {
            value = value.substring(1, value.length() - 1);
        }
        return value;
    }

    private record ScopeResult(List<TimeInterval> windows, boolean unknown) {
    }

    private static final class PatchedEvent {

        private final DocumentLifecycleEvent original;
        private Instant effectiveAt;
        private Instant effectiveTo;
        private boolean overrideDocumentWindow;
        private TimePrecision precision;

        private PatchedEvent(DocumentLifecycleEvent original) {
            this.original = original;
            this.effectiveAt = original.effectiveAt();
            this.effectiveTo = original.effectiveTo();
            this.overrideDocumentWindow = original.overrideDocumentWindow();
            this.precision = original.precision();
        }

        private void apply(EventCorrection correction) {
            switch (correction.field()) {
                case EventCorrection.FIELD_EFFECTIVE_AT -> effectiveAt = parseInstant(correction.newValueJson());
                case EventCorrection.FIELD_EFFECTIVE_TO -> effectiveTo = parseInstant(correction.newValueJson());
                case EventCorrection.FIELD_OVERRIDE_DOCUMENT_WINDOW ->
                    overrideDocumentWindow = parseBoolean(correction.newValueJson());
                case EventCorrection.FIELD_PRECISION -> precision = parsePrecision(correction.newValueJson());
                default -> throw new TemporalValidationException(
                    TemporalDiagnostics.CORRECTION_FIELD_UNSUPPORTED,
                    "unsupported correction field: " + correction.field()
                );
            }
        }

        private DocumentLifecycleEvent build() {
            return original.withEffective(effectiveAt, effectiveTo, overrideDocumentWindow, precision);
        }
    }
}
