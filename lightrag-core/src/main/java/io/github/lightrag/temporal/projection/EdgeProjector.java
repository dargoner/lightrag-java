package io.github.lightrag.temporal.projection;

import io.github.lightrag.temporal.AssertionCursor;
import io.github.lightrag.temporal.AssertionEvidence;
import io.github.lightrag.temporal.AssertionPage;
import io.github.lightrag.temporal.AssertionQuery;
import io.github.lightrag.temporal.AssertionStatus;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.EdgeStatus;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.ProjectionCapability;
import io.github.lightrag.temporal.ProjectionCapabilityLevel;
import io.github.lightrag.temporal.ProjectionEvent;
import io.github.lightrag.temporal.ProjectionIncident;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationAssertionStore;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.RelationProjectionOutbox;
import io.github.lightrag.temporal.RelationProjectionStore;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalIntervals;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Projects transaction-active assertions into predicate-level edges. The projector never deletes
 * an edge because of natural expiry; only tombstones or the absence of active assertions delete.
 */
public final class EdgeProjector {

    private static final int ASSERTION_PAGE_SIZE = 200;
    private static final Duration LEASE_DURATION = Duration.ofMinutes(1);
    private static final Comparator<RelationAssertion> ASSERTION_ORDER =
        Comparator.comparing(RelationAssertion::recordedAt)
            .thenComparingInt(RelationAssertion::versionNo)
            .thenComparing(RelationAssertion::assertionId);

    private final String workspaceId;
    private final RelationAssertionStore assertionStore;
    private final RelationProjectionStore projectionStore;
    private final RelationProjectionOutbox outbox;
    private final ProjectionRecoveryBarrier recoveryBarrier;

    public EdgeProjector(
        String workspaceId,
        RelationAssertionStore assertionStore,
        RelationProjectionStore projectionStore,
        RelationProjectionOutbox outbox
    ) {
        this(workspaceId, assertionStore, projectionStore, outbox, new ProjectionRecoveryBarrier());
    }

    public EdgeProjector(
        String workspaceId,
        RelationAssertionStore assertionStore,
        RelationProjectionStore projectionStore,
        RelationProjectionOutbox outbox,
        ProjectionRecoveryBarrier recoveryBarrier
    ) {
        this.workspaceId = Objects.requireNonNull(workspaceId, "workspaceId");
        this.assertionStore = Objects.requireNonNull(assertionStore, "assertionStore");
        this.projectionStore = Objects.requireNonNull(projectionStore, "projectionStore");
        this.outbox = Objects.requireNonNull(outbox, "outbox");
        this.recoveryBarrier = Objects.requireNonNull(recoveryBarrier, "recoveryBarrier");
        restoreDurableIncidents();
    }

    /**
     * A restarted worker must not resume writing a projection that was left untrusted before the
     * crash. The store's incident registry is the durable part of the barrier; it is rebuilt
     * before any event is claimed, including incidents that have no readable payload.
     */
    private void restoreDurableIncidents() {
        for (ProjectionIncident incident : projectionStore.projectionIncidents(workspaceId)) {
            recoveryBarrier.restore(barrierIncident(incident));
        }
        if (projectionStore.capability().requiresSingleWriter()) {
            // A single-writer store records the obligation in the outbox before its remote write,
            // so an incident whose registry write failed is still durable. Restore it before any
            // event is claimed: a crashed writer may have left an accepted request in flight.
            for (String edgeId : outbox.unsettledProjectionEdges(workspaceId)) {
                recoveryBarrier.restore(leaseLostIncident(
                    edgeId, "restored from durable projection obligation"
                ));
            }
        }
    }

    private ProjectionRecoveryBarrier.Incident leaseLostIncident(String edgeId, String detail) {
        return new ProjectionRecoveryBarrier.Incident(
            workspaceId,
            edgeId,
            ProjectionCapabilityLevel.C,
            ProjectionRecoveryBarrier.Reason.LEASE_LOST,
            detail
        );
    }

    private ProjectionRecoveryBarrier.Incident barrierIncident(ProjectionIncident incident) {
        return new ProjectionRecoveryBarrier.Incident(
            workspaceId,
            incident.edgeId(),
            ProjectionCapabilityLevel.C,
            incident.reason() == ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL
                ? ProjectionRecoveryBarrier.Reason.DELETE_ON_UNSAFE_LEVEL
                : ProjectionRecoveryBarrier.Reason.LEASE_LOST,
            "restored from durable projection incident"
        );
    }

    public ProjectionRecoveryBarrier recoveryBarrier() {
        return recoveryBarrier;
    }

    public Optional<RelationEdgeProjection> rebuild(String edgeId, Instant at) {
        return rebuild(edgeId, at, List.of());
    }

    public Optional<RelationEdgeProjection> rebuild(
        String edgeId,
        Instant at,
        List<RelationAssertion> conflictingFacts
    ) {
        Instant projectionTime = at == null ? Instant.now() : at;
        // A rebuild must stay inside the stored fence instead of inventing a watermark from the
        // projection version: the two counters are independent and an inflated watermark would
        // suppress a legitimately newer source event.
        RelationProjectionStore.StoredKey stored = projectionStore.storedKey(workspaceId, edgeId)
            .orElse(new RelationProjectionStore.StoredKey(0L, 0L));
        long version = stored.projectionVersion() + 1;
        return build(
            edgeId, projectionTime, version, stored.sourceWatermark(),
            loadActiveAssertions(edgeId, projectionTime), conflictingFacts
        );
    }

    public ProjectionRunResult projectPending(String owner, int batchSize, Instant now) {
        Objects.requireNonNull(owner, "owner");
        Instant at = now == null ? Instant.now() : now;
        List<ProjectionEvent> claimed = outbox.claim(workspaceId, batchSize, owner, at.plus(LEASE_DURATION));
        int processed = 0;
        int failed = 0;
        int skipped = 0;
        Set<String> protectionRetried = new HashSet<>();
        for (int index = 0; index < claimed.size(); index++) {
            ProjectionEvent event = claimed.get(index);
            if (!recoveryBarrier.isReadable(workspaceId, event.edgeId())) {
                // A rejected protection write is retried before the edge is skipped: otherwise the
                // blocking barrier would prevent the only write that makes the block durable.
                boolean retryFailed = false;
                if (protectionRetried.add(event.edgeId())) {
                    // A rejected retry returns false exactly like a throwing one: it must enter the
                    // failure protocol so backoff and attempt limits apply and the lease is released.
                    String retryError = null;
                    try {
                        if (!flushPendingProtection(event.edgeId())) {
                            retryError = "projection incident for edge " + event.edgeId()
                                + " could not be persisted before the blocked edge was skipped";
                        }
                    } catch (RuntimeException exception) {
                        retryError = exception.getMessage();
                    }
                    if (retryError != null) {
                        retryFailed = true;
                        failed++;
                        if (!outbox.markFailed(
                            workspaceId,
                            event.eventId(),
                            owner,
                            event.leaseGeneration(),
                            retryError,
                            null
                        )) {
                            markLeaseLost(
                                event, "lease was lost before failure was recorded", eventVersion(event), at
                            );
                            skipped += claimed.size() - index - 1;
                            break;
                        }
                    }
                }
                if (!retryFailed) {
                    // Untrusted edges must not be rewritten by ordinary consumption: only an
                    // explicit, verified recovery may clear the incident. Leave the event
                    // unacknowledged.
                    skipped++;
                }
                continue;
            }
            try {
                Outcome outcome = projectEvent(event, at);
                if (outcome == Outcome.PROCESSED) {
                    processed++;
                } else {
                    skipped++;
                }
                if (!outbox.markProcessed(workspaceId, event.eventId(), owner, event.leaseGeneration(), at)) {
                    markLeaseLost(event, "lease was lost before acknowledgement", eventVersion(event), at);
                    skipped += claimed.size() - index - 1;
                    break;
                }
            } catch (RuntimeException exception) {
                failed++;
                if (!outbox.markFailed(
                    workspaceId,
                    event.eventId(),
                    owner,
                    event.leaseGeneration(),
                    exception.getMessage(),
                    null
                )) {
                    markLeaseLost(event, "lease was lost before failure was recorded", eventVersion(event), at);
                    skipped += claimed.size() - index - 1;
                    break;
                }
            }
        }
        return new ProjectionRunResult(claimed.size(), processed, failed, skipped);
    }

    private Outcome projectEvent(ProjectionEvent event, Instant at) {
        if (!leaseAlive(event)) {
            markLeaseLost(event, "lease expired before projection", eventVersion(event), at);
            return Outcome.SKIPPED;
        }
        boolean deleted = event.tombstone() || ProjectionEvent.DELETE.equalsIgnoreCase(event.eventType());
        long version = eventVersion(event);
        if (deleted) {
            return deleteProjection(event, version, at);
        }
        List<RelationAssertion> active = loadActiveAssertions(event.edgeId(), at);
        if (active.isEmpty()) {
            return deleteProjection(event, version, at);
        }
        Optional<RelationEdgeProjection> projection = build(
            event.edgeId(), at, version, event.sourceWatermark(), active, List.of()
        );
        if (projection.isEmpty()) {
            return deleteProjection(event, version, at);
        }
        return fenced(event, at, () -> {
            if (!isFresh(event, version)) {
                return Outcome.SKIPPED;
            }
            return projectionStore.saveIfNewer(projection.get()).accepted()
                ? Outcome.PROCESSED
                : Outcome.SKIPPED;
        });
    }

    private Outcome deleteProjection(ProjectionEvent event, long version, Instant at) {
        return fenced(event, at, () -> {
            if (!isFresh(event, version)) {
                return Outcome.SKIPPED;
            }
            if (requiresQuarantine()) {
                // A level-B store cannot fence a delete: persist the quarantine before touching the
                // row and leave the (unreadable) row in place. Any physical delete would also erase
                // the only durable evidence of the unsafe edge.
                markDeleteUnsafe(event, version, at);
                return Outcome.PROCESSED;
            }
            projectionStore.delete(workspaceId, event.edgeId(), event.sourceWatermark(), version, at);
            return Outcome.PROCESSED;
        });
    }

    private boolean requiresQuarantine() {
        return projectionStore.capability().level() == ProjectionCapabilityLevel.B;
    }

    /**
     * Clears an incident only after the recorded reason accepted the proof. The durable record is
     * authoritative: an incident written after this projector was constructed is loaded and checked
     * instead of being approved by the barrier's "no entry means readable" default. The barrier is
     * retained until the conditional durable clear succeeded, so a failed clear can neither resume
     * ordinary consumption nor let a retry present weaker evidence.
     *
     * @return {@code false} when the recorded reason needs stronger evidence than supplied
     */
    public boolean recover(
        String edgeId,
        ProjectionCapability capability,
        ProjectionRecoveryBarrier.Evidence evidence
    ) {
        Objects.requireNonNull(edgeId, "edgeId");
        Objects.requireNonNull(capability, "capability");
        Objects.requireNonNull(evidence, "evidence");
        // A protection write that the registry rejected must become durable before recovery can
        // validate the edge: the in-memory barrier alone does not survive a restart.
        if (!flushPendingProtection(edgeId)) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
                "projection incident for edge " + edgeId + " could not be persisted before recovery"
            );
        }
        // Captured before the first probe: a markLeaseLost at any later point must invalidate the
        // clear even if its durable write has not completed yet.
        long generation = recoveryBarrier.generation(workspaceId, edgeId);
        // A single-writer store records the obligation in the outbox before its remote write, so
        // the obligation is a durable quarantine source even when the incident registry rejected
        // the record. It is only removed after every check below passed.
        boolean obligationValidated = hasUnsettledProjection(edgeId);
        if (obligationValidated) {
            recoveryBarrier.restore(leaseLostIncident(
                edgeId, "restored from durable projection obligation"
            ));
        }
        Optional<ProjectionIncident> durable = durableIncident(edgeId);
        boolean localBarrier = recoveryBarrier.incident(workspaceId, edgeId).isPresent();
        if (durable.isEmpty() && !localBarrier) {
            // Nothing blocked the edge at the first probe. Reconcile once more before reporting
            // success: an incident or a durable obligation may have arrived after that probe.
            if (!projectionStore.hasProjectionIncident(workspaceId, edgeId)
                && !hasUnsettledProjection(edgeId)) {
                return true;
            }
            durable = durableIncident(edgeId);
        }
        if (durable.isPresent()) {
            recoveryBarrier.restore(barrierIncident(durable.get()));
        }
        if (!recoveryBarrier.permits(workspaceId, edgeId, capability, evidence)) {
            return false;
        }
        if (durable.isEmpty()) {
            // The approval was based on the in-memory barrier only; a durable incident may still
            // have arrived while it was validated. Validate against it before unblocking.
            durable = durableIncident(edgeId);
            if (durable.isPresent()) {
                recoveryBarrier.restore(barrierIncident(durable.get()));
                if (!recoveryBarrier.permits(workspaceId, edgeId, capability, evidence)) {
                    return false;
                }
            }
        }
        if (durable.isPresent()) {
            ProjectionIncident expected = durable.get();
            // The clear runs inside the barrier monitor and only while no observation is pending:
            // an observation that registered before this point invalidates the recovery, and one
            // that registers later is serialized after the clear and rewrites the record durably.
            // Without the gate a crash between the clear and the re-park would leave no trace of
            // the observation whose durable write was still in flight.
            boolean cleared = recoveryBarrier.clearDurableIfQuiescent(
                workspaceId,
                edgeId,
                generation,
                () -> projectionStore.clearProjectionIncident(workspaceId, edgeId, expected)
            );
            if (!cleared) {
                // A stricter reason, a newer fence, or a concurrent observation arrived after the
                // read. Keep the barrier so the edge stays unreadable and fail the recovery
                // instead of erasing the newer record.
                throw new TemporalValidationException(
                    TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
                    "projection incident for edge " + edgeId + " changed during recovery"
                );
            }
            Optional<ProjectionIncident> reappeared = durableIncident(edgeId);
            if (reappeared.isPresent()) {
                // Another process recorded an observation right after the clear. It is authoritative
                // again: restore the barrier and fail rather than reporting a recovery that the
                // durable registry does not support.
                recoveryBarrier.restore(barrierIncident(reappeared.get()));
                throw new TemporalValidationException(
                    TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
                    "projection incident for edge " + edgeId + " reappeared after the clear"
                );
            }
        }
        if (durable.isEmpty() && projectionStore.hasProjectionIncident(workspaceId, edgeId)) {
            // A durable incident arrived after the last read. Keep the local barrier and let the
            // caller retry against the newly recorded requirement instead of reporting success.
            return false;
        }
        if (!obligationValidated && hasUnsettledProjection(edgeId)) {
            // A delayed writer recorded an obligation after this recovery started. It may still
            // deliver its remote write, so re-quarantine instead of reporting success.
            recoveryBarrier.restore(leaseLostIncident(
                edgeId, "projection obligation appeared during recovery"
            ));
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
                "projection obligation for edge " + edgeId + " appeared during recovery"
            );
        }
        if (obligationValidated) {
            try {
                // The obligation is cleared while the barrier is still in place: a reader must not
                // observe the edge as trusted before its durable marker is gone. The clear is
                // gated on quiescence, and a writer that starts mid-recovery moves the generation
                // (fenced registers an observation before it records the marker).
                if (!recoveryBarrier.clearObligationIfQuiescent(
                    workspaceId,
                    edgeId,
                    generation,
                    () -> outbox.clearProjectionUncertain(workspaceId, edgeId)
                )) {
                    throw new TemporalValidationException(
                        TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
                        "projection obligation for edge " + edgeId
                            + " could not be cleared during recovery"
                    );
                }
            } catch (RuntimeException exception) {
                // The durable clear may have failed halfway. Leave a durable incident behind so a
                // restart cannot observe the edge as trusted through the in-memory barrier only.
                try {
                    reparkClearedIncident(edgeId, durable.orElseGet(() -> obligationIncident(edgeId)));
                } catch (RuntimeException reparkFailure) {
                    exception.addSuppressed(reparkFailure);
                }
                throw exception;
            }
            return true;
        }
        if (!recoveryBarrier.clearIfQuiescent(workspaceId, edgeId, generation)) {
            // An incident or an observation write landed while this recovery was in progress. Its
            // durable write may still be in flight, and the durable record was already removed
            // above, so restore it: a restart must not observe the edge as trusted through the
            // local barrier only.
            if (durable.isPresent()) {
                reparkClearedIncident(edgeId, durable.get());
            }
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
                "projection incident for edge " + edgeId + " appeared during recovery"
            );
        }
        return true;
    }

    private boolean hasUnsettledProjection(String edgeId) {
        return projectionStore.capability().requiresSingleWriter()
            && outbox.unsettledProjectionEdges(workspaceId).contains(edgeId);
    }

    /** Durable stand-in for an obligation whose only record is the outbox marker. */
    private ProjectionIncident obligationIncident(String edgeId) {
        Optional<RelationProjectionStore.StoredKey> stored = projectionStore.storedKey(workspaceId, edgeId);
        return new ProjectionIncident(
            workspaceId,
            edgeId,
            ProjectionIncident.Reason.LEASE_LOST,
            stored.map(RelationProjectionStore.StoredKey::sourceWatermark).orElse(0L),
            stored.map(RelationProjectionStore.StoredKey::projectionVersion).orElse(0L),
            Instant.now()
        );
    }

    private void reparkClearedIncident(String edgeId, ProjectionIncident cleared) {
        ProjectionIncident.Reason reason = recoveryBarrier.incident(workspaceId, edgeId)
            .filter(pending -> pending.reason() == ProjectionRecoveryBarrier.Reason.LEASE_LOST)
            .map(ignored -> ProjectionIncident.Reason.LEASE_LOST)
            .orElse(cleared.reason());
        Instant recordedAt = Instant.now();
        ProjectionRecoveryBarrier.PendingProtection pending = new ProjectionRecoveryBarrier.PendingProtection(
            workspaceId,
            edgeId,
            reason,
            cleared.sourceWatermark(),
            cleared.projectionVersion(),
            recordedAt
        );
        boolean recorded;
        try {
            recorded = projectionStore.recordProjectionIncident(
                workspaceId,
                edgeId,
                reason,
                cleared.sourceWatermark(),
                cleared.projectionVersion(),
                recordedAt
            );
        } catch (RuntimeException exception) {
            recoveryBarrier.retainProtection(pending);
            throw exception;
        }
        if (!recorded) {
            recoveryBarrier.retainProtection(pending);
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
                "projection incident for edge " + edgeId + " could not be re-recorded after recovery"
            );
        }
    }

    /**
     * Reads one durable incident. A registry that reports a record it cannot materialize is not
     * treated as absent: returning empty there would let a local barrier approve recovery for an
     * edge whose durable quarantine is still in force, so the mismatch fails closed.
     */
    private Optional<ProjectionIncident> durableIncident(String edgeId) {
        if (!projectionStore.hasProjectionIncident(workspaceId, edgeId)) {
            return Optional.empty();
        }
        Optional<ProjectionIncident> incident = projectionStore.projectionIncidents(workspaceId)
            .stream()
            .filter(candidate -> candidate.edgeId().equals(edgeId))
            .findFirst();
        if (incident.isEmpty()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
                "projection incident for edge " + edgeId + " is present but could not be read"
            );
        }
        return incident;
    }

    private static long eventVersion(ProjectionEvent event) {
        return Math.max(event.sourceWatermark(), event.payloadVersion()) + 1;
    }

    /**
     * Lexicographic fence {@code (sourceWatermark, projectionVersion)}. Comparing only the version
     * would drop a newer source event that carries a smaller local counter.
     */
    private boolean isFresh(ProjectionEvent event, long version) {
        return projectionStore.storedKey(workspaceId, event.edgeId())
            .map(stored -> event.sourceWatermark() > stored.sourceWatermark()
                || (event.sourceWatermark() == stored.sourceWatermark()
                    && version > stored.projectionVersion()))
            .orElse(true);
    }

    /**
     * Runs a projection mutation only while the caller still owns the lease. The outbox validates
     * the lease generation in the same critical section that grants it, so a worker whose lease
     * expired and was reclaimed cannot persist a stale projection.
     */
    private Outcome fenced(
        ProjectionEvent event,
        Instant at,
        java.util.function.Supplier<Outcome> mutation
    ) {
        boolean singleWriter = projectionStore.capability().requiresSingleWriter();
        if (singleWriter) {
            // The observation is registered before the durable marker: recovery only clears an
            // obligation while the edge is quiescent, so a writer that recorded the marker and
            // then paused must still invalidate a concurrent recovery.
            recoveryBarrier.beginObservation(workspaceId, event.edgeId());
        }
        try {
            if (singleWriter && !outbox.markProjectionUncertain(workspaceId, event.eventId())) {
                // Without a durable obligation a crash after the remote write would make the edge
                // readable again without isolation, drain, or a verified rebuild.
                throw new TemporalValidationException(
                    TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
                    "projection obligation for event " + event.eventId() + " could not be recorded"
                );
            }
            Optional<Outcome> outcome;
            try {
                outcome = outbox.withLease(
                    workspaceId, event.eventId(), event.leaseOwner(), event.leaseGeneration(), mutation
                );
            } catch (RuntimeException ambiguous) {
                if (singleWriter) {
                    // The remote call failed but may still be applied (for example a client
                    // timeout with the request pending). A single-writer store cannot repair that
                    // with a conditional write, so the edge stays blocked until a verified
                    // recovery. A rejected protection write still leaves the in-memory barrier
                    // and the pending record in place, so report the original failure.
                    try {
                        markLeaseLost(
                            event,
                            "projection write outcome is unknown: " + ambiguous.getMessage(),
                            eventVersion(event),
                            at
                        );
                    } catch (RuntimeException protectionFailure) {
                        ambiguous.addSuppressed(protectionFailure);
                    }
                }
                throw ambiguous;
            }
            if (outcome.isEmpty()) {
                markLeaseLost(
                    event, "lease was lost inside the projection critical section", eventVersion(event), at
                );
                return Outcome.SKIPPED;
            }
            return outcome.get();
        } finally {
            if (singleWriter) {
                recoveryBarrier.endObservation(workspaceId, event.edgeId());
            }
        }
    }

    /**
     * A level-B store fences upserts but cannot tombstone, so a delete must downgrade the edge to
     * the level-C recovery path instead of pretending the delete is durable. The incident must be
     * durable even when no projection row existed: an accepted remote request may still arrive and
     * create a stale row after this process restarts.
     */
    private void markDeleteUnsafe(ProjectionEvent event, long version, Instant at) {
        if (projectionStore.capability().level() != ProjectionCapabilityLevel.B) {
            return;
        }
        recoveryBarrier.beginDeleteUnsafeObservation(
            workspaceId,
            event.edgeId(),
            "level-B projection store cannot tombstone " + event.eventId()
        );
        ProjectionRecoveryBarrier.PendingProtection pending = new ProjectionRecoveryBarrier.PendingProtection(
            workspaceId,
            event.edgeId(),
            ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL,
            event.sourceWatermark(),
            version,
            at
        );
        boolean recorded;
        try {
            recorded = projectionStore.recordProjectionIncident(
                workspaceId,
                event.edgeId(),
                ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL,
                event.sourceWatermark(),
                version,
                at
            );
            if (!recorded) {
                // Retained before the observation ends: otherwise recovery could clear the
                // previous record and barrier while this obligation is visible to neither.
                recoveryBarrier.retainProtection(pending);
            }
        } catch (RuntimeException exception) {
            recoveryBarrier.retainProtection(pending);
            throw exception;
        } finally {
            recoveryBarrier.endObservation(workspaceId, event.edgeId());
        }
        if (!recorded) {
            // Acknowledging the delete would silently drop the only durable record of the unsafe
            // write; keep the event unacknowledged and retry the write before any blocked skip.
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
                "level-B store cannot durably record the delete incident for edge " + event.edgeId()
            );
        }
    }

    private void markLeaseLost(ProjectionEvent event, String detail, long version, Instant at) {
        if (!projectionStore.capability().requiresSingleWriter()) {
            return;
        }
        recoveryBarrier.beginLeaseLostObservation(workspaceId, event.edgeId(), detail);
        ProjectionRecoveryBarrier.PendingProtection pending = new ProjectionRecoveryBarrier.PendingProtection(
            workspaceId,
            event.edgeId(),
            ProjectionIncident.Reason.LEASE_LOST,
            event.sourceWatermark(),
            version,
            at
        );
        boolean recorded;
        try {
            recorded = projectionStore.recordProjectionIncident(
                workspaceId,
                event.edgeId(),
                ProjectionIncident.Reason.LEASE_LOST,
                event.sourceWatermark(),
                version,
                at
            );
            if (!recorded) {
                recoveryBarrier.retainProtection(pending);
            }
        } catch (RuntimeException exception) {
            recoveryBarrier.retainProtection(pending);
            throw exception;
        } finally {
            recoveryBarrier.endObservation(workspaceId, event.edgeId());
        }
        if (!recorded) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
                "single-writer store cannot durably record the lease-loss incident for edge "
                    + event.edgeId()
            );
        }
    }

    /**
     * Retries a protection write the registry rejected. Returns {@code true} when nothing is
     * outstanding or the record is now durable; a retry is itself an observation, so a concurrent
     * recovery cannot clear the record while it is in flight.
     */
    private boolean flushPendingProtection(String edgeId) {
        Optional<ProjectionRecoveryBarrier.PendingProtection> pending =
            recoveryBarrier.pendingProtection(workspaceId, edgeId);
        if (pending.isEmpty()) {
            return true;
        }
        ProjectionRecoveryBarrier.PendingProtection write = pending.get();
        recoveryBarrier.beginObservation(workspaceId, edgeId);
        try {
            if (!projectionStore.recordProjectionIncident(
                workspaceId,
                edgeId,
                write.reason(),
                write.sourceWatermark(),
                write.projectionVersion(),
                write.recordedAt()
            )) {
                return false;
            }
            recoveryBarrier.protectionPersisted(workspaceId, edgeId, write);
            return true;
        } finally {
            recoveryBarrier.endObservation(workspaceId, edgeId);
        }
    }

    private boolean leaseAlive(ProjectionEvent event) {
        return outbox.isLeaseValid(
            workspaceId, event.eventId(), event.leaseOwner(), event.leaseGeneration()
        );
    }

    private List<RelationAssertion> loadActiveAssertions(String edgeId, Instant at) {
        AssertionQuery query = new AssertionQuery(at, false, null, Set.of(edgeId), null, null, true);
        AssertionCursor cursor = AssertionCursor.start();
        Set<String> visitedCursors = new HashSet<>();
        Map<String, RelationAssertion> active = new LinkedHashMap<>();
        while (true) {
            AssertionPage page = assertionStore.findByEdge(workspaceId, edgeId, query, cursor, ASSERTION_PAGE_SIZE);
            for (RelationAssertion assertion : page.items()) {
                if (assertion.status() == AssertionStatus.ACTIVE) {
                    active.putIfAbsent(assertion.assertionId(), assertion);
                }
            }
            if (!page.hasMore()) {
                break;
            }
            String next = page.nextCursor();
            if (next == null || !visitedCursors.add(next)) {
                // Publishing a projection from a partial scan would permanently under-project the
                // edge, so refuse the rebuild instead of returning what was read.
                throw new TemporalValidationException(
                    TemporalDiagnostics.TEMPORAL_SCAN_INCOMPLETE,
                    "assertion scan for edge " + edgeId + " cannot continue: "
                        + (next == null ? "missing continuation cursor" : "cursor cycle at " + next)
                );
            }
            cursor = new AssertionCursor(next);
        }
        List<RelationAssertion> result = new ArrayList<>(active.values());
        result.sort(ASSERTION_ORDER);
        return result;
    }

    private Optional<RelationEdgeProjection> build(
        String edgeId,
        Instant at,
        long projectionVersion,
        long sourceWatermark,
        List<RelationAssertion> assertions,
        List<RelationAssertion> conflictingFacts
    ) {
        if (assertions.isEmpty()) {
            return Optional.empty();
        }
        RelationAssertion first = assertions.get(0);
        RelationAssertion latest = assertions.get(assertions.size() - 1);
        Endpoints endpoints = endpoints(first);
        String expectedEdgeId = FactIdentity.edgeId(
            workspaceId,
            endpoints.relationType(),
            endpoints.directionality(),
            endpoints.srcId(),
            endpoints.tgtId()
        );
        if (!expectedEdgeId.equals(edgeId)) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_INVALID_INTERVAL,
                "assertions do not match edge " + edgeId + ": " + expectedEdgeId
            );
        }

        List<TimeInterval> windows = new ArrayList<>();
        Set<TimeKind> timeKinds = new LinkedHashSet<>();
        List<String> assertionIds = new ArrayList<>(assertions.size());
        Set<String> chunkIds = new LinkedHashSet<>();
        Set<String> filePaths = new LinkedHashSet<>();
        double confidence = 0.0d;
        boolean timeUnknown = false;
        boolean documentScoped = false;
        Set<String> documentIds = new LinkedHashSet<>();
        for (RelationAssertion assertion : assertions) {
            assertionIds.add(assertion.assertionId());
            timeKinds.add(assertion.timeKind());
            confidence = Math.max(confidence, assertion.confidence());
            timeUnknown |= assertion.timeUnknown();
            documentScoped |= assertion.validitySource().isDocumentScoped();
            if (assertion.sourceDocumentId() != null) {
                documentIds.add(assertion.sourceDocumentId());
            }
            if (!assertion.timeUnknown() && assertion.timeKind() != TimeKind.TIMELESS && assertion.validFrom() != null) {
                windows.add(new TimeInterval(assertion.validFrom(), assertion.validTo(), assertion.timePrecision()));
            }
            for (AssertionEvidence evidence : assertion.evidence()) {
                chunkIds.add(evidence.chunkId());
                if (evidence.sourceFile() != null && !evidence.sourceFile().isBlank()) {
                    filePaths.add(evidence.sourceFile());
                }
            }
        }
        List<TimeInterval> merged = TemporalIntervals.merge(windows);
        TimeInterval mainWindow = mainWindow(merged, at);
        List<String> attributeConflicts = attributeConflicts(assertions);

        return Optional.of(new RelationEdgeProjection(
            edgeId,
            workspaceId,
            endpoints.relationType(),
            endpoints.directionality(),
            endpoints.srcId(),
            endpoints.tgtId(),
            merged,
            mainWindow == null ? null : mainWindow.from(),
            mainWindow == null ? null : mainWindow.to(),
            latest.timeKind(),
            timeKinds,
            precision(merged),
            timeUnknown,
            conflictingFacts == null || conflictingFacts.isEmpty() ? EdgeStatus.ACTIVE : EdgeStatus.CONFLICT,
            assertionIds,
            latest.ontologyVersion(),
            latest.contractHash(),
            confidence,
            latest.attributes(),
            attributeConflicts,
            description(assertions),
            keywords(latest),
            1.0d,
            List.copyOf(chunkIds),
            List.copyOf(filePaths),
            projectionVersion,
            at,
            sourceWatermark,
            false,
            false,
            documentScoped,
            List.copyOf(documentIds)
        ));
    }

    private Endpoints endpoints(RelationAssertion assertion) {
        String srcId = assertion.subject().entityId();
        String tgtId = assertion.object().entityId();
        Directionality directionality = assertion.directionality();
        if (directionality.isSymmetric() && normalize(srcId).compareTo(normalize(tgtId)) > 0) {
            String swap = srcId;
            srcId = tgtId;
            tgtId = swap;
        }
        return new Endpoints(assertion.relationType(), directionality, srcId, tgtId);
    }

    private long currentVersion(String edgeId) {
        return projectionStore.versions(workspaceId).getOrDefault(edgeId, 0L);
    }

    private static TimeInterval mainWindow(List<TimeInterval> windows, Instant at) {
        if (windows.isEmpty()) {
            return null;
        }
        for (TimeInterval window : windows) {
            if (window.contains(at)) {
                return window;
            }
        }
        return windows.get(windows.size() - 1);
    }

    private static TimePrecision precision(List<TimeInterval> windows) {
        TimePrecision result = null;
        for (TimeInterval window : windows) {
            result = result == null ? window.precision() : TemporalIntervals.earlierPrecision(result, window.precision());
        }
        return result == null ? TimePrecision.UNKNOWN : result;
    }

    private static List<String> attributeConflicts(List<RelationAssertion> assertions) {
        Map<String, Set<String>> valuesByKey = new LinkedHashMap<>();
        for (RelationAssertion assertion : assertions) {
            for (Map.Entry<String, Object> entry : assertion.attributes().entrySet()) {
                valuesByKey.computeIfAbsent(entry.getKey(), ignored -> new LinkedHashSet<>())
                    .add(String.valueOf(entry.getValue()));
            }
        }
        Set<String> conflicts = new TreeSet<>();
        valuesByKey.forEach((key, values) -> {
            if (values.size() > 1) {
                conflicts.add(key);
            }
        });
        return List.copyOf(conflicts);
    }

    private static String description(List<RelationAssertion> assertions) {
        for (int index = assertions.size() - 1; index >= 0; index--) {
            String description = assertions.get(index).description();
            if (description != null) {
                return description;
            }
        }
        return null;
    }

    private static String keywords(RelationAssertion latest) {
        Object keywords = latest.attributes().get("keywords");
        return keywords == null ? null : String.valueOf(keywords);
    }

    private static String normalize(String value) {
        return value.strip().toLowerCase(Locale.ROOT);
    }

    private enum Outcome {
        PROCESSED,
        SKIPPED
    }

    private record Endpoints(String relationType, Directionality directionality, String srcId, String tgtId) {
    }

    public record ProjectionRunResult(int claimed, int processed, int failed, int skipped) {
    }
}
