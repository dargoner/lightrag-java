package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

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
}
