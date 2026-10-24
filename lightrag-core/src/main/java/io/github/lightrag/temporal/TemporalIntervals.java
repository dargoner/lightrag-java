package io.github.lightrag.temporal;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Deterministic interval arithmetic shared by extraction, storage and query.
 */
public final class TemporalIntervals {

    private static final Comparator<TimeInterval> BY_START =
        Comparator.comparing(TimeInterval::from).thenComparing(TimeInterval::to, Comparator.nullsLast(Comparator.naturalOrder()));

    private TemporalIntervals() {
    }

    /**
     * Normalizes a textual date at the given precision to a half-open bucket in the supplied zone.
     */
    public static TimeInterval bucket(Instant anchor, TimePrecision precision, ZoneId zone) {
        Objects.requireNonNull(anchor, "anchor");
        Objects.requireNonNull(zone, "zone");
        Objects.requireNonNull(precision, "precision");
        if (precision == TimePrecision.UNKNOWN) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_INVALID_INTERVAL,
                "cannot build a bucket with UNKNOWN precision"
            );
        }
        ZonedDateTime zoned = anchor.atZone(zone);
        ZonedDateTime start;
        ZonedDateTime end;
        switch (precision) {
            case YEAR -> {
                LocalDate date = zoned.toLocalDate().withDayOfYear(1);
                start = date.atStartOfDay(zone);
                end = start.plusYears(1);
            }
            case MONTH -> {
                LocalDate date = zoned.toLocalDate().withDayOfMonth(1);
                start = date.atStartOfDay(zone);
                end = start.plusMonths(1);
            }
            case DAY -> {
                start = zoned.toLocalDate().atStartOfDay(zone);
                end = start.plusDays(1);
            }
            case HOUR -> {
                start = zoned.truncatedTo(ChronoUnit.HOURS);
                end = start.plusHours(1);
            }
            case MINUTE -> {
                start = zoned.truncatedTo(ChronoUnit.MINUTES);
                end = start.plusMinutes(1);
            }
            case SECOND -> {
                start = zoned.truncatedTo(ChronoUnit.SECONDS);
                end = start.plusSeconds(1);
            }
            default -> throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_INVALID_INTERVAL,
                "unsupported precision " + precision
            );
        }
        return new TimeInterval(start.toInstant(), end.toInstant(), precision);
    }

    /**
     * Merges overlapping and adjacent intervals. Disjoint gaps are preserved.
     */
    public static List<TimeInterval> merge(List<TimeInterval> intervals) {
        if (intervals == null || intervals.isEmpty()) {
            return List.of();
        }
        List<TimeInterval> sorted = new ArrayList<>(intervals);
        sorted.sort(BY_START);
        List<TimeInterval> merged = new ArrayList<>();
        TimeInterval current = null;
        for (TimeInterval next : sorted) {
            if (current == null) {
                current = next;
                continue;
            }
            if (current.to() == null || !next.from().isAfter(current.to())) {
                Instant end = current.to() == null || next.to() == null ? null : later(current.to(), next.to());
                current = new TimeInterval(current.from(), end, earlierPrecision(current.precision(), next.precision()));
                continue;
            }
            merged.add(current);
            current = next;
        }
        if (current != null) {
            merged.add(current);
        }
        return List.copyOf(merged);
    }

    public static TimeInterval intersect(TimeInterval left, TimeInterval right) {
        Instant from = later(left.from(), right.from());
        Instant to;
        if (left.to() == null) {
            to = right.to();
        } else if (right.to() == null) {
            to = left.to();
        } else {
            to = earlier(left.to(), right.to());
        }
        if (to != null && !from.isBefore(to)) {
            return null;
        }
        return new TimeInterval(from, to, earlierPrecision(left.precision(), right.precision()));
    }

    public static List<TimeInterval> intersect(List<TimeInterval> windows, List<TimeInterval> clip) {
        List<TimeInterval> result = new ArrayList<>();
        for (TimeInterval window : windows) {
            for (TimeInterval bound : clip) {
                TimeInterval intersection = intersect(window, bound);
                if (intersection != null) {
                    result.add(intersection);
                }
            }
        }
        return merge(result);
    }

    public static boolean anyContains(List<TimeInterval> windows, Instant instant) {
        if (windows == null) {
            return false;
        }
        for (TimeInterval window : windows) {
            if (window.contains(instant)) {
                return true;
            }
        }
        return false;
    }

    public static boolean anyOverlaps(List<TimeInterval> windows, Instant from, Instant to) {
        if (windows == null) {
            return false;
        }
        for (TimeInterval window : windows) {
            if (window.overlaps(from, to)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Earliest known boundary of a window set, ignoring open ends. Returns null when no lower boundary exists.
     */
    public static Instant earliestFrom(List<TimeInterval> windows) {
        if (windows == null || windows.isEmpty()) {
            return null;
        }
        Instant result = null;
        for (TimeInterval window : windows) {
            if (result == null || window.from().isBefore(result)) {
                result = window.from();
            }
        }
        return result;
    }

    public static Instant later(Instant left, Instant right) {
        return left.isAfter(right) ? left : right;
    }

    public static Instant earlier(Instant left, Instant right) {
        return left.isBefore(right) ? left : right;
    }

    public static TimePrecision earlierPrecision(TimePrecision left, TimePrecision right) {
        return rank(left) <= rank(right) ? left : right;
    }

    private static int rank(TimePrecision precision) {
        return switch (precision) {
            case YEAR -> 0;
            case MONTH -> 1;
            case DAY -> 2;
            case HOUR -> 3;
            case MINUTE -> 4;
            case SECOND -> 5;
            case UNKNOWN -> 6;
        };
    }
}
