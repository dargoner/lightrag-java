package io.github.lightrag.temporal.query;

import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalValidationException;

import java.time.Instant;
import java.util.function.Function;

/**
 * Supplies the transitive alias resolution that was in force at a transaction time. Implementations
 * must follow merge chains and reject cycles instead of picking an arbitrary direction.
 *
 * <p>Cycles must fail with {@link TemporalValidationException} using
 * {@link TemporalDiagnostics#TEMPORAL_ALIAS_CYCLE}; the query engine propagates that diagnostic
 * instead of masking it with the source fact id.</p>
 */
@FunctionalInterface
public interface AliasSnapshotProvider {

    Function<String, String> at(Instant knownAsOf);
}
