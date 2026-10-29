package io.github.lightrag.temporal;

/**
 * Lifecycle of one registered source replacement.
 *
 * <p>{@code REGISTERED} means the platform already removed (or is about to remove) the listed
 * chunks and the assertions they produced have not been converged yet. {@code APPLIED} means every
 * assertion sourced only from those chunks has been retracted and the affected projections were
 * rewritten. {@code FAILED} is terminal and only set when the owning task gave up retrying; a later
 * full re-materialization of the document still converges the same operation because retraction is
 * idempotent.</p>
 */
public enum ReplacementStatus {
    REGISTERED,
    APPLIED,
    FAILED
}
