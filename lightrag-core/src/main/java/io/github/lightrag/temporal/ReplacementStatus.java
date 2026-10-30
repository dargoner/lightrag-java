package io.github.lightrag.temporal;

import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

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
    FAILED;

    /** Every status a retention sweep may remove; {@link #REGISTERED} is deliberately absent. */
    public static final Set<ReplacementStatus> TERMINAL =
        Set.copyOf(EnumSet.of(APPLIED, FAILED));

    public boolean terminal() {
        return this == APPLIED || this == FAILED;
    }

    /**
     * Validates a retention status filter: only terminal statuses are removable and the filter
     * must not be empty. Returns the statuses in a stable order for deterministic SQL parameters.
     */
    public static List<ReplacementStatus> terminalStatuses(Set<ReplacementStatus> statuses) {
        Objects.requireNonNull(statuses, "statuses");
        List<ReplacementStatus> normalized = statuses.stream()
            .filter(Objects::nonNull)
            .filter(ReplacementStatus::terminal)
            .sorted()
            .toList();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("statuses must contain a terminal status");
        }
        return normalized;
    }
}
