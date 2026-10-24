package io.github.lightrag.temporal.document;

import io.github.lightrag.temporal.TemporalIntervals;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimePrecision;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Deterministic replay result of a document lifecycle event stream.
 */
public record DocumentWindowResult(
    String workspaceId,
    String documentId,
    List<TimeInterval> windows,
    boolean validityUnknown,
    Map<String, ProvisionWindow> provisions,
    List<Audit> audit
) {
    public static final String AUDIT_PROVISION_OVERRIDE = "PROVISION_OVERRIDE_DOCUMENT_WINDOW";

    public DocumentWindowResult {
        windows = TemporalIntervals.merge(windows);
        provisions = provisions == null
            ? Map.of()
            : Collections.unmodifiableMap(new LinkedHashMap<>(provisions));
        audit = audit == null ? List.of() : List.copyOf(audit);
    }

    public boolean inForceAt(Instant instant) {
        return TemporalIntervals.anyContains(windows, instant);
    }

    public record Audit(String code, String eventId, String detail) {
    }

    public record ProvisionWindow(
        List<TimeInterval> windows,
        boolean validityUnknown,
        boolean overrideDocumentWindow,
        TimePrecision precision,
        String sourceEventId
    ) {
        public ProvisionWindow {
            windows = TemporalIntervals.merge(windows);
            precision = precision == null ? TimePrecision.UNKNOWN : precision;
        }

        public boolean inForceAt(Instant instant) {
            return TemporalIntervals.anyContains(windows, instant);
        }

        public List<TimeInterval> inForceWindows() {
            return windows;
        }
    }
}
