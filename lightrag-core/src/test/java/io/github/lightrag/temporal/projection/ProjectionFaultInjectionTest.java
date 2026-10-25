package io.github.lightrag.temporal.projection;

import io.github.lightrag.temporal.AssertionEvidence;
import io.github.lightrag.temporal.AssertionParticipant;
import io.github.lightrag.temporal.Direction;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.ProjectionCapability;
import io.github.lightrag.temporal.ProjectionCapabilityLevel;
import io.github.lightrag.temporal.ProjectionEvent;
import io.github.lightrag.temporal.ProjectionIncident;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.RelationProjectionOutbox;
import io.github.lightrag.temporal.RelationProjectionStore;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalQuerySpec;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Fault injection for the projection write/read contract in §7.4 and §12.3 gate 11.
 *
 * <p>The tests intentionally do not assert that a takeover rejects every in-flight old write. A
 * level-C backend only promises best-effort rejection; the guarantee is a verified rebuild behind
 * the recovery barrier.</p>
 */
class ProjectionFaultInjectionTest {

    private static final String WS = "workspace-faults";
    private static final String OTHER_WS = "workspace-faults-other";
    private static final Instant RECORDED = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant NOW = Instant.parse("2024-06-01T00:00:00Z");
    private static final String EDGE_RELATION = "works_for";
    private static final String SRC = "person:alice";
    private static final String TGT = "org:acme";

    @Test
    void levelARejectsLateUpsertAfterTombstone() {
        LeveledProjectionStore store = new LeveledProjectionStore(ProjectionCapabilityLevel.A);
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> NOW);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        ProjectionRecoveryBarrier barrier = new ProjectionRecoveryBarrier();
        EdgeProjector projector = new EdgeProjector(WS, assertions, store, outbox, barrier);

        String edgeId = append(assertions, "a1", WS);
        outbox.enqueue(event(WS, edgeId, "upsert-1", 1, false));
        assertThat(projector.projectPending("owner", 10, NOW).processed()).isEqualTo(1);
        assertThat(store.find(WS, edgeId)).isPresent();

        assertions.markRetracted(WS, "a1", NOW, "source removed");
        outbox.enqueue(event(WS, edgeId, "delete-2", 2, true));
        assertThat(projector.projectPending("owner", 10, NOW).processed()).isEqualTo(1);
        assertThat(store.find(WS, edgeId)).isEmpty();
        assertThat(barrier.isReadable(WS, edgeId)).isTrue();

        assertThat(store.saveIfNewer(projection(WS, edgeId, 1, 1, assertions)).accepted()).isFalse();
        assertThat(store.find(WS, edgeId)).isEmpty();
    }

    @Test
    void levelBDeleteDowngradesToLevelCAndNeverRecoversAutomatically() {
        LeveledProjectionStore store = new LeveledProjectionStore(ProjectionCapabilityLevel.B);
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> NOW);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        ProjectionRecoveryBarrier barrier = new ProjectionRecoveryBarrier();
        EdgeProjector projector = new EdgeProjector(WS, assertions, store, outbox, barrier);
        Supplier<Instant> clock = () -> NOW;

        String edgeId = append(assertions, "a1", WS);
        outbox.enqueue(event(WS, edgeId, "upsert-1", 1, false));
        projector.projectPending("owner", 10, NOW);
        assertThat(store.find(WS, edgeId)).isPresent();
        assertThat(barrier.isReadable(WS, edgeId)).isTrue();

        outbox.enqueue(event(WS, edgeId, "delete-2", 2, true));
        projector.projectPending("owner", 10, NOW);

        // Level B cannot tombstone, so the delete is replaced by a payload-free durable marker.
        RelationEdgeProjection marker = store.find(WS, edgeId).orElseThrow();
        assertThat(marker.projectionDirty()).isTrue();
        assertThat(marker.attributes())
            .containsEntry(ProjectionIncident.REASON_ATTRIBUTE, "DELETE_ON_UNSAFE_LEVEL");
        assertThat(store.projectionIncidents(WS)).singleElement()
            .extracting(ProjectionIncident::reason)
            .isEqualTo(ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL);
        assertThat(barrier.incident(WS, edgeId)).get()
            .extracting(ProjectionRecoveryBarrier.Incident::reason)
            .isEqualTo(ProjectionRecoveryBarrier.Reason.DELETE_ON_UNSAFE_LEVEL);

        // The marker fence rejects a delayed upsert below it...
        assertThat(store.saveIfNewer(projection(WS, edgeId, 0, 1, assertions)).accepted()).isFalse();
        // ...and a newer conditional write may replace the content but cannot clear the incident.
        assertThat(store.saveIfNewer(stale(projection(WS, edgeId, 5, 5, assertions))).accepted())
            .isTrue();
        assertThat(store.find(WS, edgeId)).get()
            .satisfies(stored -> {
                assertThat(stored.projectionDirty()).isTrue();
                assertThat(stored.attributes())
                    .containsEntry(ProjectionIncident.REASON_ATTRIBUTE, "DELETE_ON_UNSAFE_LEVEL");
                assertThat(stored.description()).isEqualTo("stale projection");
            });
        assertThat(store.projectionIncidents(WS)).hasSize(1);

        // A restarted worker restores the incident from the store, not from process memory.
        EdgeProjector restarted = new EdgeProjector(
            WS, assertions, store, outbox, new ProjectionRecoveryBarrier()
        );
        assertThat(restarted.recoveryBarrier().incident(WS, edgeId)).isPresent();

        // The durable incident, not the in-memory barrier, keeps a fresh view closed. The
        // assertion layer still answers ordinary neighborhood queries because a1 was never
        // retracted: the delete only removed the projection.
        DefaultTemporalGraphView view = new DefaultTemporalGraphView(
            store, assertions, null, clock, new ProjectionRecoveryBarrier()
        );
        assertThat(view.edgeView(WS, edgeId, TemporalQuerySpec.none())).isEmpty();
        assertThat(view.neighbors(WS, SRC, Direction.OUT, null, TemporalQuerySpec.none(), 10, null).edges())
            .hasSize(1);

        // A rebuild alone, even with level-C-class evidence, does not clear a level-B downgrade.
        assertThat(barrier.attemptRecovery(
            WS, edgeId, ProjectionCapability.levelB("b", "test"),
            ProjectionRecoveryBarrier.Evidence.isolatedDrainedAndRebuilt("rebuilt"))).isFalse();
        assertThat(barrier.isReadable(WS, edgeId)).isFalse();

        // A clean rebuild no longer clears the incident: reads stay closed until the explicit
        // recovery below, even for a view built with an empty in-memory barrier.
        RelationEdgeProjection rebuilt = projector.rebuild(edgeId, NOW).orElseThrow();
        store.save(rebuilt);
        assertThat(store.projectionIncidents(WS)).hasSize(1);
        assertThat(view.edgeView(WS, edgeId, TemporalQuerySpec.none())).isEmpty();

        // Only an explicit recovery clears the durable marker, and the upgraded store still needs a
        // verified rebuild before reads resume.
        ProjectionCapability upgraded = ProjectionCapability.levelA("a", "upgraded");
        assertThat(projector.recover(
            edgeId, upgraded, ProjectionRecoveryBarrier.Evidence.rebuildVerified("upgraded + rebuilt")
        )).isTrue();
        assertThat(barrier.isReadable(WS, edgeId)).isTrue();
        assertThat(store.projectionIncidents(WS)).isEmpty();
        assertThat(view.edgeView(WS, edgeId, TemporalQuerySpec.none())).isPresent();
    }

    @Test
    void levelCRebuildStaysBypassedUntilIsolationAndRemoteDrainAreProven() {
        LeveledProjectionStore store = new LeveledProjectionStore(ProjectionCapabilityLevel.C);
        AtomicReference<Instant> clock = new AtomicReference<>(NOW);
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(clock::get);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        ProjectionRecoveryBarrier barrier = new ProjectionRecoveryBarrier();
        EdgeProjector projector = new EdgeProjector(
            WS, assertions, store, new RejectingAckOutbox(outbox), barrier
        );
        Supplier<Instant> fixed = () -> NOW;

        String edgeId = append(assertions, "a1", WS);
        outbox.enqueue(event(WS, edgeId, "upsert-1", 1, false));

        EdgeProjector.ProjectionRunResult lost = projector.projectPending("owner-a", 10, NOW);
        assertThat(lost.processed()).isEqualTo(1);
        assertThat(store.find(WS, edgeId)).isPresent();
        assertThat(barrier.incident(WS, edgeId)).get()
            .extracting(ProjectionRecoveryBarrier.Incident::reason)
            .isEqualTo(ProjectionRecoveryBarrier.Reason.LEASE_LOST);
        assertThat(store.find(WS, edgeId)).get()
            .extracting(RelationEdgeProjection::projectionDirty)
            .isEqualTo(true);

        // The bypass is durable: a restarted process with an empty in-memory barrier still refuses.
        DefaultTemporalGraphView afterRestart = new DefaultTemporalGraphView(
            store, assertions, null, fixed, new ProjectionRecoveryBarrier()
        );
        assertThat(afterRestart.edgeView(WS, edgeId, TemporalQuerySpec.none())).isEmpty();

        DefaultTemporalGraphView view = new DefaultTemporalGraphView(
            store, assertions, null, fixed, barrier
        );
        assertThat(view.edgeView(WS, edgeId, TemporalQuerySpec.none())).isEmpty();
        // The assertion layer still answers temporal queries while the projection is bypassed.
        assertThat(view.neighbors(WS, SRC, Direction.OUT, null, TemporalQuerySpec.current(), 10, null).edges())
            .hasSize(1);

        ProjectionCapability levelC = ProjectionCapability.levelC("c", "test");
        assertThat(barrier.attemptRecovery(
            WS, edgeId, levelC, ProjectionRecoveryBarrier.Evidence.rebuildVerified("rebuild only"))).isFalse();
        assertThat(barrier.attemptRecovery(
            WS, edgeId, levelC, new ProjectionRecoveryBarrier.Evidence(
                true, false, true, true, "old executor stopped, drain unknown"))).isFalse();
        assertThat(barrier.isReadable(WS, edgeId)).isFalse();

        // Recovery requires an actual rebuild, and the clean payload alone does not clear the
        // durable incident: a view with no in-memory barrier stays blocked.
        RelationEdgeProjection rebuiltAfterDrain = projector.rebuild(edgeId, NOW).orElseThrow();
        store.save(rebuiltAfterDrain);
        assertThat(store.projectionIncidents(WS)).hasSize(1);
        assertThat(afterRestart.edgeView(WS, edgeId, TemporalQuerySpec.none())).isEmpty();
        assertThat(projector.recover(
            edgeId, levelC, ProjectionRecoveryBarrier.Evidence.isolatedDrainedAndRebuilt(
                "old process exited; remote session drained; rebuild verified"))).isTrue();
        assertThat(barrier.isReadable(WS, edgeId)).isTrue();
        assertThat(store.projectionIncidents(WS)).isEmpty();
        assertThat(view.edgeView(WS, edgeId, TemporalQuerySpec.none())).isPresent();
        assertThat(afterRestart.edgeView(WS, edgeId, TemporalQuerySpec.none())).isPresent();
        assertThat(store.find(WS, edgeId)).get()
            .extracting(RelationEdgeProjection::projectionDirty)
            .isEqualTo(false);

        // A restarted worker can reclaim the expired unacknowledged event and converge.
        clock.set(NOW.plusSeconds(120));
        EdgeProjector restarted = new EdgeProjector(WS, assertions, store, outbox, barrier);
        EdgeProjector.ProjectionRunResult resumed =
            restarted.projectPending("owner-b", 10, clock.get());
        assertThat(resumed.claimed()).isEqualTo(1);
        assertThat(outbox.lag(WS)).isZero();
        assertThat(store.find(WS, edgeId)).isPresent();
    }

    @Test
    void recoveryCannotEraseAnIncidentRecordedWhileItsClearWasInFlight() {
        RacingClearStore store = new RacingClearStore(ProjectionCapabilityLevel.C);
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> NOW);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        ProjectionRecoveryBarrier barrier = new ProjectionRecoveryBarrier();
        EdgeProjector projector = new EdgeProjector(
            WS, assertions, store, new RejectingAckOutbox(outbox), barrier
        );

        String edgeId = append(assertions, "a1", WS);
        outbox.enqueue(event(WS, edgeId, "e1", 1, false));
        assertThat(projector.projectPending("owner-a", 10, NOW).processed()).isEqualTo(1);
        ProjectionIncident lost = store.projectionIncidents(WS).get(0);
        assertThat(lost.reason()).isEqualTo(ProjectionIncident.Reason.LEASE_LOST);

        // A concurrent observation of the same incident lands between the recovery's read and its
        // conditional clear. The durable identity is unchanged, so the clear succeeds and only the
        // generation counter can tell that a newer record has to survive.
        store.raceNextClear(barrier);
        assertThatThrownBy(() -> projector.recover(
            edgeId,
            ProjectionCapability.levelC("c", "test"),
            ProjectionRecoveryBarrier.Evidence.isolatedDrainedAndRebuilt("drained and rebuilt")
        )).isInstanceOfSatisfying(TemporalValidationException.class,
            ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.TEMPORAL_UNSUPPORTED));
        assertThat(barrier.isReadable(WS, edgeId)).isFalse();

        // The cleared durable record must have been re-parked, with the same fence it carried.
        assertThat(store.projectionIncidents(WS)).singleElement().satisfies(incident -> {
            assertThat(incident.edgeId()).isEqualTo(edgeId);
            assertThat(incident.reason()).isEqualTo(ProjectionIncident.Reason.LEASE_LOST);
            assertThat(incident.sourceWatermark()).isEqualTo(lost.sourceWatermark());
            assertThat(incident.projectionVersion()).isEqualTo(lost.projectionVersion());
        });

        // A restarted worker rebuilds its barrier from durable state, so the re-parked incident
        // must keep the edge unreadable after the process that lost the race exits.
        EdgeProjector restarted = new EdgeProjector(
            WS, assertions, store, outbox, new ProjectionRecoveryBarrier()
        );
        assertThat(restarted.recoveryBarrier().incident(WS, edgeId)).get()
            .extracting(ProjectionRecoveryBarrier.Incident::reason)
            .isEqualTo(ProjectionRecoveryBarrier.Reason.LEASE_LOST);
        DefaultTemporalGraphView view = new DefaultTemporalGraphView(
            store, assertions, null, () -> NOW, new ProjectionRecoveryBarrier()
        );
        assertThat(view.edgeView(WS, edgeId, TemporalQuerySpec.none())).isEmpty();
    }

    @Test
    void recoveryCannotEraseAnObservationThatMovedTheDurableIdentity() {
        BumpingRacingClearStore store = new BumpingRacingClearStore(ProjectionCapabilityLevel.C);
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> NOW);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        ProjectionRecoveryBarrier barrier = new ProjectionRecoveryBarrier();
        EdgeProjector projector = new EdgeProjector(
            WS, assertions, store, new RejectingAckOutbox(outbox), barrier
        );

        String edgeId = append(assertions, "a1", WS);
        outbox.enqueue(event(WS, edgeId, "e1", 1, false));
        assertThat(projector.projectPending("owner-a", 10, NOW).processed()).isEqualTo(1);
        ProjectionIncident lost = store.projectionIncidents(WS).get(0);

        // The concurrent observation advances the durable identity. The store, not the local
        // barrier, rejects the clear: the recovery must fail closed and leave the record intact.
        store.raceNextClear();
        assertThatThrownBy(() -> projector.recover(
            edgeId,
            ProjectionCapability.levelC("c", "test"),
            ProjectionRecoveryBarrier.Evidence.isolatedDrainedAndRebuilt("drained and rebuilt")
        )).isInstanceOfSatisfying(TemporalValidationException.class,
            ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.TEMPORAL_UNSUPPORTED));
        assertThat(barrier.isReadable(WS, edgeId)).isFalse();
        assertThat(store.projectionIncidents(WS)).singleElement().satisfies(incident -> {
            assertThat(incident.reason()).isEqualTo(ProjectionIncident.Reason.LEASE_LOST);
            assertThat(incident.sourceWatermark()).isEqualTo(lost.sourceWatermark());
            assertThat(incident.projectionVersion()).isEqualTo(lost.projectionVersion());
            assertThat(incident.recordedAt()).isAfter(lost.recordedAt());
        });

        // A restart rebuilds from the surviving record, so the edge stays unreadable.
        EdgeProjector restarted = new EdgeProjector(
            WS, assertions, store, outbox, new ProjectionRecoveryBarrier()
        );
        assertThat(restarted.recoveryBarrier().incident(WS, edgeId)).get()
            .extracting(ProjectionRecoveryBarrier.Incident::reason)
            .isEqualTo(ProjectionRecoveryBarrier.Reason.LEASE_LOST);
    }

    @Test
    void recoveryWaitsForAnObservationWhoseDurableWriteIsStillPending() {
        LeveledProjectionStore store = new LeveledProjectionStore(ProjectionCapabilityLevel.C);
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> NOW);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        ProjectionRecoveryBarrier barrier = new ProjectionRecoveryBarrier();
        EdgeProjector projector = new EdgeProjector(
            WS, assertions, store, new RejectingAckOutbox(outbox), barrier
        );

        String edgeId = append(assertions, "a1", WS);
        outbox.enqueue(event(WS, edgeId, "e1", 1, false));
        assertThat(projector.projectPending("owner-a", 10, NOW).processed()).isEqualTo(1);
        ProjectionIncident lost = store.projectionIncidents(WS).get(0);

        // A concurrent writer registered its observation and its pending write in one step, but has
        // not persisted it yet. Clearing the validated record now would erase the only durable
        // trace of that observation if the process died before its write landed.
        barrier.beginLeaseLostObservation(WS, edgeId, "observation in flight");
        assertThatThrownBy(() -> projector.recover(
            edgeId,
            ProjectionCapability.levelC("c", "test"),
            ProjectionRecoveryBarrier.Evidence.isolatedDrainedAndRebuilt("drained and rebuilt")
        )).isInstanceOfSatisfying(TemporalValidationException.class,
            ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.TEMPORAL_UNSUPPORTED));
        assertThat(barrier.isReadable(WS, edgeId)).isFalse();
        assertThat(store.projectionIncidents(WS)).singleElement().satisfies(incident -> {
            assertThat(incident.reason()).isEqualTo(ProjectionIncident.Reason.LEASE_LOST);
            assertThat(incident.recordedAt()).isEqualTo(lost.recordedAt());
        });

        // Once the observation's durable write completed, a fresh recovery may clear it.
        barrier.endObservation(WS, edgeId);
        assertThat(projector.recover(
            edgeId,
            ProjectionCapability.levelC("c", "test"),
            ProjectionRecoveryBarrier.Evidence.isolatedDrainedAndRebuilt("drained and rebuilt")
        )).isTrue();
        assertThat(barrier.isReadable(WS, edgeId)).isTrue();
        assertThat(store.projectionIncidents(WS)).isEmpty();
    }

    @Test
    void aRejectedProtectionWriteIsRetriedBeforeTheBlockedEdgeIsSkipped() {
        AtomicReference<Instant> clock = new AtomicReference<>(NOW);
        FailingIncidentStore store = new FailingIncidentStore(ProjectionCapabilityLevel.C);
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(clock::get);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        ProjectionRecoveryBarrier barrier = new ProjectionRecoveryBarrier();
        EdgeProjector projector = new EdgeProjector(
            WS, assertions, store, new RejectingAckOutbox(outbox), barrier
        );

        String edgeId = append(assertions, "a1", WS);
        outbox.enqueue(event(WS, edgeId, "e1", 1, false));
        store.failIncidentWrites(1);

        // The payload write succeeds, then the lease is lost and the registry rejects the incident.
        assertThat(projector.projectPending("owner-a", 10, NOW).failed()).isEqualTo(1);
        assertThat(store.projectionIncidents(WS)).isEmpty();
        assertThat(barrier.pendingProtection(WS, edgeId)).isPresent();
        assertThat(barrier.isReadable(WS, edgeId)).isFalse();
        DefaultTemporalGraphView blocked = new DefaultTemporalGraphView(
            store, assertions, null, () -> NOW, barrier
        );
        assertThat(blocked.edgeView(WS, edgeId, TemporalQuerySpec.none())).isEmpty();

        // The unacknowledged event is reclaimed after the backoff. The obligation is retried before
        // the blocked edge is skipped, so the protection stops being memory-only.
        clock.set(NOW.plusSeconds(120));
        EdgeProjector.ProjectionRunResult resumed =
            projector.projectPending("owner-b", 10, clock.get());
        assertThat(resumed.claimed()).isEqualTo(1);
        assertThat(barrier.pendingProtection(WS, edgeId)).isEmpty();
        assertThat(barrier.isReadable(WS, edgeId)).isFalse();
        assertThat(store.projectionIncidents(WS)).singleElement()
            .extracting(ProjectionIncident::reason)
            .isEqualTo(ProjectionIncident.Reason.LEASE_LOST);

        // A restart rebuilds the same protection from durable state.
        EdgeProjector restarted = new EdgeProjector(
            WS, assertions, store, outbox, new ProjectionRecoveryBarrier()
        );
        assertThat(restarted.recoveryBarrier().incident(WS, edgeId)).get()
            .extracting(ProjectionRecoveryBarrier.Incident::reason)
            .isEqualTo(ProjectionRecoveryBarrier.Reason.LEASE_LOST);
    }

    @Test
    void aFailedProtectionWriteSurvivesACrashThroughTheDurableOutboxObligation() {
        AtomicReference<Instant> clock = new AtomicReference<>(NOW);
        FailingIncidentStore store = new FailingIncidentStore(ProjectionCapabilityLevel.C);
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(clock::get);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        EdgeProjector projector = new EdgeProjector(
            WS, assertions, store, new RejectingAckOutbox(outbox), new ProjectionRecoveryBarrier()
        );

        String edgeId = append(assertions, "a1", WS);
        outbox.enqueue(event(WS, edgeId, "e1", 1, false));
        store.failIncidentWrites(1);

        // The single-writer store records the obligation before its remote write, so even though
        // the registry rejects the incident the edge is already durably marked as unresolved.
        assertThat(projector.projectPending("owner-a", 10, NOW).failed()).isEqualTo(1);
        assertThat(store.projectionIncidents(WS)).isEmpty();
        assertThat(outbox.unsettledProjectionEdges(WS)).containsExactly(edgeId);

        // A crash drops the in-memory obligation. Only the relational marker survives.
        EdgeProjector restarted = new EdgeProjector(
            WS, assertions, store, outbox, new ProjectionRecoveryBarrier()
        );
        assertThat(restarted.recoveryBarrier().isReadable(WS, edgeId)).isFalse();
        assertThat(restarted.recoveryBarrier().incident(WS, edgeId)).get()
            .extracting(ProjectionRecoveryBarrier.Incident::reason)
            .isEqualTo(ProjectionRecoveryBarrier.Reason.LEASE_LOST);

        // Level C still needs isolation, remote drain, and a verified rebuild before reads resume.
        assertThat(restarted.recover(
            edgeId,
            ProjectionCapability.levelC("c", "test"),
            ProjectionRecoveryBarrier.Evidence.rebuildVerified("rebuild only")
        )).isFalse();
        assertThat(restarted.recoveryBarrier().isReadable(WS, edgeId)).isFalse();

        assertThat(restarted.recover(
            edgeId,
            ProjectionCapability.levelC("c", "test"),
            ProjectionRecoveryBarrier.Evidence.isolatedDrainedAndRebuilt("drained and rebuilt")
        )).isTrue();
        assertThat(restarted.recoveryBarrier().isReadable(WS, edgeId)).isTrue();
        assertThat(outbox.unsettledProjectionEdges(WS)).isEmpty();

        // The unacknowledged event is reclaimed once the obligation is gone.
        clock.set(NOW.plusSeconds(120));
        assertThat(restarted.projectPending("owner-b", 10, clock.get()).claimed()).isEqualTo(1);
        assertThat(restarted.recoveryBarrier().isReadable(WS, edgeId)).isTrue();
        assertThat(outbox.unsettledProjectionEdges(WS)).isEmpty();
    }

    @Test
    void anAmbiguousLevelCWriteFailureKeepsTheEdgeQuarantinedUntilVerifiedRecovery() {
        ThrowingSaveStore store = new ThrowingSaveStore();
        AtomicReference<Instant> clock = new AtomicReference<>(NOW);
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(clock::get);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        ProjectionRecoveryBarrier barrier = new ProjectionRecoveryBarrier();
        EdgeProjector projector = new EdgeProjector(WS, assertions, store, outbox, barrier);

        String edgeId = append(assertions, "a1", WS);
        outbox.enqueue(event(WS, edgeId, "e1", 1, false));

        // A timed-out remote call may still be applied after the writer gives up. Level C cannot
        // repair that with a conditional write, so the edge must not become readable again.
        assertThat(projector.projectPending("owner-a", 10, NOW).failed()).isEqualTo(1);
        assertThat(barrier.isReadable(WS, edgeId)).isFalse();
        assertThat(store.projectionIncidents(WS)).singleElement()
            .extracting(ProjectionIncident::reason)
            .isEqualTo(ProjectionIncident.Reason.LEASE_LOST);
        assertThat(outbox.unsettledProjectionEdges(WS)).containsExactly(edgeId);

        // An ordinary retry must not resume the write just because the store now answers again.
        store.stopFailing();
        clock.set(NOW.plusSeconds(120));
        EdgeProjector.ProjectionRunResult retried = projector.projectPending("owner-b", 10, clock.get());
        assertThat(retried.claimed()).isEqualTo(1);
        assertThat(retried.skipped()).isEqualTo(1);
        // The incident write parks a dirty marker, so "no row" is not the invariant here: the
        // blocked edge must simply never reach the remote write again.
        assertThat(store.writeAttempts()).isZero();
        assertThat(barrier.isReadable(WS, edgeId)).isFalse();

        // A rebuild alone does not prove the accepted request is gone.
        assertThat(projector.recover(
            edgeId,
            ProjectionCapability.levelC("c", "test"),
            ProjectionRecoveryBarrier.Evidence.rebuildVerified("rebuild only")
        )).isFalse();
        assertThat(barrier.isReadable(WS, edgeId)).isFalse();

        assertThat(projector.recover(
            edgeId,
            ProjectionCapability.levelC("c", "test"),
            ProjectionRecoveryBarrier.Evidence.isolatedDrainedAndRebuilt("drained and rebuilt")
        )).isTrue();
        assertThat(barrier.isReadable(WS, edgeId)).isTrue();
        assertThat(outbox.unsettledProjectionEdges(WS)).isEmpty();
    }

    @Test
    void recoveryRefusesToClearAFirstIncidentWhoseDurableWriteIsStillPending() {
        LeveledProjectionStore store = new LeveledProjectionStore(ProjectionCapabilityLevel.C);
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> NOW);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        ProjectionRecoveryBarrier barrier = new ProjectionRecoveryBarrier();
        EdgeProjector projector = new EdgeProjector(WS, assertions, store, outbox, barrier);

        String edgeId = append(assertions, "a1", WS);
        // The combined registration landed, but its durable write has not returned yet. There is no
        // previous durable record, so the earlier clear path had nothing to condition on.
        barrier.beginLeaseLostObservation(WS, edgeId, "observation in flight");

        assertThatThrownBy(() -> projector.recover(
            edgeId,
            ProjectionCapability.levelC("c", "test"),
            ProjectionRecoveryBarrier.Evidence.isolatedDrainedAndRebuilt("drained and rebuilt")
        )).isInstanceOfSatisfying(TemporalValidationException.class,
            ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.TEMPORAL_UNSUPPORTED));
        assertThat(barrier.isReadable(WS, edgeId)).isFalse();

        barrier.endObservation(WS, edgeId);
        assertThat(projector.recover(
            edgeId,
            ProjectionCapability.levelC("c", "test"),
            ProjectionRecoveryBarrier.Evidence.isolatedDrainedAndRebuilt("drained and rebuilt")
        )).isTrue();
        assertThat(barrier.isReadable(WS, edgeId)).isTrue();
    }

    @Test
    void aRejectedRetryEntersTheFailureProtocolInsteadOfBeingSkipped() {
        AtomicReference<Instant> clock = new AtomicReference<>(NOW);
        RejectingIncidentStore store = new RejectingIncidentStore(ProjectionCapabilityLevel.C);
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(clock::get);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        ProjectionRecoveryBarrier barrier = new ProjectionRecoveryBarrier();
        EdgeProjector projector = new EdgeProjector(
            WS, assertions, store, new RejectingAckOutbox(outbox), barrier
        );

        String edgeId = append(assertions, "a1", WS);
        outbox.enqueue(event(WS, edgeId, "e1", 1, false));
        store.rejectIncidentWrites(2);

        assertThat(projector.projectPending("owner-a", 10, NOW).failed()).isEqualTo(1);
        assertThat(barrier.pendingProtection(WS, edgeId)).isPresent();

        // The retry is rejected again. That is a failure, not a silent skip: the event must be
        // released for backoff and eventually reach the attempt limit.
        clock.set(NOW.plusSeconds(120));
        EdgeProjector.ProjectionRunResult rejected =
            projector.projectPending("owner-b", 10, clock.get());
        assertThat(rejected.failed()).isEqualTo(1);
        assertThat(rejected.skipped()).isZero();
        assertThat(barrier.pendingProtection(WS, edgeId)).isPresent();
        assertThat(store.projectionIncidents(WS)).isEmpty();

        clock.set(NOW.plusSeconds(600));
        assertThat(projector.projectPending("owner-c", 10, clock.get()).claimed()).isEqualTo(1);
        assertThat(barrier.pendingProtection(WS, edgeId)).isEmpty();
        assertThat(store.projectionIncidents(WS)).singleElement()
            .extracting(ProjectionIncident::reason)
            .isEqualTo(ProjectionIncident.Reason.LEASE_LOST);
        assertThat(barrier.isReadable(WS, edgeId)).isFalse();
    }

    @Test
    void recoveryRestoresTheBarrierWhenAnExternalObservationLandsAfterTheClear() {
        PostClearObservationStore store = new PostClearObservationStore(ProjectionCapabilityLevel.C);
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> NOW);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        ProjectionRecoveryBarrier barrier = new ProjectionRecoveryBarrier();
        EdgeProjector projector = new EdgeProjector(
            WS, assertions, store, new RejectingAckOutbox(outbox), barrier
        );

        String edgeId = append(assertions, "a1", WS);
        outbox.enqueue(event(WS, edgeId, "e1", 1, false));
        assertThat(projector.projectPending("owner-a", 10, NOW).processed()).isEqualTo(1);

        // Another process records an observation immediately after the local clear. The local
        // pending gate cannot see it, so the post-clear re-read has to keep the edge closed.
        store.raceAfterClear();
        assertThatThrownBy(() -> projector.recover(
            edgeId,
            ProjectionCapability.levelC("c", "test"),
            ProjectionRecoveryBarrier.Evidence.isolatedDrainedAndRebuilt("drained and rebuilt")
        )).isInstanceOfSatisfying(TemporalValidationException.class,
            ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.TEMPORAL_UNSUPPORTED));
        assertThat(barrier.isReadable(WS, edgeId)).isFalse();
        assertThat(store.projectionIncidents(WS)).singleElement()
            .extracting(ProjectionIncident::reason)
            .isEqualTo(ProjectionIncident.Reason.LEASE_LOST);

        EdgeProjector restarted = new EdgeProjector(
            WS, assertions, store, outbox, new ProjectionRecoveryBarrier()
        );
        assertThat(restarted.recoveryBarrier().incident(WS, edgeId)).get()
            .extracting(ProjectionRecoveryBarrier.Incident::reason)
            .isEqualTo(ProjectionRecoveryBarrier.Reason.LEASE_LOST);
        DefaultTemporalGraphView view = new DefaultTemporalGraphView(
            store, assertions, null, () -> NOW, new ProjectionRecoveryBarrier()
        );
        assertThat(view.edgeView(WS, edgeId, TemporalQuerySpec.none())).isEmpty();
    }

    @Test
    void levelCBestEffortRejectionIsRepairedByRebuildNotAssumed() {
        LeveledProjectionStore store = new LeveledProjectionStore(ProjectionCapabilityLevel.C);
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> NOW);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        EdgeProjector projector = new EdgeProjector(
            WS, assertions, store, outbox, new ProjectionRecoveryBarrier()
        );

        String edgeId = append(assertions, "a1", WS);
        RelationEdgeProjection rebuilt = projector.rebuild(edgeId, NOW).orElseThrow();
        store.save(rebuilt);
        long rebuildVersion = rebuilt.projectionVersion();

        // Level C does not promise to reject an in-flight old write; the test records what happens
        // instead of asserting a guarantee the backend does not make.
        RelationEdgeProjection delayedOld = stale(
            projection(WS, edgeId, 0, rebuildVersion - 1, assertions));
        assertThat(store.saveIfNewer(delayedOld).accepted()).isTrue();
        assertThat(store.find(WS, edgeId)).get()
            .extracting(RelationEdgeProjection::description)
            .isEqualTo("stale projection");

        // The stale write may also regress the local guard's stored version, so a C-level rebuild
        // repairs content rather than promising a strictly increasing counter.
        RelationEdgeProjection repaired = projector.rebuild(edgeId, NOW).orElseThrow();
        store.save(repaired);
        assertThat(repaired.projectionVersion()).isGreaterThanOrEqualTo(rebuildVersion);
        assertThat(repaired.assertionIds()).containsExactly("a1");
        assertThat(repaired.validityWindows()).containsExactly(rebuilt.validityWindows().get(0));
        assertThat(store.find(WS, edgeId)).get()
            .satisfies(stored -> {
                assertThat(stored.assertionIds()).isEqualTo(List.of("a1"));
                assertThat(stored.description()).isEqualTo(rebuilt.description());
                assertThat(stored.attributes()).doesNotContainKey("stale");
            });

        LeveledProjectionStore levelA = new LeveledProjectionStore(ProjectionCapabilityLevel.A);
        InMemoryAssertionStore assertionsA = new InMemoryAssertionStore();
        String edgeA = append(assertionsA, "a1", WS);
        EdgeProjector projectorA = new EdgeProjector(
            WS, assertionsA, levelA, new InMemoryRelationProjectionOutbox(() -> NOW),
            new ProjectionRecoveryBarrier()
        );
        RelationEdgeProjection first = projectorA.rebuild(edgeA, NOW).orElseThrow();
        levelA.save(first);
        assertThat(levelA.saveIfNewer(
            projection(WS, edgeA, 0, first.projectionVersion() - 1, assertionsA)).accepted()).isFalse();
    }

    @Test
    void levelATakeoverPayloadSurvivesADelayedConsumerMutation() throws Exception {
        LeveledProjectionStore store = new LeveledProjectionStore(ProjectionCapabilityLevel.A);
        AtomicReference<Instant> clock = new AtomicReference<>(NOW);
        PausingLeaseOutbox outbox = new PausingLeaseOutbox(clock::get);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        EdgeProjector oldConsumer = new EdgeProjector(
            WS, assertions, store, outbox, new ProjectionRecoveryBarrier()
        );

        String edgeId = append(assertions, "a1", WS);
        outbox.enqueue(event(WS, edgeId, "e1", 1, false));

        EdgeProjector.ProjectionRunResult[] oldResult = new EdgeProjector.ProjectionRunResult[1];
        Thread oldThread = new Thread(
            () -> oldResult[0] = oldConsumer.projectPending("old-owner", 10, NOW),
            "old-consumer"
        );
        oldThread.start();
        assertThat(outbox.awaitPaused()).isTrue();

        // The paused consumer already built its payload from a1. The takeover sees a1+a2, so its
        // fence and content are both distinct from the delayed mutation.
        append(assertions, "a2", WS);
        clock.set(NOW.plusSeconds(61));
        EdgeProjector takeover = new EdgeProjector(
            WS, assertions, store, outbox, new ProjectionRecoveryBarrier()
        );
        EdgeProjector.ProjectionRunResult takeoverResult =
            takeover.projectPending("new-owner", 10, clock.get());
        assertThat(takeoverResult.processed()).isEqualTo(1);
        RelationEdgeProjection afterTakeover = store.find(WS, edgeId).orElseThrow();
        assertThat(afterTakeover.assertionIds()).containsExactly("a1", "a2");
        assertThat(afterTakeover.description()).isEqualTo("assertion a2");

        outbox.resumeOld();
        oldThread.join(10_000);
        assertThat(oldThread.isAlive()).isFalse();
        assertThat(oldResult[0].processed()).isZero();
        assertThat(oldResult[0].skipped()).isEqualTo(1);

        // The delayed mutation carries the fence of the event the takeover already retired, so it
        // is skipped before the store is touched and the whole takeover payload survives.
        RelationEdgeProjection stored = store.find(WS, edgeId).orElseThrow();
        assertThat(stored.assertionIds()).isEqualTo(afterTakeover.assertionIds());
        assertThat(stored.description()).isEqualTo(afterTakeover.description());
        assertThat(stored.attributes()).isEqualTo(afterTakeover.attributes());
        assertThat(stored.attributeConflicts()).isEqualTo(afterTakeover.attributeConflicts());
        assertThat(stored.sourceChunkIds()).isEqualTo(afterTakeover.sourceChunkIds());
        assertThat(stored.filePaths()).isEqualTo(afterTakeover.filePaths());
        assertThat(stored.projectionVersion()).isEqualTo(afterTakeover.projectionVersion());
        assertThat(stored.sourceWatermark()).isEqualTo(afterTakeover.sourceWatermark());
        assertThat(stored.projectionDirty()).isFalse();
        assertThat(store.projectionIncidents(WS)).isEmpty();
    }

    @Test
    void storeFenceRejectsADelayedWriteThatPassedTheLeaseAndFreshnessChecks() throws Exception {
        PausingStore store = new PausingStore(ProjectionCapabilityLevel.A);
        AtomicReference<Instant> clock = new AtomicReference<>(NOW);
        PausingLeaseOutbox outbox = new PausingLeaseOutbox(clock::get, false);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        EdgeProjector oldConsumer = new EdgeProjector(
            WS, assertions, store, outbox, new ProjectionRecoveryBarrier()
        );

        String edgeId = append(assertions, "a1", WS);
        outbox.enqueue(event(WS, edgeId, "e1", 1, false));

        // The delay sits inside the store, after the projector's lease and freshness checks.
        store.pauseNextWrite();
        EdgeProjector.ProjectionRunResult[] oldResult = new EdgeProjector.ProjectionRunResult[1];
        Thread oldThread = new Thread(
            () -> oldResult[0] = oldConsumer.projectPending("old-owner", 10, NOW),
            "old-consumer"
        );
        oldThread.start();
        assertThat(store.awaitWritePaused()).isTrue();

        append(assertions, "a2", WS);
        clock.set(NOW.plusSeconds(61));
        EdgeProjector takeover = new EdgeProjector(
            WS, assertions, store, outbox, new ProjectionRecoveryBarrier()
        );
        assertThat(takeover.projectPending("new-owner", 10, clock.get()).processed()).isEqualTo(1);
        RelationEdgeProjection afterTakeover = store.find(WS, edgeId).orElseThrow();
        assertThat(afterTakeover.assertionIds()).containsExactly("a1", "a2");

        store.resumeWrite();
        oldThread.join(10_000);
        assertThat(oldThread.isAlive()).isFalse();
        assertThat(oldResult[0].processed()).isZero();
        assertThat(oldResult[0].skipped()).isEqualTo(1);

        // Nothing but the store's conditional write stands between the delayed payload and the
        // newer revision: the lease was validated at entry and freshness already passed.
        RelationEdgeProjection stored = store.find(WS, edgeId).orElseThrow();
        assertThat(stored.assertionIds()).isEqualTo(afterTakeover.assertionIds());
        assertThat(stored.description()).isEqualTo(afterTakeover.description());
        assertThat(stored.projectionVersion()).isEqualTo(afterTakeover.projectionVersion());
        assertThat(stored.sourceWatermark()).isEqualTo(afterTakeover.sourceWatermark());
        assertThat(stored.projectionDirty()).isFalse();
    }

    @Test
    void aLeaseLostBeforeTheCriticalSectionEntryBlocksTheMutationAtLevelC() {
        LeveledProjectionStore store = new LeveledProjectionStore(ProjectionCapabilityLevel.C);
        AtomicReference<Instant> clock = new AtomicReference<>(NOW);
        StealingOnEnterOutbox outbox = new StealingOnEnterOutbox(
            new InMemoryRelationProjectionOutbox(clock::get), clock
        );
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        EdgeProjector bootstrap = new EdgeProjector(
            WS, assertions, store, outbox, new ProjectionRecoveryBarrier()
        );

        String edgeId = append(assertions, "a1", WS);
        outbox.enqueue(event(WS, edgeId, "e1", 1, false));
        assertThat(bootstrap.projectPending("bootstrap", 10, NOW).processed()).isEqualTo(1);

        // A level-C store cannot reject a stale write, so the entry check is the only protection.
        // A takeover between claim and the critical section must stop the delete from reaching it.
        assertions.markRetracted(WS, "a1", NOW, "source removed");
        outbox.enqueue(event(WS, edgeId, "delete-2", 2, true));
        outbox.stealOnNextEnter();
        ProjectionRecoveryBarrier barrier = new ProjectionRecoveryBarrier();
        EdgeProjector oldConsumer = new EdgeProjector(WS, assertions, store, outbox, barrier);
        EdgeProjector.ProjectionRunResult result = oldConsumer.projectPending("old-owner", 10, NOW);

        assertThat(result.processed()).isZero();
        assertThat(result.skipped()).isEqualTo(1);
        assertThat(store.find(WS, edgeId)).get()
            .satisfies(stored -> {
                assertThat(stored.assertionIds()).containsExactly("a1");
                assertThat(stored.projectionDirty()).isTrue();
            });
        assertThat(store.projectionIncidents(WS))
            .extracting(ProjectionIncident::reason)
            .containsExactly(ProjectionIncident.Reason.LEASE_LOST);
        assertThat(barrier.isReadable(WS, edgeId)).isFalse();
        assertThat(new DefaultTemporalGraphView(
            store, assertions, null, () -> NOW, new ProjectionRecoveryBarrier()
        ).edgeView(WS, edgeId, TemporalQuerySpec.none())).isEmpty();
    }

    @Test
    void levelCDelayedWriteAfterTakeoverStaysBlockedUntilVerifiedRecovery() throws Exception {
        LeveledProjectionStore store = new LeveledProjectionStore(ProjectionCapabilityLevel.C);
        AtomicReference<Instant> clock = new AtomicReference<>(NOW);
        PausingLeaseOutbox outbox = new PausingLeaseOutbox(clock::get);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        EdgeProjector bootstrap = new EdgeProjector(
            WS, assertions, store, outbox, new ProjectionRecoveryBarrier()
        );

        String edgeId = append(assertions, "a1", WS);
        outbox.enqueue(event(WS, edgeId, "e1", 1, false));
        assertThat(bootstrap.projectPending("bootstrap", 10, NOW).processed()).isEqualTo(1);

        // The old consumer claims the next event and has built its payload before the pause.
        outbox.enqueue(event(WS, edgeId, "e2", 2, false));
        EdgeProjector oldConsumer = new EdgeProjector(
            WS, assertions, store, outbox, new ProjectionRecoveryBarrier()
        );
        EdgeProjector.ProjectionRunResult[] oldResult = new EdgeProjector.ProjectionRunResult[1];
        Thread oldThread = new Thread(
            () -> oldResult[0] = oldConsumer.projectPending("old-owner", 10, clock.get()),
            "old-consumer"
        );
        oldThread.start();
        assertThat(outbox.awaitPaused()).isTrue();

        // The takeover rebuilds the edge from the current assertions while the old writer hangs.
        append(assertions, "a2", WS);
        clock.set(NOW.plusSeconds(61));
        EdgeProjector takeover = new EdgeProjector(
            WS, assertions, store, outbox, new ProjectionRecoveryBarrier()
        );
        RelationEdgeProjection takeoverRebuild = takeover.rebuild(edgeId, clock.get()).orElseThrow();
        store.save(takeoverRebuild);
        assertThat(store.find(WS, edgeId).orElseThrow().assertionIds()).containsExactly("a1", "a2");

        outbox.resumeOld();
        oldThread.join(10_000);
        assertThat(oldThread.isAlive()).isFalse();
        assertThat(oldResult[0].processed()).isEqualTo(1);

        // Level C accepts the delayed write because its fence is genuinely newer; content built
        // before a2 is now served unless the lost lease is recorded durably.
        RelationEdgeProjection stored = store.find(WS, edgeId).orElseThrow();
        assertThat(stored.assertionIds()).containsExactly("a1");
        assertThat(stored.description()).isEqualTo("assertion a1");
        assertThat(stored.sourceWatermark()).isGreaterThan(takeoverRebuild.sourceWatermark());
        assertThat(stored.projectionDirty()).isTrue();
        assertThat(stored.attributes())
            .containsEntry(ProjectionIncident.REASON_ATTRIBUTE, ProjectionIncident.Reason.LEASE_LOST.name());
        assertThat(store.projectionIncidents(WS))
            .extracting(ProjectionIncident::reason)
            .containsExactly(ProjectionIncident.Reason.LEASE_LOST);
        // The delayed event was never acknowledged, so a restarted worker can still project it.
        assertThat(outbox.lag(WS)).isEqualTo(1);

        // A restarted process with an empty in-memory barrier still refuses the poisoned row.
        DefaultTemporalGraphView afterRestart = new DefaultTemporalGraphView(
            store, assertions, null, clock::get, new ProjectionRecoveryBarrier()
        );
        assertThat(afterRestart.edgeView(WS, edgeId, TemporalQuerySpec.none())).isEmpty();
        assertThat(afterRestart.neighbors(
            WS, SRC, Direction.OUT, null, TemporalQuerySpec.current(), 10, null
        ).edges()).hasSize(1);

        ProjectionRecoveryBarrier recovered = new ProjectionRecoveryBarrier();
        EdgeProjector restarted = new EdgeProjector(WS, assertions, store, outbox, recovered);
        assertThat(recovered.isReadable(WS, edgeId)).isFalse();
        DefaultTemporalGraphView blocked = new DefaultTemporalGraphView(
            store, assertions, null, clock::get, recovered
        );
        assertThat(blocked.edgeView(WS, edgeId, TemporalQuerySpec.none())).isEmpty();

        ProjectionCapability levelC = ProjectionCapability.levelC("c", "test");
        assertThat(recovered.attemptRecovery(
            WS, edgeId, levelC, ProjectionRecoveryBarrier.Evidence.rebuildVerified("rebuild only")
        )).isFalse();

        RelationEdgeProjection repaired = restarted.rebuild(edgeId, clock.get()).orElseThrow();
        store.save(repaired);
        assertThat(repaired.assertionIds()).containsExactly("a1", "a2");
        // A clean rebuild keeps the durable incident, so reads stay blocked until the explicit
        // recovery supplies the full isolation plus drain evidence.
        assertThat(store.projectionIncidents(WS)).hasSize(1);
        assertThat(blocked.edgeView(WS, edgeId, TemporalQuerySpec.none())).isEmpty();
        assertThat(restarted.recover(
            edgeId, levelC,
            ProjectionRecoveryBarrier.Evidence.isolatedDrainedAndRebuilt("old writer stopped and drained")
        )).isTrue();
        assertThat(recovered.isReadable(WS, edgeId)).isTrue();
        assertThat(store.projectionIncidents(WS)).isEmpty();
        assertThat(blocked.edgeView(WS, edgeId, TemporalQuerySpec.none())).isPresent();
    }

    @Test
    void levelBDeleteWithoutAProjectionRowStillLeavesADurableIncident() {
        LeveledProjectionStore store = new LeveledProjectionStore(ProjectionCapabilityLevel.B);
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> NOW);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        EdgeProjector projector = new EdgeProjector(
            WS, assertions, store, outbox, new ProjectionRecoveryBarrier()
        );

        String edgeId = append(assertions, "a1", WS);
        assertions.markRetracted(WS, "a1", NOW, "source removed");
        outbox.enqueue(event(WS, edgeId, "delete-1", 1, true));

        assertThat(projector.projectPending("owner", 10, NOW).processed()).isEqualTo(1);

        // No projection row existed before the delete, so the parked marker is the only durable
        // record that this edge must not be served from a late remote write.
        RelationEdgeProjection marker = store.find(WS, edgeId).orElseThrow();
        assertThat(marker.projectionDirty()).isTrue();
        assertThat(marker.assertionIds()).isEmpty();
        assertThat(marker.attributes()).containsEntry(
            ProjectionIncident.REASON_ATTRIBUTE, ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL.name()
        );

        ProjectionRecoveryBarrier restored = new ProjectionRecoveryBarrier();
        new EdgeProjector(WS, assertions, store, outbox, restored);
        assertThat(restored.isReadable(WS, edgeId)).isFalse();
        assertThat(new DefaultTemporalGraphView(
            store, assertions, null, () -> NOW, new ProjectionRecoveryBarrier()
        ).edgeView(WS, edgeId, TemporalQuerySpec.none())).isEmpty();

        // A rebuild cannot clear a level-B incident; only an actual level-A tombstone can.
        assertThat(restored.attemptRecovery(
            WS, edgeId, ProjectionCapability.levelB("b", "test"),
            ProjectionRecoveryBarrier.Evidence.isolatedDrainedAndRebuilt("rebuilt")
        )).isFalse();
        assertThat(restored.isReadable(WS, edgeId)).isFalse();
    }

    @Test
    void levelCLeaseLossOnAnAbsentEdgeRecordsADurableIncident() {
        LeveledProjectionStore store = new LeveledProjectionStore(ProjectionCapabilityLevel.C);
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> NOW);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        EdgeProjector projector = new EdgeProjector(
            WS, assertions, store, new RejectingAckOutbox(outbox), new ProjectionRecoveryBarrier()
        );

        String edgeId = append(assertions, "a1", WS);
        assertions.markRetracted(WS, "a1", NOW, "source removed");
        outbox.enqueue(event(WS, edgeId, "delete-1", 1, true));

        EdgeProjector.ProjectionRunResult result = projector.projectPending("owner", 10, NOW);
        assertThat(result.processed()).isEqualTo(1);
        // The rejected acknowledgement is what turns the delete into a lost-lease incident.
        assertThat(outbox.lag(WS)).isEqualTo(1);

        RelationEdgeProjection marker = store.find(WS, edgeId).orElseThrow();
        assertThat(marker.projectionDirty()).isTrue();
        assertThat(marker.attributes()).containsEntry(
            ProjectionIncident.REASON_ATTRIBUTE, ProjectionIncident.Reason.LEASE_LOST.name()
        );
        assertThat(store.projectionIncidents(WS))
            .extracting(ProjectionIncident::reason)
            .containsExactly(ProjectionIncident.Reason.LEASE_LOST);

        ProjectionRecoveryBarrier restored = new ProjectionRecoveryBarrier();
        EdgeProjector restarted = new EdgeProjector(WS, assertions, store, outbox, restored);
        assertThat(restored.isReadable(WS, edgeId)).isFalse();
        assertThat(restored.attemptRecovery(
            WS, edgeId, ProjectionCapability.levelA("a", "upgraded"),
            ProjectionRecoveryBarrier.Evidence.rebuildVerified("rebuild only")
        )).isFalse();

        // Deleting the marker row is the explicit recovery write. It no longer clears the incident
        // by itself, so recovery must be approved and clear it afterwards.
        store.delete(WS, edgeId, marker.sourceWatermark() + 1, marker.projectionVersion() + 1, NOW);
        assertThat(store.projectionIncidents(WS)).hasSize(1);
        assertThat(restarted.recover(
            edgeId, ProjectionCapability.levelC("c", "test"),
            ProjectionRecoveryBarrier.Evidence.isolatedDrainedAndRebuilt("old writer drained, no edge left")
        )).isTrue();
        assertThat(store.projectionIncidents(WS)).isEmpty();
        assertThat(restored.isReadable(WS, edgeId)).isTrue();
    }

    @Test
    void dirtyProjectionRowIsBypassedEvenWithoutAnIncident() {
        LeveledProjectionStore store = new LeveledProjectionStore(ProjectionCapabilityLevel.A);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        EdgeProjector projector = new EdgeProjector(
            WS, assertions, store, new InMemoryRelationProjectionOutbox(() -> NOW),
            new ProjectionRecoveryBarrier()
        );

        String edgeId = append(assertions, "a1", WS);
        RelationEdgeProjection clean = projector.rebuild(edgeId, NOW).orElseThrow();
        store.save(dirty(clean, true));
        DefaultTemporalGraphView view = new DefaultTemporalGraphView(
            store, assertions, null, () -> NOW, new ProjectionRecoveryBarrier()
        );

        assertThat(view.edgeView(WS, edgeId, TemporalQuerySpec.none())).isEmpty();
        assertThat(view.degree(WS, SRC, Direction.OUT, TemporalQuerySpec.current())).isEqualTo(1);
        assertThat(view.neighbors(WS, SRC, Direction.OUT, null, TemporalQuerySpec.current(), 10, null).edges())
            .hasSize(1);

        // A graph store can hold a dirty payload without a separate incident record. Clearing the
        // incident models that state: the payload flag alone must still keep the edge unreadable.
        store.clearProjectionIncident(WS, edgeId, store.projectionIncidents(WS).get(0));
        assertThat(store.projectionIncidents(WS)).isEmpty();
        assertThat(view.edgeView(WS, edgeId, TemporalQuerySpec.none())).isEmpty();

        store.save(dirty(clean, false));
        assertThat(view.edgeView(WS, edgeId, TemporalQuerySpec.none())).isPresent();
    }

    @Test
    void anUnrelatedIncidentKeepsTrustedProjectionOnlyEdgesVisible() {
        LeveledProjectionStore store = new LeveledProjectionStore(ProjectionCapabilityLevel.A);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        EdgeProjector projector = new EdgeProjector(
            WS, assertions, store, new InMemoryRelationProjectionOutbox(() -> NOW),
            new ProjectionRecoveryBarrier()
        );

        String dirtyEdge = append(assertions, "a1", WS);
        RelationEdgeProjection dirtyProjection = projector.rebuild(dirtyEdge, NOW).orElseThrow();
        store.save(ProjectionIncident.dirtyCopy(
            dirtyProjection,
            ProjectionIncident.Reason.LEASE_LOST,
            dirtyProjection.sourceWatermark(),
            dirtyProjection.projectionVersion()
        ));

        // No assertion ever mentions this edge, so only a trusted projection can discover it.
        String projectionOnlyEdge = "edge-projection-only";
        store.save(projection(WS, projectionOnlyEdge, 2, 1, assertions));

        DefaultTemporalGraphView view = new DefaultTemporalGraphView(
            store, assertions, null, () -> NOW, new ProjectionRecoveryBarrier()
        );
        assertThat(view.edgeView(WS, projectionOnlyEdge, TemporalQuerySpec.none())).isPresent();
        assertThat(view.neighbors(WS, SRC, Direction.OUT, null, TemporalQuerySpec.none(), 10, null).edges())
            .extracting(edge -> edge.edgeId())
            .contains(dirtyEdge, projectionOnlyEdge);
    }

    @Test
    void outboxIsolatesWorkspacesAndRebuildIsIdempotent() {
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> NOW);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        LeveledProjectionStore store = new LeveledProjectionStore(ProjectionCapabilityLevel.A);
        EdgeProjector projector = new EdgeProjector(
            WS, assertions, store, outbox, new ProjectionRecoveryBarrier()
        );

        String edgeId = append(assertions, "a1", WS);
        String otherEdge = append(assertions, "other-1", OTHER_WS);
        outbox.enqueue(event(WS, edgeId, "e1", 1, false));
        outbox.enqueue(event(OTHER_WS, otherEdge, "e2", 1, false));

        assertThat(outbox.claim(WS, 10, "owner", NOW.plusSeconds(30)))
            .extracting(ProjectionEvent::eventId)
            .containsExactly("e1");
        assertThat(outbox.lag(WS)).isEqualTo(1);
        assertThat(outbox.lag(OTHER_WS)).isEqualTo(1);
        assertThat(outbox.claim(OTHER_WS, 10, "owner", NOW.plusSeconds(30)))
            .extracting(ProjectionEvent::eventId)
            .containsExactly("e2");

        RelationEdgeProjection first = projector.rebuild(edgeId, NOW).orElseThrow();
        store.save(first);
        RelationEdgeProjection second = projector.rebuild(edgeId, NOW).orElseThrow();
        assertThat(second.projectionVersion()).isGreaterThan(first.projectionVersion());
        assertThat(second.assertionIds()).isEqualTo(first.assertionIds());
        assertThat(second.validityWindows()).isEqualTo(first.validityWindows());
        assertThat(second.attributes()).isEqualTo(first.attributes());
        assertThat(second.status()).isEqualTo(first.status());

        outbox.enqueue(event(WS, edgeId, "replay", 1, false));
        projector.projectPending("owner", 10, NOW);
        assertThat(outbox.claim(WS, 10, "owner", NOW.plusSeconds(30))).isEmpty();
    }

    @Test
    void crashBetweenProjectionAndAcknowledgementIsRecoveredAfterLeaseExpiry() {
        LeveledProjectionStore store = new LeveledProjectionStore(ProjectionCapabilityLevel.A);
        AtomicReference<Instant> clock = new AtomicReference<>(NOW);
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(clock::get);
        InMemoryAssertionStore assertions = new InMemoryAssertionStore();
        ProjectionRecoveryBarrier barrier = new ProjectionRecoveryBarrier();

        String edgeId = append(assertions, "a1", WS);
        outbox.enqueue(event(WS, edgeId, "e1", 1, false));
        EdgeProjector crashing = new EdgeProjector(
            WS, assertions, store, new RejectingAckOutbox(outbox), barrier
        );
        assertThat(crashing.projectPending("crashed-owner", 10, NOW).processed()).isEqualTo(1);
        assertThat(store.find(WS, edgeId)).isPresent();
        assertThat(barrier.requiresAssertionFallback(WS)).isFalse();
        assertThat(outbox.lag(WS)).isEqualTo(1);

        clock.set(NOW.plusSeconds(61));
        EdgeProjector restarted = new EdgeProjector(WS, assertions, store, outbox, barrier);
        EdgeProjector.ProjectionRunResult resumed = restarted.projectPending("new-owner", 10, clock.get());
        assertThat(resumed.claimed()).isEqualTo(1);
        assertThat(outbox.lag(WS)).isZero();
        assertThat(store.find(WS, edgeId)).isPresent();
    }

    private static String append(InMemoryAssertionStore assertions, String id, String workspaceId) {
        RelationAssertion assertion = RelationAssertion.builder()
            .assertionId(id)
            .factId("fact-" + id)
            .idempotencyKey("idem-" + workspaceId + "-" + id)
            .workspaceId(workspaceId)
            .ontologyVersion("ont-v1")
            .contractHash("contract-1")
            .relationType(EDGE_RELATION)
            .directionality(Directionality.DIRECTED)
            .addParticipant(new AssertionParticipant(AssertionParticipant.SUBJECT, SRC, 0, "Entity"))
            .addParticipant(new AssertionParticipant(AssertionParticipant.OBJECT, TGT, 0, "Entity"))
            .validFrom(Instant.parse("2024-01-01T00:00:00Z"))
            .validTo(null)
            .timeKind(TimeKind.STATE)
            .timePrecision(TimePrecision.DAY)
            .timeUnknown(false)
            .recordedAt(RECORDED)
            .confidence(0.9d)
            .description("assertion " + id)
            .attributes(Map.of("key", id))
            .evidence(List.of(new AssertionEvidence("chunk-" + id, "doc-" + id, "quote", 0, 5, 0.9d, "file-" + id)))
            .build();
        assertions.append(assertion);
        return FactIdentity.edgeId(workspaceId, EDGE_RELATION, Directionality.DIRECTED, SRC, TGT);
    }

    /** A payload that is visibly different from a rebuild, so "repaired" cannot be a tautology. */
    private static RelationEdgeProjection stale(RelationEdgeProjection source) {
        return new RelationEdgeProjection(
            source.edgeId(), source.workspaceId(), source.relationType(), source.directionality(),
            source.srcId(), source.tgtId(), source.validityWindows(), source.validFrom(),
            source.validTo(), source.primaryTimeKind(), source.timeKinds(), source.timePrecision(),
            source.timeUnknown(), source.status(), List.of("stale-assertion"),
            source.ontologyVersion(), source.contractHash(), source.confidence(),
            Map.of("stale", true), source.attributeConflicts(), "stale projection",
            source.keywords(), source.weight(), source.sourceChunkIds(), source.filePaths(),
            source.projectionVersion(), source.updatedAt(), source.sourceWatermark(),
            source.tombstone(), source.projectionDirty(), source.documentScoped(),
            source.documentIds()
        );
    }

    private static RelationEdgeProjection dirty(RelationEdgeProjection source, boolean projectionDirty) {
        return new RelationEdgeProjection(
            source.edgeId(),
            source.workspaceId(),
            source.relationType(),
            source.directionality(),
            source.srcId(),
            source.tgtId(),
            source.validityWindows(),
            source.validFrom(),
            source.validTo(),
            source.primaryTimeKind(),
            source.timeKinds(),
            source.timePrecision(),
            source.timeUnknown(),
            source.status(),
            source.assertionIds(),
            source.ontologyVersion(),
            source.contractHash(),
            source.confidence(),
            source.attributes(),
            source.attributeConflicts(),
            source.description(),
            source.keywords(),
            source.weight(),
            source.sourceChunkIds(),
            source.filePaths(),
            source.projectionVersion(),
            source.updatedAt(),
            source.sourceWatermark(),
            source.tombstone(),
            projectionDirty,
            source.documentScoped(),
            source.documentIds()
        );
    }

    private static ProjectionEvent event(
        String workspaceId,
        String edgeId,
        String eventId,
        long payloadVersion,
        boolean tombstone
    ) {
        return new ProjectionEvent(
            workspaceId,
            eventId,
            edgeId,
            "assertion-" + eventId,
            "fact-" + eventId,
            tombstone ? ProjectionEvent.DELETE : ProjectionEvent.UPSERT,
            "key-" + eventId,
            payloadVersion,
            payloadVersion,
            0,
            null,
            0L,
            0L,
            null,
            tombstone
        );
    }

    private static RelationEdgeProjection projection(
        String workspaceId,
        String edgeId,
        long sourceWatermark,
        long projectionVersion,
        InMemoryAssertionStore assertions
    ) {
        RelationAssertion assertion = assertions.find(workspaceId, "a1")
            .orElseGet(() -> assertions.find(workspaceId, "other-1").orElseThrow());
        return new RelationEdgeProjection(
            edgeId,
            workspaceId,
            EDGE_RELATION,
            Directionality.DIRECTED,
            SRC,
            TGT,
            List.of(new TimeInterval(Instant.parse("2024-01-01T00:00:00Z"), null, TimePrecision.DAY)),
            Instant.parse("2024-01-01T00:00:00Z"),
            null,
            TimeKind.STATE,
            Set.of(TimeKind.STATE),
            TimePrecision.DAY,
            false,
            io.github.lightrag.temporal.EdgeStatus.ACTIVE,
            List.of(assertion.assertionId()),
            "ont-v1",
            "contract-1",
            0.9d,
            Map.of(),
            List.of(),
            "projection",
            "",
            1.0d,
            List.of(),
            List.of(),
            projectionVersion,
            NOW,
            sourceWatermark,
            false,
            false,
            false,
            List.of()
        );
    }

    /** Test double that models the A/B/C write matrix, including B's missing tombstone. */
    private static class LeveledProjectionStore implements RelationProjectionStore {

        private final ProjectionCapability capability;
        private final boolean conditional;
        private final boolean tombstone;
        private final Map<String, RelationEdgeProjection> live = new HashMap<>();
        private final Map<String, long[]> keys = new HashMap<>();
        private final Map<String, ProjectionIncident> incidents = new HashMap<>();
        private final Map<String, Long> quarantineRevisions = new HashMap<>();

        private LeveledProjectionStore(ProjectionCapabilityLevel level) {
            this.capability = switch (level) {
                case A -> ProjectionCapability.levelA("test-a", "conditional + tombstone");
                case B -> ProjectionCapability.levelB("test-b", "conditional, no tombstone");
                case C -> ProjectionCapability.levelC("test-c", "best effort, single writer");
            };
            this.conditional = level != ProjectionCapabilityLevel.C;
            this.tombstone = level == ProjectionCapabilityLevel.A;
        }

        @Override
        public synchronized void save(RelationEdgeProjection projection) {
            live.put(key(projection.workspaceId(), projection.edgeId()), projection);
            keys.put(
                key(projection.workspaceId(), projection.edgeId()),
                new long[]{projection.sourceWatermark(), projection.projectionVersion()}
            );
            // Incidents live beside the payload: a save may add one but never clears one.
            if (projection.projectionDirty()) {
                bumpQuarantineRevision(projection.workspaceId());
                incidents.merge(
                    key(projection.workspaceId(), projection.edgeId()),
                    ProjectionIncident.from(projection),
                    ProjectionIncident::stricter
                );
            }
        }

        @Override
        public synchronized ProjectionWriteResult saveIfNewer(RelationEdgeProjection projection) {
            long[] stored = keys.get(key(projection.workspaceId(), projection.edgeId()));
            long currentVersion = stored == null ? 0L : stored[1];
            if (conditional && stored != null
                && !isNewer(projection.sourceWatermark(), projection.projectionVersion(), stored)) {
                return new ProjectionWriteResult(false, currentVersion);
            }
            ProjectionIncident incident = incidents.get(key(projection.workspaceId(), projection.edgeId()));
            RelationEdgeProjection value = incident != null && !projection.projectionDirty()
                ? ProjectionIncident.dirtyCopy(
                    projection,
                    incident.reason(),
                    projection.sourceWatermark(),
                    projection.projectionVersion()
                )
                : projection;
            save(value);
            return new ProjectionWriteResult(true, value.projectionVersion());
        }

        @Override
        public synchronized void delete(String workspaceId, String edgeId, long projectionVersion, Instant at) {
            delete(workspaceId, edgeId, 0L, projectionVersion, at);
        }

        @Override
        public synchronized void delete(
            String workspaceId,
            String edgeId,
            long sourceWatermark,
            long projectionVersion,
            Instant at
        ) {
            String key = key(workspaceId, edgeId);
            long[] stored = keys.get(key);
            if (conditional && stored != null && !isNewer(sourceWatermark, projectionVersion, stored)) {
                return;
            }
            live.remove(key);
            if (tombstone) {
                keys.put(key, new long[]{sourceWatermark, projectionVersion});
            } else {
                keys.remove(key);
            }
        }

        @Override
        public synchronized Optional<RelationEdgeProjection> find(String workspaceId, String edgeId) {
            return Optional.ofNullable(live.get(key(workspaceId, edgeId)));
        }

        @Override
        public synchronized List<RelationEdgeProjection> findAll(String workspaceId) {
            List<RelationEdgeProjection> result = new ArrayList<>();
            for (Map.Entry<String, RelationEdgeProjection> entry : live.entrySet()) {
                if (entry.getValue().workspaceId().equals(workspaceId)) {
                    result.add(entry.getValue());
                }
            }
            return List.copyOf(result);
        }

        @Override
        public synchronized Map<String, Long> versions(String workspaceId) {
            Map<String, Long> result = new LinkedHashMap<>();
            keys.forEach((key, stored) -> {
                String[] parts = key.split("\u0000", 2);
                if (parts[0].equals(workspaceId)) {
                    result.put(parts[1], stored[1]);
                }
            });
            return Map.copyOf(result);
        }

        @Override
        public synchronized boolean recordProjectionIncident(
            String workspaceId,
            String edgeId,
            ProjectionIncident.Reason reason,
            long sourceWatermark,
            long projectionVersion,
            Instant at
        ) {
            return RelationProjectionStore.super.recordProjectionIncident(
                workspaceId, edgeId, reason, sourceWatermark, projectionVersion, at);
        }

        @Override
        public synchronized List<ProjectionIncident> projectionIncidents(String workspaceId) {            List<ProjectionIncident> result = new ArrayList<>();
            for (ProjectionIncident incident : incidents.values()) {
                if (incident.workspaceId().equals(workspaceId)) {
                    result.add(incident);
                }
            }
            return List.copyOf(result);
        }

        @Override
        public synchronized boolean hasProjectionIncident(String workspaceId, String edgeId) {
            return incidents.containsKey(key(workspaceId, edgeId));
        }

        @Override
        public synchronized boolean clearProjectionIncident(
            String workspaceId,
            String edgeId,
            ProjectionIncident expected
        ) {
            String key = key(workspaceId, edgeId);
            if (!ProjectionIncident.matches(incidents.get(key), expected)) {
                return false;
            }
            incidents.remove(key);
            bumpQuarantineRevision(workspaceId);
            return true;
        }

        @Override
        public synchronized long quarantineRevision(String workspaceId) {
            return quarantineRevisions.getOrDefault(workspaceId, 0L);
        }

        protected synchronized void bumpQuarantineRevision(String workspaceId) {
            quarantineRevisions.merge(workspaceId, 1L, Long::sum);
        }

        @Override
        public ProjectionCapability capability() {
            return capability;
        }

        private static boolean isNewer(long watermark, long version, long[] stored) {
            return watermark > stored[0] || (watermark == stored[0] && version > stored[1]);
        }

        /**
         * Registry model for stores that give every observation its own identity: the recorded
         * time advances past any stored observation so a clear validated against the previous
         * identity fails.
         */
        protected synchronized void recordObservation(
            String workspaceId,
            String edgeId,
            ProjectionIncident.Reason reason,
            long sourceWatermark,
            long projectionVersion,
            Instant at
        ) {
            String key = key(workspaceId, edgeId);
            long[] stored = keys.get(key);
            ProjectionIncident existing = incidents.get(key);
            Instant recordedAt = at;
            if (existing != null && !recordedAt.isAfter(existing.recordedAt())) {
                recordedAt = existing.recordedAt().plusMillis(1);
            }
            bumpQuarantineRevision(workspaceId);
            incidents.merge(key, new ProjectionIncident(
                workspaceId,
                edgeId,
                reason,
                Math.max(sourceWatermark, stored == null ? 0L : stored[0]),
                Math.max(projectionVersion, stored == null ? 0L : stored[1]),
                recordedAt
            ), ProjectionIncident::stricter);
        }

        private static String key(String workspaceId, String edgeId) {
            return workspaceId + '\u0000' + edgeId;
        }
    }

    /**
     * Level-C store whose remote write throws, modelling a client timeout: the caller cannot tell
     * whether the request was applied, so the edge has to stay quarantined.
     */
    private static final class ThrowingSaveStore extends LeveledProjectionStore {

        private boolean failing = true;
        private int writeAttempts;

        private ThrowingSaveStore() {
            super(ProjectionCapabilityLevel.C);
        }

        @Override
        public synchronized ProjectionWriteResult saveIfNewer(RelationEdgeProjection projection) {
            if (failing) {
                throw new IllegalStateException("remote write timed out");
            }
            writeAttempts++;
            return super.saveIfNewer(projection);
        }

        private void stopFailing() {
            failing = false;
        }

        private int writeAttempts() {
            return writeAttempts;
        }
    }

    /**
     * Models a producer that observes the same incident while a recovery is clearing it. The
     * observation bumps the barrier generation and re-persists an identical identity, which the
     * recovery's conditional clear cannot distinguish from the record it validated.
     */
    private static final class RacingClearStore extends LeveledProjectionStore {

        private ProjectionRecoveryBarrier barrier;
        private final AtomicBoolean armed = new AtomicBoolean();

        private RacingClearStore(ProjectionCapabilityLevel level) {
            super(level);
        }

        private void raceNextClear(ProjectionRecoveryBarrier barrier) {
            this.barrier = barrier;
            armed.set(true);
        }

        @Override
        public synchronized boolean clearProjectionIncident(
            String workspaceId,
            String edgeId,
            ProjectionIncident expected
        ) {
            if (armed.compareAndSet(true, false)) {
                barrier.markLeaseLost(workspaceId, edgeId, "concurrent lease loss");
                recordProjectionIncident(
                    workspaceId,
                    edgeId,
                    ProjectionIncident.Reason.LEASE_LOST,
                    expected.sourceWatermark(),
                    expected.projectionVersion(),
                    NOW
                );
            }
            return super.clearProjectionIncident(workspaceId, edgeId, expected);
        }
    }

    /**
     * Models the durable registries that give every observation its own identity: a re-observation
     * advances the recorded time, so a clear validated against the previous identity must fail even
     * though the reason and fence are unchanged.
     */
    private static final class BumpingRacingClearStore extends LeveledProjectionStore {

        private final AtomicBoolean armed = new AtomicBoolean();

        private BumpingRacingClearStore(ProjectionCapabilityLevel level) {
            super(level);
        }

        private void raceNextClear() {
            armed.set(true);
        }

        @Override
        public synchronized boolean recordProjectionIncident(
            String workspaceId,
            String edgeId,
            ProjectionIncident.Reason reason,
            long sourceWatermark,
            long projectionVersion,
            Instant at
        ) {
            recordObservation(workspaceId, edgeId, reason, sourceWatermark, projectionVersion, at);
            return true;
        }

        @Override
        public synchronized boolean clearProjectionIncident(
            String workspaceId,
            String edgeId,
            ProjectionIncident expected
        ) {
            if (armed.compareAndSet(true, false)) {
                recordProjectionIncident(
                    workspaceId,
                    edgeId,
                    ProjectionIncident.Reason.LEASE_LOST,
                    expected.sourceWatermark(),
                    expected.projectionVersion(),
                    NOW
                );
            }
            return super.clearProjectionIncident(workspaceId, edgeId, expected);
        }
    }

    /**
     * Models a registry outage that rejects the first protection write. The projection payload is
     * already stored, so only the durable incident is missing until the write is retried.
     */
    private static final class FailingIncidentStore extends LeveledProjectionStore {

        private int failures;

        private FailingIncidentStore(ProjectionCapabilityLevel level) {
            super(level);
        }

        private synchronized void failIncidentWrites(int times) {
            failures = times;
        }

        @Override
        public synchronized boolean recordProjectionIncident(
            String workspaceId,
            String edgeId,
            ProjectionIncident.Reason reason,
            long sourceWatermark,
            long projectionVersion,
            Instant at
        ) {
            if (failures > 0) {
                failures--;
                throw new IllegalStateException("projection registry unavailable");
            }
            return super.recordProjectionIncident(
                workspaceId, edgeId, reason, sourceWatermark, projectionVersion, at);
        }
    }

    /** Models a registry that answers "not applied" instead of throwing. */
    private static final class RejectingIncidentStore extends LeveledProjectionStore {

        private int rejections;

        private RejectingIncidentStore(ProjectionCapabilityLevel level) {
            super(level);
        }

        private synchronized void rejectIncidentWrites(int times) {
            rejections = times;
        }

        @Override
        public synchronized boolean recordProjectionIncident(
            String workspaceId,
            String edgeId,
            ProjectionIncident.Reason reason,
            long sourceWatermark,
            long projectionVersion,
            Instant at
        ) {
            if (rejections > 0) {
                rejections--;
                return false;
            }
            return super.recordProjectionIncident(
                workspaceId, edgeId, reason, sourceWatermark, projectionVersion, at);
        }
    }

    /**
     * Models another process recording an observation immediately after the recovery cleared the
     * previous record. The local pending-observation gate cannot see it, so only the post-clear
     * durable re-read can keep the edge closed.
     */
    private static final class PostClearObservationStore extends LeveledProjectionStore {

        private final AtomicBoolean armed = new AtomicBoolean();

        private PostClearObservationStore(ProjectionCapabilityLevel level) {
            super(level);
        }

        private void raceAfterClear() {
            armed.set(true);
        }

        @Override
        public synchronized boolean recordProjectionIncident(
            String workspaceId,
            String edgeId,
            ProjectionIncident.Reason reason,
            long sourceWatermark,
            long projectionVersion,
            Instant at
        ) {
            recordObservation(workspaceId, edgeId, reason, sourceWatermark, projectionVersion, at);
            return true;
        }

        @Override
        public synchronized boolean clearProjectionIncident(
            String workspaceId,
            String edgeId,
            ProjectionIncident expected
        ) {
            boolean cleared = super.clearProjectionIncident(workspaceId, edgeId, expected);
            if (cleared && armed.compareAndSet(true, false)) {
                recordObservation(
                    workspaceId,
                    edgeId,
                    ProjectionIncident.Reason.LEASE_LOST,
                    expected.sourceWatermark(),
                    expected.projectionVersion(),
                    NOW.plusSeconds(1)
                );
            }
            return cleared;
        }
    }

    /**
     * A store whose next conditional write is delayed in front of the backend. The delay happens
     * after the projector's lease and freshness checks, so only the store's own fence can reject
     * the delayed write.
     */
    private static final class PausingStore extends LeveledProjectionStore {

        private CountDownLatch paused = new CountDownLatch(0);
        private CountDownLatch resume = new CountDownLatch(0);
        private final AtomicBoolean armed = new AtomicBoolean();

        private PausingStore(ProjectionCapabilityLevel level) {
            super(level);
        }

        private void pauseNextWrite() {
            paused = new CountDownLatch(1);
            resume = new CountDownLatch(1);
            armed.set(true);
        }

        private boolean awaitWritePaused() throws InterruptedException {
            return paused.await(10, TimeUnit.SECONDS);
        }

        private void resumeWrite() {
            resume.countDown();
        }

        @Override
        public ProjectionWriteResult saveIfNewer(RelationEdgeProjection projection) {
            if (armed.compareAndSet(true, false)) {
                paused.countDown();
                try {
                    if (!resume.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("test did not resume the paused write");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while paused", interrupted);
                }
            }
            return super.saveIfNewer(projection);
        }
    }

    private static final class RejectingAckOutbox implements RelationProjectionOutbox {

        private final RelationProjectionOutbox delegate;

        private RejectingAckOutbox(RelationProjectionOutbox delegate) {
            this.delegate = delegate;
        }

        @Override
        public void enqueue(ProjectionEvent event) {
            delegate.enqueue(event);
        }

        @Override
        public long quarantineRevision(String workspaceId) {
            return delegate.quarantineRevision(workspaceId);
        }

        @Override
        public List<ProjectionEvent> claim(String workspaceId, int batchSize, String leaseOwner, Instant leaseUntil) {
            return delegate.claim(workspaceId, batchSize, leaseOwner, leaseUntil);
        }

        @Override
        public boolean isLeaseValid(String workspaceId, String eventId, String leaseOwner, long leaseGeneration) {
            return delegate.isLeaseValid(workspaceId, eventId, leaseOwner, leaseGeneration);
        }

        @Override
        public boolean markProcessed(
            String workspaceId,
            String eventId,
            String leaseOwner,
            long leaseGeneration,
            Instant at
        ) {
            return false;
        }

        @Override
        public boolean markFailed(
            String workspaceId,
            String eventId,
            String leaseOwner,
            long leaseGeneration,
            String error,
            Instant nextAttemptAt
        ) {
            return delegate.markFailed(workspaceId, eventId, leaseOwner, leaseGeneration, error, nextAttemptAt);
        }

        @Override
        public boolean releaseLease(String workspaceId, String eventId, String leaseOwner, long leaseGeneration) {
            return delegate.releaseLease(workspaceId, eventId, leaseOwner, leaseGeneration);
        }

        @Override
        public <T> Optional<T> withLease(
            String workspaceId,
            String eventId,
            String leaseOwner,
            long leaseGeneration,
            Supplier<T> action
        ) {
            return delegate.withLease(workspaceId, eventId, leaseOwner, leaseGeneration, action);
        }

    @Override
    public boolean markProjectionUncertain(String workspaceId, String eventId) {
        return delegate.markProjectionUncertain(workspaceId, eventId);
    }

    @Override
    public java.util.Set<String> unsettledProjectionEdges(String workspaceId) {
        return delegate.unsettledProjectionEdges(workspaceId);
    }

    @Override
    public boolean clearProjectionUncertain(String workspaceId, String edgeId) {
        return delegate.clearProjectionUncertain(workspaceId, edgeId);
    }

        @Override
        public long lag(String workspaceId) {
            return delegate.lag(workspaceId);
        }

        @Override
        public List<ProjectionEvent> list(String workspaceId) {
            return delegate.list(workspaceId);
        }
    }

    /**
     * Reclaims the current event for a new owner just before the old owner enters the critical
     * section, so the entry check sees an already-lost lease.
     */
    private static final class StealingOnEnterOutbox implements RelationProjectionOutbox {

        private final InMemoryRelationProjectionOutbox delegate;
        private final AtomicReference<Instant> clock;
        private final AtomicBoolean steal = new AtomicBoolean();

        private StealingOnEnterOutbox(InMemoryRelationProjectionOutbox delegate, AtomicReference<Instant> clock) {
            this.delegate = delegate;
            this.clock = clock;
        }

        private void stealOnNextEnter() {
            steal.set(true);
        }

        @Override
        public void enqueue(ProjectionEvent event) {
            delegate.enqueue(event);
        }

        @Override
        public long quarantineRevision(String workspaceId) {
            return delegate.quarantineRevision(workspaceId);
        }

        @Override
        public List<ProjectionEvent> claim(String workspaceId, int batchSize, String leaseOwner, Instant leaseUntil) {
            return delegate.claim(workspaceId, batchSize, leaseOwner, leaseUntil);
        }

        @Override
        public boolean isLeaseValid(String workspaceId, String eventId, String leaseOwner, long leaseGeneration) {
            return delegate.isLeaseValid(workspaceId, eventId, leaseOwner, leaseGeneration);
        }

        @Override
        public <T> Optional<T> withLease(
            String workspaceId,
            String eventId,
            String leaseOwner,
            long leaseGeneration,
            Supplier<T> action
        ) {
            if (steal.compareAndSet(true, false) && "old-owner".equals(leaseOwner)) {
                clock.set(NOW.plusSeconds(61));
                delegate.claim(workspaceId, 10, "new-owner", clock.get().plusSeconds(30));
            }
            return delegate.withLease(workspaceId, eventId, leaseOwner, leaseGeneration, action);
        }

        @Override
        public boolean markProcessed(
            String workspaceId,
            String eventId,
            String leaseOwner,
            long leaseGeneration,
            Instant at
        ) {
            return delegate.markProcessed(workspaceId, eventId, leaseOwner, leaseGeneration, at);
        }

        @Override
        public boolean markFailed(
            String workspaceId,
            String eventId,
            String leaseOwner,
            long leaseGeneration,
            String error,
            Instant nextAttemptAt
        ) {
            return delegate.markFailed(workspaceId, eventId, leaseOwner, leaseGeneration, error, nextAttemptAt);
        }

        @Override
        public boolean releaseLease(String workspaceId, String eventId, String leaseOwner, long leaseGeneration) {
            return delegate.releaseLease(workspaceId, eventId, leaseOwner, leaseGeneration);
        }

    @Override
    public boolean markProjectionUncertain(String workspaceId, String eventId) {
        return delegate.markProjectionUncertain(workspaceId, eventId);
    }

    @Override
    public java.util.Set<String> unsettledProjectionEdges(String workspaceId) {
        return delegate.unsettledProjectionEdges(workspaceId);
    }

    @Override
    public boolean clearProjectionUncertain(String workspaceId, String edgeId) {
        return delegate.clearProjectionUncertain(workspaceId, edgeId);
    }

        @Override
        public long lag(String workspaceId) {
            return delegate.lag(workspaceId);
        }

        @Override
        public List<ProjectionEvent> list(String workspaceId) {
            return delegate.list(workspaceId);
        }
    }

    /**
     * Pauses the first lease-guarded mutation of {@code old-owner} after the lease was validated
     * but before the mutation runs, and runs that mutation outside the delegate monitor. The
     * in-memory backend validates and mutates in one critical section, so this wrapper models a
     * backend whose lease check and write are separate round trips: the delayed write is allowed
     * to reach the store and only the store-level fence or the durable incident may stop it.
     */
    private static final class PausingLeaseOutbox implements RelationProjectionOutbox {

        private final InMemoryRelationProjectionOutbox delegate;
        private final CountDownLatch paused = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);
        private final AtomicBoolean pausedOnce = new AtomicBoolean();
        private final boolean pauseAtEntry;

        private PausingLeaseOutbox(Supplier<Instant> clock) {
            this(clock, true);
        }

        private PausingLeaseOutbox(Supplier<Instant> clock, boolean pauseAtEntry) {
            this.delegate = new InMemoryRelationProjectionOutbox(clock);
            this.pauseAtEntry = pauseAtEntry;
        }

        private boolean awaitPaused() throws InterruptedException {
            return paused.await(10, TimeUnit.SECONDS);
        }

        private void resumeOld() {
            resume.countDown();
        }

        @Override
        public void enqueue(ProjectionEvent event) {
            delegate.enqueue(event);
        }

        @Override
        public long quarantineRevision(String workspaceId) {
            return delegate.quarantineRevision(workspaceId);
        }

        @Override
        public List<ProjectionEvent> claim(String workspaceId, int batchSize, String leaseOwner, Instant leaseUntil) {
            return delegate.claim(workspaceId, batchSize, leaseOwner, leaseUntil);
        }

        @Override
        public boolean isLeaseValid(String workspaceId, String eventId, String leaseOwner, long leaseGeneration) {
            return delegate.isLeaseValid(workspaceId, eventId, leaseOwner, leaseGeneration);
        }

        @Override
        public boolean markProcessed(
            String workspaceId,
            String eventId,
            String leaseOwner,
            long leaseGeneration,
            Instant at
        ) {
            return delegate.markProcessed(workspaceId, eventId, leaseOwner, leaseGeneration, at);
        }

        @Override
        public boolean markFailed(
            String workspaceId,
            String eventId,
            String leaseOwner,
            long leaseGeneration,
            String error,
            Instant nextAttemptAt
        ) {
            return delegate.markFailed(workspaceId, eventId, leaseOwner, leaseGeneration, error, nextAttemptAt);
        }

        @Override
        public boolean releaseLease(String workspaceId, String eventId, String leaseOwner, long leaseGeneration) {
            return delegate.releaseLease(workspaceId, eventId, leaseOwner, leaseGeneration);
        }

        @Override
        public <T> Optional<T> withLease(
            String workspaceId,
            String eventId,
            String leaseOwner,
            long leaseGeneration,
            Supplier<T> action
        ) {
            // Validate first, exactly like the backend would, then release the delegate monitor
            // before pausing. The action still runs after a takeover, which is the stale write the
            // stores must contain.
            if (!delegate.isLeaseValid(workspaceId, eventId, leaseOwner, leaseGeneration)) {
                return Optional.empty();
            }
            if (pauseAtEntry && "old-owner".equals(leaseOwner) && pausedOnce.compareAndSet(false, true)) {
                paused.countDown();
                try {
                    if (!resume.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("test did not resume the paused consumer");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while paused", interrupted);
                }
            }
            return Optional.ofNullable(action.get());
        }

    @Override
    public boolean markProjectionUncertain(String workspaceId, String eventId) {
        return delegate.markProjectionUncertain(workspaceId, eventId);
    }

    @Override
    public java.util.Set<String> unsettledProjectionEdges(String workspaceId) {
        return delegate.unsettledProjectionEdges(workspaceId);
    }

    @Override
    public boolean clearProjectionUncertain(String workspaceId, String edgeId) {
        return delegate.clearProjectionUncertain(workspaceId, edgeId);
    }

        @Override
        public long lag(String workspaceId) {
            return delegate.lag(workspaceId);
        }

        @Override
        public List<ProjectionEvent> list(String workspaceId) {
            return delegate.list(workspaceId);
        }

        @Override
        public void replaceAll(String workspaceId, List<ProjectionEvent> events) {
            delegate.replaceAll(workspaceId, events);
        }
    }
}
