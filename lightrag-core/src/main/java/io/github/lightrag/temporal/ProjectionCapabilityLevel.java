package io.github.lightrag.temporal;

/**
 * Remote write capability of a predicate-level edge projection store, matching the A/B/C matrix in
 * §9.3 of the bitemporal plan.
 *
 * <p>The level is a promise about what the backend can guarantee, not about what the adapter
 * happens to implement:</p>
 * <ul>
 *   <li>{@link #A}: conditional write plus a durable tombstone retaining the fencing key. A writer
 *       that lost its lease may still land before the newer writer, but it can never overwrite the
 *       newer revision afterwards;</li>
 *   <li>{@link #B}: conditional write without a reliable tombstone. Only predicates that never
 *       delete may use it; once an edge needs deletion the projection must be treated as C;</li>
 *   <li>{@link #C}: no conditional write guarantee. Only a single writer may be active; conditional
 *       rejection is best effort and recovery requires process isolation plus a rebuild.</li>
 * </ul>
 */
public enum ProjectionCapabilityLevel {
    A,
    B,
    C;

    /** Whether the backend compares {@code (sourceWatermark, projectionVersion)} before writing. */
    public boolean conditionalWrite() {
        return this != C;
    }

    /** Whether deletes keep the fencing key instead of physically forgetting the edge. */
    public boolean tombstone() {
        return this == A;
    }

    /** Whether exactly one projection writer may target the backend at a time. */
    public boolean requiresSingleWriter() {
        return this == C;
    }
}
