package io.github.lightrag.temporal;

import java.time.Duration;
import java.util.Objects;

/**
 * Build-time bounds for resolving one ordinary relation pair to its temporal predicate edges.
 *
 * <p>These are physical-read budgets, not result limits: a page that reads many raw assertions and
 * contributes no edge still consumes the budget. The defaults come from the temporal retrieval
 * design; callers may tune them, but no value may disable a bound.
 */
public record TemporalPairResolutionLimits(
    int storePageSize,
    int maxStorePagesPerPair,
    int maxRawAssertionsPerPair,
    int maxRawAssertionsPerRequest,
    int maxStorePagesPerRequest,
    Duration deadline
) {

    public TemporalPairResolutionLimits {
        if (storePageSize <= 0
            || maxStorePagesPerPair <= 0
            || maxRawAssertionsPerPair <= 0
            || maxRawAssertionsPerRequest <= 0
            || maxStorePagesPerRequest <= 0) {
            throw new IllegalArgumentException("pair resolution limits must be positive");
        }
        Objects.requireNonNull(deadline, "deadline");
        if (deadline.isNegative() || deadline.isZero()) {
            throw new IllegalArgumentException("deadline must be positive");
        }
    }

    public static TemporalPairResolutionLimits defaults() {
        return new TemporalPairResolutionLimits(
            200,
            100,
            10_000,
            50_000,
            5_000,
            Duration.ofSeconds(30)
        );
    }
}
