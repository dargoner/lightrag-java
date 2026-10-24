package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.Objects;

/**
 * Half-open validity interval {@code [from, to)}. A null {@code to} means open-ended.
 */
public record TimeInterval(Instant from, Instant to, TimePrecision precision) {

    public TimeInterval {
        from = Objects.requireNonNull(from, "from");
        if (to != null && !from.isBefore(to)) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_INVALID_INTERVAL,
                "interval start must be strictly before end: " + from + " >= " + to
            );
        }
        precision = precision == null ? TimePrecision.UNKNOWN : precision;
    }

    public boolean isOpenEnded() {
        return to == null;
    }

    public boolean contains(Instant instant) {
        Objects.requireNonNull(instant, "instant");
        return !instant.isBefore(from) && (to == null || instant.isBefore(to));
    }

    public boolean overlaps(Instant rangeFrom, Instant rangeTo) {
        Objects.requireNonNull(rangeFrom, "rangeFrom");
        Objects.requireNonNull(rangeTo, "rangeTo");
        if (!rangeFrom.isBefore(rangeTo)) {
            return false;
        }
        return from.isBefore(rangeTo) && (to == null || rangeFrom.isBefore(to));
    }
}
