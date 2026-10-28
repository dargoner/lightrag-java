package io.github.lightrag.temporal;

import java.time.Duration;
import java.util.Objects;

/**
 * Request-scoped budget for temporal pair resolution.
 *
 * <p>One instance is shared by every pair resolved for a single query, so repeated pairs cannot
 * multiply the physical read allowance. The deadline uses a monotonic clock; an interrupt is never
 * converted into a partial result.
 */
public final class TemporalResolutionBudget {

    private final TemporalPairResolutionLimits limits;
    private final java.util.function.LongSupplier nanoClock;
    private final long startedNanos;
    private int storePagesRead;
    private int rawAssertionsRead;

    public TemporalResolutionBudget(TemporalPairResolutionLimits limits) {
        this(limits, System::nanoTime);
    }

    TemporalResolutionBudget(TemporalPairResolutionLimits limits, java.util.function.LongSupplier nanoClock) {
        this.limits = Objects.requireNonNull(limits, "limits");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        this.startedNanos = nanoClock.getAsLong();
    }

    public TemporalPairResolutionLimits limits() {
        return limits;
    }

    public int storePagesRead() {
        return storePagesRead;
    }

    public int rawAssertionsRead() {
        return rawAssertionsRead;
    }

    /** Called immediately before every store read; cancellation wins over returning stale edges. */
    public void checkBeforeStoreCall() {
        if (Thread.currentThread().isInterrupted()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_SCAN_INCOMPLETE,
                "temporal pair resolution was interrupted"
            );
        }
        Duration elapsed = Duration.ofNanos(nanoClock.getAsLong() - startedNanos);
        if (elapsed.compareTo(limits.deadline()) >= 0) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_SCAN_INCOMPLETE,
                "temporal pair resolution exceeded its deadline of " + limits.deadline().toMillis() + "ms"
            );
        }
    }

    /** Records one completed page; request-wide limits fail instead of returning partial edges. */
    public void afterPage(int pageAssertions) {
        storePagesRead++;
        rawAssertionsRead += pageAssertions;
        if (storePagesRead > limits.maxStorePagesPerRequest()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_SCAN_INCOMPLETE,
                "temporal pair resolution exceeded " + limits.maxStorePagesPerRequest() + " store pages"
            );
        }
        if (rawAssertionsRead > limits.maxRawAssertionsPerRequest()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_SCAN_INCOMPLETE,
                "temporal pair resolution read more than " + limits.maxRawAssertionsPerRequest()
                    + " raw assertions"
            );
        }
    }

}
