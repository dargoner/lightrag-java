package io.github.lightrag.temporal.projection;

import io.github.lightrag.temporal.AssertionCursor;
import io.github.lightrag.temporal.AssertionEvidence;
import io.github.lightrag.temporal.AssertionPage;
import io.github.lightrag.temporal.AssertionParticipant;
import io.github.lightrag.temporal.AssertionQuery;
import io.github.lightrag.temporal.Direction;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.ProjectionEvent;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.RelationProjectionOutbox;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalQuerySpec;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EdgeProjectorTest {

    private static final String WS = "workspace-a";
    private static final Instant RECORDED = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant NOW = Instant.parse("2024-06-01T00:00:00Z");

    private InMemoryAssertionStore assertions;
    private InMemoryRelationProjectionStore projections;
    private InMemoryRelationProjectionOutbox outbox;
    private EdgeProjector projector;

    @BeforeEach
    void setUp() {
        assertions = new InMemoryAssertionStore();
        projections = new InMemoryRelationProjectionStore();
        outbox = new InMemoryRelationProjectionOutbox(() -> NOW);
        projector = new EdgeProjector(WS, assertions, projections, outbox);
    }

    @Test
    void mergesWindowsAndCollectsEvidenceFromActiveAssertions() {
        String edgeId = append("a1", "works_for", "alice", "acme", "2020-01-01", "2021-01-01", TimeKind.STATE, false);
        append("a2", "works_for", "alice", "acme", "2021-01-01", "2022-01-01", TimeKind.STATE, false);
        append("a3", "works_for", "alice", "acme", "2023-01-01", "2024-01-01", TimeKind.EVENT, false);
        append("a4", "works_for", "alice", "acme", null, null, TimeKind.UNKNOWN, true);
        append("a5", "works_for", "alice", "acme", null, null, TimeKind.TIMELESS, false);

        Optional<RelationEdgeProjection> result = projector.rebuild(edgeId, NOW);

        assertThat(result).isPresent();
        RelationEdgeProjection projection = result.get();
        assertThat(projection.validityWindows()).hasSize(2);
        assertThat(projection.validityWindows().get(0).from()).isEqualTo(Instant.parse("2020-01-01T00:00:00Z"));
        assertThat(projection.validityWindows().get(0).to()).isEqualTo(Instant.parse("2022-01-01T00:00:00Z"));
        assertThat(projection.timeUnknown()).isTrue();
        assertThat(projection.assertionIds()).containsExactly("a1", "a2", "a3", "a4", "a5");
        assertThat(projection.sourceChunkIds()).containsExactly("chunk-a1", "chunk-a2", "chunk-a3", "chunk-a4", "chunk-a5");
        assertThat(projection.filePaths()).containsExactly("file-a1", "file-a2", "file-a3", "file-a4", "file-a5");
        assertThat(projection.confidence()).isEqualTo(0.9d);
        assertThat(projection.timeKinds()).containsExactlyInAnyOrder(
            TimeKind.STATE, TimeKind.EVENT, TimeKind.UNKNOWN, TimeKind.TIMELESS
        );
        assertThat(projection.activeAt(Instant.parse("2021-06-01T00:00:00Z"))).isTrue();
    }

    @Test
    void refusesToProjectFromAnIncompleteAssertionScan() {
        String edgeId = append("a1", "works_for", "alice", "acme", "2020-01-01", "2021-01-01", TimeKind.STATE, false);
        outbox.enqueue(event(edgeId, "e1", 1, false));
        InMemoryAssertionStore cycling = new StuckEdgeAssertionStore(true);
        cycling.append(assertions.find(WS, "a1").orElseThrow());
        EdgeProjector stuck = new EdgeProjector(WS, cycling, projections, outbox);

        EdgeProjector.ProjectionRunResult result = stuck.projectPending("owner", 10, NOW);

        assertThat(result.processed()).isZero();
        assertThat(result.failed()).isEqualTo(1);
        assertThat(projections.find(WS, edgeId)).isEmpty();
        assertThatThrownBy(() -> stuck.rebuild(edgeId, NOW))
            .isInstanceOfSatisfying(TemporalValidationException.class,
                ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.TEMPORAL_SCAN_INCOMPLETE));
    }

    @Test
    void keepsOneEdgePerPredicateRegardlessOfAssertionVersions() {
        String edgeId = append("a1", "works_for", "alice", "acme", "2020-01-01", "2021-01-01", TimeKind.STATE, false);
        append("a2", "works_for", "alice", "acme", "2022-01-01", "2023-01-01", TimeKind.STATE, false);

        RelationEdgeProjection projection = projector.rebuild(edgeId, NOW).orElseThrow();

        assertThat(projection.assertionIds()).containsExactly("a1", "a2");
        assertThat(projection.validityWindows()).hasSize(2);
    }

    @Test
    void naturalExpiryKeepsTheEdgeAndReadFilterHidesIt() {
        String edgeId = append("a1", "works_for", "alice", "acme", "2020-01-01", "2021-01-01", TimeKind.STATE, false);
        outbox.enqueue(event(edgeId, "e1", 1, false));

        EdgeProjector.ProjectionRunResult result = projector.projectPending("owner", 10, NOW);

        assertThat(result.processed()).isEqualTo(1);
        assertThat(projections.find(WS, edgeId)).isPresent();
        DefaultTemporalGraphView view = new DefaultTemporalGraphView(projections, assertions);
        TemporalQuerySpec asOf = TemporalQuerySpec.builder().asOf(NOW).build();
        assertThat(view.neighbors(WS, "alice", Direction.OUT, null, asOf, 10, null).edges()).isEmpty();
        assertThat(view.degree(WS, "alice", Direction.OUT, asOf)).isZero();
        assertThat(view.neighbors(WS, "alice", Direction.OUT, null, TemporalQuerySpec.none(), 10, null).edges())
            .hasSize(1);
    }

    @Test
    void tombstoneDeletesEdgeAndLateUpsertCannotResurrectIt() {
        String edgeId = append("a1", "works_for", "alice", "acme", "2020-01-01", "2021-01-01", TimeKind.STATE, false);
        outbox.enqueue(event(edgeId, "e1", 1, false));
        projector.projectPending("owner", 10, NOW);
        assertThat(projections.find(WS, edgeId)).isPresent();

        outbox.enqueue(event(edgeId, "e2", 2, true));
        EdgeProjector.ProjectionRunResult deleted = projector.projectPending("owner", 10, NOW);
        assertThat(deleted.processed()).isEqualTo(1);
        assertThat(projections.find(WS, edgeId)).isEmpty();
        assertThat(projections.versions(WS)).containsEntry(edgeId, 3L);

        outbox.enqueue(event(edgeId, "late", 1, false));
        EdgeProjector.ProjectionRunResult late = projector.projectPending("owner", 10, NOW);
        assertThat(late.skipped()).isEqualTo(1);
        assertThat(projections.find(WS, edgeId)).isEmpty();
        assertThat(projections.versions(WS)).containsEntry(edgeId, 3L);
    }

    @Test
    void replayingTheSamePayloadIsIdempotent() {
        String edgeId = append("a1", "works_for", "alice", "acme", "2020-01-01", "2021-01-01", TimeKind.STATE, false);
        outbox.enqueue(event(edgeId, "e1", 1, false));
        projector.projectPending("owner", 10, NOW);
        long version = projections.find(WS, edgeId).orElseThrow().projectionVersion();
        assertThat(version).isEqualTo(2L);

        outbox.enqueue(event(edgeId, "replay", 1, false));
        EdgeProjector.ProjectionRunResult replay = projector.projectPending("owner", 10, NOW);

        assertThat(replay.skipped()).isEqualTo(1);
        assertThat(projections.find(WS, edgeId).orElseThrow().projectionVersion()).isEqualTo(version);
    }

    @Test
    void leaseLostStopsWritingRemainingEvents() {
        String edgeOne = append("a1", "rel_one", "alice", "bob", "2020-01-01", "2030-01-01", TimeKind.STATE, false);
        String edgeTwo = append("a2", "rel_two", "alice", "carol", "2020-01-01", "2030-01-01", TimeKind.STATE, false);
        outbox.enqueue(event(edgeOne, "e1", 1, false));
        outbox.enqueue(event(edgeTwo, "e2", 2, false));
        EdgeProjector losing = new EdgeProjector(WS, assertions, projections, new RejectingOutbox(outbox));

        EdgeProjector.ProjectionRunResult result = losing.projectPending("owner", 10, NOW);

        assertThat(result.claimed()).isEqualTo(2);
        assertThat(result.processed()).isEqualTo(1);
        assertThat(result.skipped()).isEqualTo(1);
        assertThat(projections.find(WS, edgeOne)).isPresent();
        assertThat(projections.find(WS, edgeTwo)).isEmpty();
    }

    @Test
    void failedAttemptsBackOffExponentiallyAndDeadLetter() {
        AtomicReference<Instant> now = new AtomicReference<>(NOW);
        InMemoryRelationProjectionOutbox leased = new InMemoryRelationProjectionOutbox(now::get);
        leased.enqueue(event("edge-1", "e1", 1, false));

        List<ProjectionEvent> first = leased.claim(WS, 10, "owner", NOW.plusSeconds(30));
        assertThat(first).hasSize(1);
        assertThat(first.get(0).leaseGeneration()).isEqualTo(1L);
        assertThat(leased.markFailed(WS, "e1", "owner", 1L, "boom", null)).isTrue();
        ProjectionEvent failed = leased.diagnostics(WS).get(0);
        assertThat(failed.attempts()).isEqualTo(1);
        assertThat(failed.nextAttemptAt()).isEqualTo(NOW.plusSeconds(1));
        assertThat(leased.claim(WS, 10, "owner", NOW.plusSeconds(30))).isEmpty();

        for (int attempt = 2; attempt <= 8; attempt++) {
            now.set(NOW.plusSeconds(301L * attempt));
            List<ProjectionEvent> claimed = leased.claim(WS, 10, "owner", now.get().plusSeconds(30));
            assertThat(claimed).hasSize(1);
            assertThat(leased.markFailed(
                WS, "e1", "owner", claimed.get(0).leaseGeneration(), "boom", null
            )).isTrue();
        }

        assertThat(leased.deadLetters(WS)).hasSize(1);
        assertThat(leased.lag(WS)).isEqualTo(1);
        now.set(now.get().plusSeconds(3600));
        assertThat(leased.claim(WS, 10, "owner", now.get().plusSeconds(30))).isEmpty();
    }

    @Test
    void claimLeaseGenerationExpiresAndCanBeReclaimed() {
        AtomicReference<Instant> now = new AtomicReference<>(NOW);
        InMemoryRelationProjectionOutbox leased = new InMemoryRelationProjectionOutbox(now::get);
        leased.enqueue(event("edge-1", "e1", 1, false));

        List<ProjectionEvent> first = leased.claim(WS, 10, "owner-a", NOW.plusSeconds(30));
        assertThat(first).hasSize(1);
        assertThat(first.get(0).leaseGeneration()).isEqualTo(1L);
        assertThat(leased.lag(WS)).isEqualTo(1);
        assertThat(leased.claim(WS, 10, "owner-b", NOW.plusSeconds(30))).isEmpty();

        now.set(NOW.plusSeconds(31));
        List<ProjectionEvent> second = leased.claim(WS, 10, "owner-b", now.get().plusSeconds(30));
        assertThat(second).hasSize(1);
        assertThat(second.get(0).leaseGeneration()).isEqualTo(2L);
        assertThat(leased.markProcessed(WS, "e1", "owner-a", 1L, now.get())).isFalse();
        assertThat(leased.markProcessed(WS, "e1", "owner-b", 2L, now.get())).isTrue();
        assertThat(leased.lag(WS)).isZero();
    }

    @Test
    void expiredLeaseCannotAcknowledgeEvenWithoutATakeover() {
        AtomicReference<Instant> now = new AtomicReference<>(NOW);
        InMemoryRelationProjectionOutbox leased = new InMemoryRelationProjectionOutbox(now::get);
        leased.enqueue(event("edge-1", "e1", 1, false));
        leased.claim(WS, 10, "owner-a", NOW.plusSeconds(30));

        now.set(NOW.plusSeconds(31));
        assertThat(leased.isLeaseValid(WS, "e1", "owner-a", 1L)).isFalse();
        assertThat(leased.markProcessed(WS, "e1", "owner-a", 1L, now.get())).isFalse();
        assertThat(leased.markFailed(WS, "e1", "owner-a", 1L, "boom", null)).isFalse();
        assertThat(leased.releaseLease(WS, "e1", "owner-a", 1L)).isFalse();
        assertThat(leased.lag(WS)).isEqualTo(1);
    }

    @Test
    void staleLeaseGenerationsCannotMutateThroughWithLease() {
        AtomicReference<Instant> now = new AtomicReference<>(NOW);
        InMemoryRelationProjectionOutbox leased = new InMemoryRelationProjectionOutbox(now::get);
        leased.enqueue(event("edge-1", "e1", 1, false));

        List<ProjectionEvent> first = leased.claim(WS, 10, "owner-a", NOW.plusSeconds(30));
        long staleGeneration = first.get(0).leaseGeneration();
        AtomicInteger mutations = new AtomicInteger();

        now.set(NOW.plusSeconds(31));
        List<ProjectionEvent> second = leased.claim(WS, 10, "owner-b", now.get().plusSeconds(30));
        long freshGeneration = second.get(0).leaseGeneration();
        assertThat(freshGeneration).isNotEqualTo(staleGeneration);

        assertThat(leased.withLease(WS, "e1", "owner-a", staleGeneration, mutations::incrementAndGet))
            .isEmpty();
        assertThat(mutations).hasValue(0);

        assertThat(leased.withLease(WS, "e1", "owner-b", freshGeneration, mutations::incrementAndGet))
            .hasValue(1);
        assertThat(mutations).hasValue(1);
    }

    @Test
    void marksConflictWhenConflictingFactsAreSupplied() {
        String edgeId = append("a1", "works_for", "alice", "acme", "2020-01-01", "2021-01-01", TimeKind.STATE, false);
        RelationAssertion conflicting = assertion(
            "a2", "works_for", "alice", "acme", "2020-06-01", "2021-06-01", TimeKind.STATE, false
        );

        RelationEdgeProjection projection = projector.rebuild(edgeId, NOW, List.of(conflicting)).orElseThrow();

        assertThat(projection.status()).isEqualTo(io.github.lightrag.temporal.EdgeStatus.CONFLICT);
    }

    private String append(
        String id,
        String relationType,
        String src,
        String tgt,
        String from,
        String to,
        TimeKind timeKind,
        boolean timeUnknown
    ) {
        RelationAssertion assertion = assertion(id, relationType, src, tgt, from, to, timeKind, timeUnknown);
        assertions.append(assertion);
        return FactIdentity.edgeId(WS, relationType, Directionality.DIRECTED, src, tgt);
    }

    private RelationAssertion assertion(
        String id,
        String relationType,
        String src,
        String tgt,
        String from,
        String to,
        TimeKind timeKind,
        boolean timeUnknown
    ) {
        return RelationAssertion.builder()
            .assertionId(id)
            .factId("fact-" + id)
            .idempotencyKey("idem-" + id)
            .workspaceId(WS)
            .ontologyVersion("ont-v1")
            .contractHash("contract-1")
            .relationType(relationType)
            .directionality(Directionality.DIRECTED)
            .addParticipant(new AssertionParticipant(AssertionParticipant.SUBJECT, src, 0, "Entity"))
            .addParticipant(new AssertionParticipant(AssertionParticipant.OBJECT, tgt, 0, "Entity"))
            .validFrom(from == null ? null : Instant.parse(from + "T00:00:00Z"))
            .validTo(to == null ? null : Instant.parse(to + "T00:00:00Z"))
            .timeKind(timeKind)
            .timePrecision(TimePrecision.DAY)
            .timeUnknown(timeUnknown)
            .recordedAt(RECORDED)
            .confidence(0.9d)
            .description("assertion " + id)
            .attributes(Map.of("key", id))
            .evidence(List.of(new AssertionEvidence("chunk-" + id, "doc-" + id, "quote", 0, 5, 0.9d, "file-" + id)))
            .build();
    }

    private static ProjectionEvent event(String edgeId, String eventId, long payloadVersion, boolean tombstone) {
        return new ProjectionEvent(
            WS,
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

    /** Claims more rows forever: a fixed null cursor, or a two-cursor cycle. */
    private static final class StuckEdgeAssertionStore extends InMemoryAssertionStore {

        private final boolean cycle;

        private StuckEdgeAssertionStore(boolean cycle) {
            this.cycle = cycle;
        }

        @Override
        public synchronized AssertionPage findByEdge(
            String workspaceId,
            String edgeId,
            AssertionQuery query,
            AssertionCursor cursor,
            int limit
        ) {
            AssertionPage page = super.findByEdge(workspaceId, edgeId, query, cursor, limit);
            String current = cursor == null ? null : cursor.value();
            if (!cycle) {
                return new AssertionPage(List.of(), null, true, page.totalIfKnown());
            }
            String next = "A".equals(current) ? "B" : "A";
            return new AssertionPage(
                current == null ? page.items() : List.of(), next, true, page.totalIfKnown()
            );
        }
    }

    private static final class RejectingOutbox implements RelationProjectionOutbox {
        private final RelationProjectionOutbox delegate;

        private RejectingOutbox(RelationProjectionOutbox delegate) {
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
        public boolean isLeaseValid(
            String workspaceId,
            String eventId,
            String leaseOwner,
            long leaseGeneration
        ) {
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
            delegate.markProcessed(workspaceId, eventId, leaseOwner, leaseGeneration, at);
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
            java.util.function.Supplier<T> action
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
    }
}
