package io.github.lightrag.temporal.projection;

import io.github.lightrag.temporal.ProjectionCapability;
import io.github.lightrag.temporal.ProjectionEvent;
import io.github.lightrag.temporal.ProjectionIncident;
import io.github.lightrag.temporal.RelationProjectionStore;
import io.github.lightrag.temporal.StoreBackedTemporalStateStore;
import io.github.lightrag.temporal.assertion.InMemoryRelationAssertionStore;
import io.github.lightrag.temporal.document.InMemoryDocumentValidityStore;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

class StoreBackedTemporalStateStoreObligationTest {

    private static final String WS = "ws-obligation";
    private static final Instant NOW = Instant.parse("2026-10-24T00:00:00Z");

    @Test
    void captureMaterializesAnOutboxOnlyObligationAsADurableIncident() {
        var projections = singleWriterStore();
        // "edge-obligated" already reached (4,2) before the obligation was recorded; "edge-absent"
        // has no projection row at all, so only the marker carries its fence.
        projections.delete(WS, "edge-obligated", 4L, 2L, NOW);
        var outbox = new InMemoryRelationProjectionOutbox(() -> NOW);
        enqueueObligation(outbox, "edge-obligated", "ev-1");
        enqueueObligation(outbox, "edge-absent", "ev-2");

        var captured = stateStore(projections, outbox).capture(WS);

        // The outbox event list has no uncertainty flag, so a capture that dropped this state would
        // let a restore reinsert the events as settled and expose an edge whose remote write is
        // still unaccounted for.
        assertThat(captured.projectionIncidents()).extracting(
            ProjectionIncident::edgeId,
            ProjectionIncident::reason,
            ProjectionIncident::sourceWatermark,
            ProjectionIncident::projectionVersion
        ).containsExactly(
            tuple("edge-absent", ProjectionIncident.Reason.LEASE_LOST, 0L, 0L),
            tuple("edge-obligated", ProjectionIncident.Reason.LEASE_LOST, 4L, 2L)
        );

        var restored = singleWriterStore();
        var restoredOutbox = new InMemoryRelationProjectionOutbox(() -> NOW);
        stateStore(restored, restoredOutbox).restore(WS, captured);

        assertThat(restoredOutbox.unsettledProjectionEdges(WS)).isEmpty();
        assertThat(restored.projectionIncidents(WS)).extracting(
            ProjectionIncident::edgeId,
            ProjectionIncident::reason
        ).containsExactly(
            tuple("edge-absent", ProjectionIncident.Reason.LEASE_LOST),
            tuple("edge-obligated", ProjectionIncident.Reason.LEASE_LOST)
        );
        assertThat(restored.find(WS, "edge-obligated")).isEmpty();
        assertThat(restored.find(WS, "edge-absent")).isEmpty();
        assertThat(restored.storedKey(WS, "edge-obligated"))
            .contains(new RelationProjectionStore.StoredKey(4L, 2L));
    }

    @Test
    void captureIgnoresOutboxUncertaintyForStoresThatDoNotRequireASingleWriter() {
        var projections = new InMemoryRelationProjectionStore();
        var outbox = new InMemoryRelationProjectionOutbox(() -> NOW);
        enqueueObligation(outbox, "edge-conditional", "ev-3");

        // A conditional store repairs an ambiguous write with a later conditional write, so the
        // outbox marker is not a quarantine source there; only single-writer stores need it.
        assertThat(stateStore(projections, outbox).capture(WS).projectionIncidents()).isEmpty();
    }

    private static InMemoryRelationProjectionStore singleWriterStore() {
        return new InMemoryRelationProjectionStore(
            ProjectionCapability.levelC("test-c", "single writer")
        );
    }

    private static void enqueueObligation(
        InMemoryRelationProjectionOutbox outbox,
        String edgeId,
        String eventId
    ) {
        outbox.enqueue(new ProjectionEvent(
            WS,
            eventId,
            edgeId,
            "assertion-" + eventId,
            "fact-" + eventId,
            ProjectionEvent.UPSERT,
            "key-" + eventId,
            1L,
            1L,
            0,
            null,
            0L,
            0L,
            null,
            false
        ));
        assertThat(outbox.markProjectionUncertain(WS, eventId)).isTrue();
    }

    private static StoreBackedTemporalStateStore stateStore(
        InMemoryRelationProjectionStore projections,
        InMemoryRelationProjectionOutbox outbox
    ) {
        var assertions = new InMemoryRelationAssertionStore();
        return new StoreBackedTemporalStateStore(
            assertions,
            assertions,
            new InMemoryDocumentValidityStore(),
            projections,
            outbox
        );
    }
}
