package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Lease-based outbox with conditional completion. Implementations must return
 * {@code false} when the lease owner/generation no longer matches.
 */
public interface RelationProjectionOutbox {

    void enqueue(ProjectionEvent event);

    List<ProjectionEvent> claim(String workspaceId, int batchSize, String leaseOwner, Instant leaseUntil);

    /**
     * True while the given owner/generation still holds a live (non-expired) lease.
     */
    boolean isLeaseValid(String workspaceId, String eventId, String leaseOwner, long leaseGeneration);

    /**
     * Executes a projection mutation while the lease is still held. Implementations must validate
     * the lease inside the same critical section that guards {@link #claim}, so a lease cannot
     * expire and be reclaimed between validation and the mutation. Returns empty when the lease is
     * no longer held and the action was not run.
     */
    <T> Optional<T> withLease(
        String workspaceId,
        String eventId,
        String leaseOwner,
        long leaseGeneration,
        Supplier<T> action
    );

    boolean markProcessed(String workspaceId, String eventId, String leaseOwner, long leaseGeneration, Instant at);

    boolean markFailed(
        String workspaceId,
        String eventId,
        String leaseOwner,
        long leaseGeneration,
        String error,
        Instant nextAttemptAt
    );

    boolean releaseLease(String workspaceId, String eventId, String leaseOwner, long leaseGeneration);

    long lag(String workspaceId);

    /**
     * Durably records that the projection write for an event may reach a store that cannot fence
     * it. A store without a conditional write must set this marker before its remote write, so a
     * crash before the acknowledgement leaves the edge quarantined instead of silently trusted.
     *
     * <p>The marker must not require a live lease: a writer that already lost its lease is exactly
     * the process whose delayed write the marker protects against. Marking again after the event
     * was acknowledged is safe and hides the edge until a verified recovery clears it.</p>
     *
     * @return {@code false} when the event row does not exist and the obligation was not recorded
     */
    default boolean markProjectionUncertain(String workspaceId, String eventId) {
        throw new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
            "recording projection obligations is not supported by " + getClass().getSimpleName()
        );
    }

    /**
     * Edges whose projection write is still unresolved. Callers restore a quarantine barrier from
     * this set before claiming any event, because an unsafe write may have reached the remote side
     * even though no projection incident was recorded.
     */
    default java.util.Set<String> unsettledProjectionEdges(String workspaceId) {
        throw new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
            "listing projection obligations is not supported by " + getClass().getSimpleName()
        );
    }

    /**
     * Clears every unresolved obligation of an edge after a recovery proved the old writer cannot
     * still deliver its write. Returns {@code false} when the marker could not be removed.
     */
    default boolean clearProjectionUncertain(String workspaceId, String edgeId) {
        throw new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
            "clearing projection obligations is not supported by " + getClass().getSimpleName()
        );
    }

    /**
     * Monotonic revision of obligation transitions: marking an event uncertain, and clearing the
     * uncertainty after an acknowledgement or a verified recovery.
     *
     * <p>Readers bracket a payload read with two samples and only trust the captured payload when
     * the revision did not move. The value must be durable and visible to every process; a stale
     * read model can be written under an obligation whose admission and clear both fall inside one
     * read window. Implementations must advance the revision atomically with the transition, or
     * before it becomes visible.</p>
     */
    long quarantineRevision(String workspaceId);

    /** Returns every event in the workspace, including processed and dead-lettered rows. */
    default List<ProjectionEvent> list(String workspaceId) {
        throw new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
            "listing outbox events is not supported by " + getClass().getSimpleName()
        );
    }

    /**
     * Replaces the workspace outbox with the captured events. Restored events start pending: leases
     * and attempt counters are execution state, not durable history, and replays are fenced by the
     * projection version. Implementations must ignore duplicate event keys.
     */
    default void replaceAll(String workspaceId, List<ProjectionEvent> events) {
        throw new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
            "replacing outbox events is not supported by " + getClass().getSimpleName()
        );
    }
}
