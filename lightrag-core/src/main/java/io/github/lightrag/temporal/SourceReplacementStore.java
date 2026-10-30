package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Durable ledger of source replacements.
 *
 * <p>A replacement is registered by the platform <em>before</em> it deletes the old chunks and is
 * converged by the SDK at the end of the next successful document-level materialization. The
 * ledger, not an in-process list, is what makes repeated submission, a crash between delete and
 * re-ingest, and a retried projection all converge to the same end state.</p>
 *
 * <p>Implementations must scope every operation by workspace and must treat
 * {@code (workspaceId, operationId)} as the idempotency key.</p>
 */
public interface SourceReplacementStore {

    /**
     * Registers a replacement, or merges into the existing record of the same operation.
     *
     * <p>Re-registering is expected on retries: a first attempt may have already deleted the
     * chunks, so the retry observes an empty chunk set. The stored chunk ids must therefore be
     * unioned, never replaced, while identity fields (reason, actor, task, registration time) keep
     * their first value. A terminal operation is returned unchanged.</p>
     *
     * @return the stored record after the merge
     */
    SourceReplacement register(SourceReplacement replacement);

    Optional<SourceReplacement> find(String workspaceId, String operationId);

    /**
     * Returns replacements of {@code documentId} that still need convergence, oldest first.
     */
    List<SourceReplacement> findPending(String workspaceId, String documentId);

    /**
     * Returns every replacement of {@code documentId} in any status, oldest first. Retry recovery
     * needs the FAILED rows that {@link #findPending} deliberately excludes.
     */
    List<SourceReplacement> findByDocument(String workspaceId, String documentId);

    /**
     * Returns every replacement of the workspace that still needs convergence, oldest first. Used by
     * terminal-state reconciliation.
     */
    List<SourceReplacement> findRegistered(String workspaceId);

    /**
     * Returns every replacement of the workspace, oldest first. Used for diagnostics and tests.
     */
    List<SourceReplacement> findAll(String workspaceId);

    /**
     * Marks a registered operation as applied. Conditional: an operation that already reached a
     * terminal status is not reopened.
     *
     * @return {@code true} when this call performed the transition
     */
    boolean markApplied(String workspaceId, String operationId, Instant at);

    /**
     * Records a terminal failure together with its reason. Only the owning task may abandon an
     * operation; convergence itself never fails an operation without evidence.
     *
     * @return {@code true} when this call performed the transition
     */
    boolean markFailed(String workspaceId, String operationId, Instant at, String reason);

    /**
     * Reopens one FAILED operation so a formal retry of its owning task can converge the original
     * replaced chunk set again.
     *
     * <p>Only a FAILED row reopens: APPLIED operations already converged, and REGISTERED rows are
     * pending anyway. The persisted chunk set, identity fields and registration time are preserved;
     * only the terminal marker is cleared, so the retried attempt picks up exactly the sources the
     * failed attempt deleted. Implementations never reopen an operation from an unrelated task.</p>
     *
     * @return {@code true} when this call performed the transition
     */
    boolean reopenFailedForRetry(String workspaceId, String operationId, Instant at);

    /**
     * Deletes at most {@code limit} terminal rows of the requested statuses whose completion time is
     * older than the cutoff.
     *
     * <p>Pending rows are never removable, so a later materialization can still converge them. The
     * status filter lets callers keep {@link ReplacementStatus#FAILED} rows, which are the durable
     * record a formal retry needs, for longer than {@link ReplacementStatus#APPLIED} rows that no
     * longer hold any recovery value.</p>
     *
     * @param limit    maximum rows deleted by this call; must be positive
     * @param statuses terminal statuses this call may remove; must not be empty
     * @return number of rows deleted
     */
    long deleteTerminalBefore(
        String workspaceId,
        Instant cutoff,
        int limit,
        Set<ReplacementStatus> statuses
    );

    /**
     * Deletes {@link ReplacementStatus#APPLIED} and {@link ReplacementStatus#FAILED} terminal rows
     * with a batch bound.
     */
    default long deleteTerminalBefore(String workspaceId, Instant cutoff, int limit) {
        return deleteTerminalBefore(workspaceId, cutoff, limit, ReplacementStatus.TERMINAL);
    }

    /**
     * Deletes terminal rows without a batch bound. Callers that sweep a shared table should use
     * {@link #deleteTerminalBefore(String, Instant, int)} instead.
     */
    default long deleteTerminalBefore(String workspaceId, Instant cutoff) {
        return deleteTerminalBefore(workspaceId, cutoff, Integer.MAX_VALUE);
    }

    /**
     * Deletes at most {@code limit} terminal rows of the requested statuses whose completion time is
     * older than the cutoff, across every workspace of the table.
     *
     * <p>Retention is a property of the shared table, not of one workspace: a workspace whose owning
     * knowledge base no longer exists is not enumerable from the caller's side, but its expired rows
     * must still be removed. Pending rows are never removable, and the status filter keeps
     * {@link ReplacementStatus#FAILED} rows for their longer retention window.</p>
     *
     * @return number of rows deleted
     */
    long purgeTerminalBefore(Instant cutoff, int limit, Set<ReplacementStatus> statuses);

    /**
     * Deletes {@link ReplacementStatus#APPLIED} and {@link ReplacementStatus#FAILED} terminal rows
     * across every workspace with a batch bound.
     */
    default long purgeTerminalBefore(Instant cutoff, int limit) {
        return purgeTerminalBefore(cutoff, limit, ReplacementStatus.TERMINAL);
    }

    /**
     * Returns the distinct workspaces that still hold {@link ReplacementStatus#REGISTERED} rows.
     *
     * <p>Reconciliation must reach every open operation, including those of a workspace whose
     * knowledge base has been deleted: such an operation can never converge on its own, so the
     * sweeper has to observe it, abandon it after the grace window, and let retention expire it.</p>
     */
    List<String> findRegisteredWorkspaces();
}
