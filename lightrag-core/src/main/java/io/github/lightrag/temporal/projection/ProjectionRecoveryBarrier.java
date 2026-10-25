package io.github.lightrag.temporal.projection;

import io.github.lightrag.temporal.ProjectionCapability;
import io.github.lightrag.temporal.ProjectionCapabilityLevel;
import io.github.lightrag.temporal.ProjectionIncident;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Tracks predicate-level edges whose remote projection can no longer be trusted and gates reads
 * until a safe recovery barrier has been proven.
 *
 * <p>The barrier mirrors §7.4 of the temporal plan:</p>
 * <ul>
 *   <li>level A fences every write and keeps a durable tombstone, so a rebuild restores it;</li>
 *   <li>level B fences upserts but cannot tombstone, so the first delete downgrades the edge to C.
 *       A rebuild alone never re-enables reads; only upgrading the store to level A does;</li>
 *   <li>level C loses its only guarantee after a lost lease. Reads stay bypassed until the old
 *       executor is provably isolated <em>and</em> the remote side has confirmed that accepted
 *       requests are drained or terminated, and a verified rebuild has completed.</li>
 * </ul>
 *
 * <p>A process restart is not evidence by itself: the registry keeps incidents until an explicit
 * recovery attempt succeeds, and callers are expected to restore incidents from durable storage
 * before serving reads.</p>
 */
public final class ProjectionRecoveryBarrier {

    public enum Reason {
        /** A level-B store had to delete an edge it can no longer fence. */
        DELETE_ON_UNSAFE_LEVEL,
        /** A single-writer store lost its writer lease. */
        LEASE_LOST
    }

    /**
     * Proof collected before reads are re-enabled.
     *
     * @param processIsolated every old executor is stopped and confirmed exited
     * @param remoteDrained   accepted remote requests are executed or terminated, verified remotely
     * @param rebuilt         the edge was rebuilt from the assertion layer
     * @param verified        the rebuilt version and edge count were checked
     */
    public record Evidence(
        boolean processIsolated,
        boolean remoteDrained,
        boolean rebuilt,
        boolean verified,
        String detail
    ) {
        public Evidence {
            detail = detail == null ? "" : detail;
        }

        public static Evidence rebuildVerified(String detail) {
            return new Evidence(false, false, true, true, detail);
        }

        public static Evidence isolatedDrainedAndRebuilt(String detail) {
            return new Evidence(true, true, true, true, detail);
        }

        /** A level-C recovery needs both halves of the barrier plus a verified rebuild. */
        public boolean provesLevelCBarrier() {
            return processIsolated && remoteDrained && rebuilt && verified;
        }
    }

    /** A blocked projection edge and why it must not be read. */
    public record Incident(
        String workspaceId,
        String edgeId,
        ProjectionCapabilityLevel level,
        Reason reason,
        String detail
    ) {
        public Incident {
            reason = Objects.requireNonNull(reason, "reason");
            detail = detail == null ? "" : detail;
        }
    }

    /**
     * A protection write that failed after its observation was registered. The edge stays blocked
     * in memory, and this record is retried before ordinary consumption skips the edge so a
     * transient registry outage does not leave the protection only in memory.
     */
    public record PendingProtection(
        String workspaceId,
        String edgeId,
        ProjectionIncident.Reason reason,
        long sourceWatermark,
        long projectionVersion,
        Instant recordedAt
    ) {
        public PendingProtection {
            Objects.requireNonNull(workspaceId, "workspaceId");
            Objects.requireNonNull(edgeId, "edgeId");
            Objects.requireNonNull(reason, "reason");
            Objects.requireNonNull(recordedAt, "recordedAt");
        }
    }

    private final Map<String, Incident> incidents = new LinkedHashMap<>();
    private final Map<String, PendingProtection> pendingProtections = new LinkedHashMap<>();
    /**
     * Counts observations registered per edge. Recovery captures it before validating and only
     * clears a matching generation, so an incident registered while the durable write is still in
     * flight cannot be erased by a recovery that validated the previous state.
     */
    private final Map<String, Long> generations = new LinkedHashMap<>();
    /**
     * Observation writes that started but have not returned yet. An observation registers here
     * before its durable write, and recovery refuses to clear while one is in flight, so a record
     * cannot be erased between its registration and its persistence.
     */
    private final Map<String, Integer> pendingObservations = new LinkedHashMap<>();
    /**
     * Monotonic counter of every barrier transition of a workspace. A reader samples it around a
     * payload read so an incident that is registered and cleared inside the read window still
     * invalidates the captured batch.
     */
    private final Map<String, Long> revisions = new LinkedHashMap<>();

    /**
     * Marks a level-B delete as unsafe: the edge is treated as level C from now on. Callers that
     * are about to persist the incident must use {@link #beginDeleteUnsafeObservation} so the
     * observation and its pending write are registered together.
     */
    public synchronized Incident markDeleteUnsafe(String workspaceId, String edgeId, String detail) {
        return record(new Incident(
            workspaceId, edgeId, ProjectionCapabilityLevel.C, Reason.DELETE_ON_UNSAFE_LEVEL, detail
        ), true);
    }

    /**
     * Marks a single-writer projection as dirty after its lease was lost. Callers that are about to
     * persist the incident must use {@link #beginLeaseLostObservation} so the observation and its
     * pending write are registered together.
     */
    public synchronized Incident markLeaseLost(String workspaceId, String edgeId, String detail) {
        return record(new Incident(
            workspaceId, edgeId, ProjectionCapabilityLevel.C, Reason.LEASE_LOST, detail
        ), true);
    }

    /**
     * Registers a level-B delete observation together with its pending durable write in one
     * monitor acquisition. Separating the two would leave a window in which recovery sees the
     * registration but no pending write, clears the previous durable record, and a crash before
     * the new write lands leaves the edge unprotected after a restart.
     */
    public synchronized Incident beginDeleteUnsafeObservation(
        String workspaceId,
        String edgeId,
        String detail
    ) {
        Incident incident = record(new Incident(
            workspaceId, edgeId, ProjectionCapabilityLevel.C, Reason.DELETE_ON_UNSAFE_LEVEL, detail
        ), true);
        pendingObservations.merge(key(workspaceId, edgeId), 1, Integer::sum);
        return incident;
    }

    /** Registers a lease-loss observation and its pending durable write atomically. */
    public synchronized Incident beginLeaseLostObservation(
        String workspaceId,
        String edgeId,
        String detail
    ) {
        Incident incident = record(new Incident(
            workspaceId, edgeId, ProjectionCapabilityLevel.C, Reason.LEASE_LOST, detail
        ), true);
        pendingObservations.merge(key(workspaceId, edgeId), 1, Integer::sum);
        return incident;
    }

    /** Restores incidents captured from durable storage (for example after a process restart). */
    public synchronized void restore(Incident incident) {
        record(Objects.requireNonNull(incident, "incident"), false);
    }

    public synchronized Optional<Incident> incident(String workspaceId, String edgeId) {
        return Optional.ofNullable(incidents.get(key(workspaceId, edgeId)));
    }

    public synchronized boolean isReadable(String workspaceId, String edgeId) {
        return !incidents.containsKey(key(workspaceId, edgeId));
    }

    public synchronized boolean requiresAssertionFallback(String workspaceId) {
        for (Incident incident : incidents.values()) {
            if (incident.workspaceId().equals(workspaceId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Monotonic revision of this workspace's barrier transitions. Readers compare it before and
     * after a payload read; a change means an incident may have existed while the payload was
     * captured even though both quarantine samples agree.
     */
    public synchronized long revision(String workspaceId) {
        return revisions.getOrDefault(Objects.requireNonNull(workspaceId, "workspaceId"), 0L);
    }

    private void bumpRevision(String workspaceId) {
        revisions.merge(workspaceId, 1L, Long::sum);
    }

    public synchronized Set<String> blockedEdges(String workspaceId) {
        Set<String> blocked = new LinkedHashSet<>();
        for (Incident incident : incidents.values()) {
            if (incident.workspaceId().equals(workspaceId)) {
                blocked.add(incident.edgeId());
            }
        }
        return Set.copyOf(blocked);
    }

    /**
     * Checks the evidence against the recorded incident without clearing it. Callers that also have
     * to remove a durable record must keep the barrier until that removal succeeded; clearing the
     * in-memory entry first would let ordinary consumption resume and let a retry present weaker
     * evidence.
     *
     * @return {@code true} when the recorded reason accepts the evidence, or when nothing is blocked
     */
    public synchronized boolean permits(
        String workspaceId,
        String edgeId,
        ProjectionCapability capability,
        Evidence evidence
    ) {
        Objects.requireNonNull(capability, "capability");
        Objects.requireNonNull(evidence, "evidence");
        Incident incident = incidents.get(key(workspaceId, edgeId));
        if (incident == null) {
            return true;
        }
        // The recorded reason decides what proof is needed; the caller-supplied capability only
        // says what the store can do now. A former unconditional writer that lost its lease may
        // still have accepted requests in flight, so upgrading the descriptor to A does not
        // replace the isolation + drain barrier.
        return switch (incident.reason()) {
            case DELETE_ON_UNSAFE_LEVEL ->
                capability.level() == ProjectionCapabilityLevel.A && evidence.rebuilt() && evidence.verified();
            case LEASE_LOST -> evidence.provesLevelCBarrier();
        };
    }

    /** Removes the in-memory entry after the durable incident was cleared. */
    public synchronized void clear(String workspaceId, String edgeId) {
        if (incidents.remove(key(workspaceId, edgeId)) != null) {
            bumpRevision(workspaceId);
        }
    }

    /**
     * Returns the observation generation of an edge. Recovery reads it before validating so a
     * concurrent {@link #markLeaseLost} or {@link #markDeleteUnsafe} invalidates the clear.
     */
    public synchronized long generation(String workspaceId, String edgeId) {
        return generations.getOrDefault(key(workspaceId, edgeId), 0L);
    }

    /**
     * Removes the in-memory entry only when the edge is quiescent: no observation was registered
     * since {@code expectedGeneration}, no observation's durable write is in flight, and no
     * protection write is still waiting to be retried.
     *
     * <p>Every one of those states implies a durable write that may not have landed yet. Clearing
     * the barrier without waiting for it would let reads resume based on a registry that does not
     * contain the observation, and a crash before that write lands would finish the job.</p>
     *
     * @return {@code false} when the edge is not quiescent and the barrier was kept
     */
    public synchronized boolean clearIfQuiescent(
        String workspaceId,
        String edgeId,
        long expectedGeneration
    ) {
        String key = key(workspaceId, edgeId);
        if (!quiescent(key, expectedGeneration)) {
            return false;
        }
        if (incidents.remove(key) != null) {
            bumpRevision(workspaceId);
        }
        return true;
    }

    /**
     * Clears a durable obligation and removes the barrier in one critical section. The barrier
     * stays in place while the obligation write runs, so a reader cannot observe the edge as
     * trusted before the durable marker is gone, and a failed or throwing clear leaves the edge
     * blocked instead of exposing it without any durable source.
     *
     * @return {@code false} when the edge is not quiescent or the obligation could not be cleared
     */
    public synchronized boolean clearObligationIfQuiescent(
        String workspaceId,
        String edgeId,
        long expectedGeneration,
        java.util.function.BooleanSupplier clearObligation
    ) {
        Objects.requireNonNull(clearObligation, "clearObligation");
        String key = key(workspaceId, edgeId);
        if (!quiescent(key, expectedGeneration) || !clearObligation.getAsBoolean()) {
            return false;
        }
        if (incidents.remove(key) != null) {
            bumpRevision(workspaceId);
        }
        return true;
    }

    private boolean quiescent(String key, long expectedGeneration) {
        return generations.getOrDefault(key, 0L) == expectedGeneration
            && pendingObservations.getOrDefault(key, 0) == 0
            && !pendingProtections.containsKey(key);
    }

    /**
     * Marks the start of an observation's durable write. The generation moves immediately, so a
     * recovery that captured an earlier generation fails even if this write never returns.
     */
    public synchronized void beginObservation(String workspaceId, String edgeId) {
        String key = key(workspaceId, edgeId);
        pendingObservations.merge(key, 1, Integer::sum);
        generations.merge(key, 1L, Long::sum);
        bumpRevision(workspaceId);
    }

    /** Marks the end of an observation's durable write, successful or not. */
    public synchronized void endObservation(String workspaceId, String edgeId) {
        if (pendingObservations.computeIfPresent(
            key(workspaceId, edgeId),
            (ignored, pending) -> pending > 1 ? pending - 1 : null
        ) != null) {
            bumpRevision(workspaceId);
        }
    }

    public synchronized boolean hasPendingObservation(String workspaceId, String edgeId) {
        return pendingObservations.getOrDefault(key(workspaceId, edgeId), 0) > 0;
    }

    /** Remembers a protection write the registry rejected so it can be retried before any skip. */
    public synchronized void retainProtection(PendingProtection pending) {
        Objects.requireNonNull(pending, "pending");
        pendingProtections.put(key(pending.workspaceId(), pending.edgeId()), pending);
        bumpRevision(pending.workspaceId());
    }

    public synchronized Optional<PendingProtection> pendingProtection(
        String workspaceId,
        String edgeId
    ) {
        return Optional.ofNullable(pendingProtections.get(key(workspaceId, edgeId)));
    }

    /** Drops the obligation only when the exact record that is now durable was retried. */
    public synchronized void protectionPersisted(
        String workspaceId,
        String edgeId,
        PendingProtection expected
    ) {
        Objects.requireNonNull(expected, "expected");
        if (pendingProtections.remove(key(workspaceId, edgeId), expected)) {
            bumpRevision(workspaceId);
        }
    }

    /**
     * Runs the durable clear only while the edge is quiescent: no observation write is in flight,
     * no observation was registered since {@code expectedGeneration}, and no protection write is
     * waiting to be retried. The check and the clear hold the barrier
     * monitor, so an observation cannot register (and therefore cannot start its durable write) in
     * between: its write either lands before the clear and moves the durable identity, or starts
     * after the clear and recreates the record. Callers must fail closed when this returns
     * {@code false}. The callback runs under the monitor, so it must not call back into this
     * barrier or depend on another thread making progress through it.
     */
    public synchronized boolean clearDurableIfQuiescent(
        String workspaceId,
        String edgeId,
        long expectedGeneration,
        java.util.function.BooleanSupplier clear
    ) {
        Objects.requireNonNull(clear, "clear");
        String key = key(workspaceId, edgeId);
        if (!quiescent(key, expectedGeneration)) {
            return false;
        }
        return clear.getAsBoolean();
    }

    /**
     * Attempts to clear an incident. A bare rebuild is enough only for level A. A level-B incident
     * is cleared only when the store has been upgraded to level A. A level-C incident needs the full
     * process-isolation plus remote-drain barrier.
     *
     * @return {@code true} when the edge is readable again
     */
    public synchronized boolean attemptRecovery(
        String workspaceId,
        String edgeId,
        ProjectionCapability capability,
        Evidence evidence
    ) {
        if (!permits(workspaceId, edgeId, capability, evidence)) {
            return false;
        }
        clear(workspaceId, edgeId);
        return true;
    }

    private Incident record(Incident incident, boolean observation) {
        String key = key(incident.workspaceId(), incident.edgeId());
        bumpRevision(incident.workspaceId());
        if (observation) {
            // Bumped even when the stored reason already dominates: the observation implies a
            // durable write that recovery must not shadow.
            generations.merge(key, 1L, Long::sum);
        }
        Incident existing = incidents.get(key);
        if (existing != null && existing.reason() == Reason.LEASE_LOST) {
            // A delete on an already-dirty C projection must not downgrade the recorded reason.
            return existing;
        }
        incidents.put(key, incident);
        return incident;
    }

    private static String key(String workspaceId, String edgeId) {
        return Objects.requireNonNull(workspaceId, "workspaceId")
            + '\u0000'
            + Objects.requireNonNull(edgeId, "edgeId");
    }
}
