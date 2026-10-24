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
}
