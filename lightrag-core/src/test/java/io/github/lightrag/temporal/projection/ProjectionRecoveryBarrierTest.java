package io.github.lightrag.temporal.projection;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ProjectionRecoveryBarrierTest {

    private static final String WS = "workspace-a";
    private static final String EDGE = "edge-1";

    @Test
    void clearIfQuiescentKeepsAnIncidentRegisteredDuringRecovery() {
        var barrier = new ProjectionRecoveryBarrier();
        barrier.markDeleteUnsafe(WS, EDGE, "level-B delete");
        long generation = barrier.generation(WS, EDGE);

        // A lease loss lands after recovery validated the delete incident. Its durable write may
        // still be in flight, so clearing the barrier here would expose the edge as readable.
        barrier.markLeaseLost(WS, EDGE, "lease lost during recovery");

        assertThat(barrier.clearIfQuiescent(WS, EDGE, generation)).isFalse();
        assertThat(barrier.incident(WS, EDGE)).isPresent();
    }

    @Test
    void clearIfQuiescentRemovesTheBarrierWhenNothingChanged() {
        var barrier = new ProjectionRecoveryBarrier();
        barrier.markLeaseLost(WS, EDGE, "lease lost");
        long generation = barrier.generation(WS, EDGE);

        assertThat(barrier.clearIfQuiescent(WS, EDGE, generation)).isTrue();
        assertThat(barrier.incident(WS, EDGE)).isEmpty();
    }

    @Test
    void clearIfQuiescentKeepsTheBarrierWhileAProtectionWriteIsOutstanding() {
        var barrier = new ProjectionRecoveryBarrier();
        barrier.markLeaseLost(WS, EDGE, "lease lost");
        long generation = barrier.generation(WS, EDGE);
        barrier.retainProtection(new ProjectionRecoveryBarrier.PendingProtection(
            WS,
            EDGE,
            io.github.lightrag.temporal.ProjectionIncident.Reason.LEASE_LOST,
            1L,
            1L,
            java.time.Instant.parse("2026-10-24T00:00:00Z")
        ));

        // The obligation's durable write has not landed yet. Removing the barrier here would make
        // the edge readable and lose the obligation if the process dies before the retry.
        assertThat(barrier.clearIfQuiescent(WS, EDGE, generation)).isFalse();
        assertThat(barrier.incident(WS, EDGE)).isPresent();
    }

    @Test
    void clearObligationIfQuiescentKeepsTheBarrierWhenTheDurableClearFails() {
        var barrier = new ProjectionRecoveryBarrier();
        barrier.markLeaseLost(WS, EDGE, "lease lost");
        long generation = barrier.generation(WS, EDGE);

        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        boolean cleared = barrier.clearObligationIfQuiescent(WS, EDGE, generation, () -> {
            attempts.incrementAndGet();
            return false;
        });

        // The marker is still durable, so the edge must stay blocked instead of becoming readable
        // without any durable quarantine source.
        assertThat(cleared).isFalse();
        assertThat(attempts).hasValue(1);
        assertThat(barrier.incident(WS, EDGE)).isPresent();
    }

    @Test
    void clearObligationIfQuiescentSkipsTheDurableClearWhileAnObservationIsPending() {
        var barrier = new ProjectionRecoveryBarrier();
        barrier.markLeaseLost(WS, EDGE, "lease lost");
        long generation = barrier.generation(WS, EDGE);
        barrier.beginObservation(WS, EDGE);

        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        boolean cleared = barrier.clearObligationIfQuiescent(WS, EDGE, generation, () -> {
            attempts.incrementAndGet();
            return true;
        });

        // A writer registered an obligation write; clearing the marker now would erase the only
        // durable trace of a projection whose remote write may still land.
        assertThat(cleared).isFalse();
        assertThat(attempts).hasValue(0);
        assertThat(barrier.incident(WS, EDGE)).isPresent();
        barrier.endObservation(WS, EDGE);
    }

    @Test
    void clearObligationIfQuiescentKeepsTheBarrierUntilTheClearReturns() {
        var barrier = new ProjectionRecoveryBarrier();
        barrier.markLeaseLost(WS, EDGE, "lease lost");
        long generation = barrier.generation(WS, EDGE);

        boolean cleared = barrier.clearObligationIfQuiescent(WS, EDGE, generation, () -> {
            // The clear runs under the barrier monitor: a reader must not see the edge as trusted
            // while the marker is still being removed.
            assertThat(barrier.incident(WS, EDGE)).isPresent();
            return true;
        });

        assertThat(cleared).isTrue();
        assertThat(barrier.incident(WS, EDGE)).isEmpty();
    }

    @Test
    void restoringADurableIncidentDoesNotInvalidateRecovery() {
        var barrier = new ProjectionRecoveryBarrier();
        barrier.markLeaseLost(WS, EDGE, "lease lost");
        long generation = barrier.generation(WS, EDGE);

        // Recovery itself re-imports the durable record before validating it; that must not look
        // like a concurrent observation.
        barrier.restore(new ProjectionRecoveryBarrier.Incident(
            WS,
            EDGE,
            io.github.lightrag.temporal.ProjectionCapabilityLevel.C,
            ProjectionRecoveryBarrier.Reason.LEASE_LOST,
            "restored"
        ));

        assertThat(barrier.clearIfQuiescent(WS, EDGE, generation)).isTrue();
    }
}
