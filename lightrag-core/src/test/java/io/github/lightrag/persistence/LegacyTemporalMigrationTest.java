package io.github.lightrag.persistence;

import io.github.lightrag.storage.ChunkStore;
import io.github.lightrag.storage.DocumentStore;
import io.github.lightrag.storage.GraphStore;
import io.github.lightrag.storage.InMemoryStorageProvider;
import io.github.lightrag.storage.SnapshotStore;
import io.github.lightrag.temporal.AssertionStatus;
import io.github.lightrag.temporal.EndReason;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.TemporalSnapshot;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class LegacyTemporalMigrationTest {

    private static final String WORKSPACE = "legacy-ws";
    private static final Instant T0 = Instant.parse("2026-10-20T00:00:00Z");
    private static final Instant T1 = Instant.parse("2026-10-21T00:00:00Z");
    private static final Instant T2 = Instant.parse("2026-10-22T00:00:00Z");

    @Test
    void prefillBackfillsLegacyRelationsAndDocumentsAsUnknown() {
        var provider = InMemoryStorageProvider.create();
        var snapshot = legacySnapshot(
            List.of(document("doc-1")),
            List.of(relation("rel-1", "A", "B", "works_with", "Alice works with Bob"))
        );

        var report = LegacyTemporalMigration.prefill(provider, WORKSPACE, snapshot, T0);

        assertThat(report.insertedAssertions()).isEqualTo(1);
        assertThat(report.documentRecordsAdded()).isEqualTo(1);
        TemporalSnapshot state = provider.temporalStateStore().capture(WORKSPACE);
        assertThat(state.assertions()).singleElement().satisfies(assertion -> {
            assertThat(assertion.status()).isEqualTo(AssertionStatus.ACTIVE);
            assertThat(assertion.timeUnknown()).isTrue();
            assertThat(assertion.projectedEdgeId()).isEqualTo(projectedEdgeId("works_with"));
            assertThat(assertion.relationType()).isEqualTo("works_with");
            assertThat(assertion.attributes())
                .containsEntry(LegacyTemporalBackfill.LEGACY_RELATION_ID, "rel-1");
        });
        assertThat(state.documentValidities()).singleElement().satisfies(validity -> {
            assertThat(validity.documentId()).isEqualTo("doc-1");
            assertThat(validity.validityUnknown()).isTrue();
        });
        assertThat(state.outboxEvents()).singleElement()
            .satisfies(event -> assertThat(event.tombstone()).isFalse());
        assertThat(LegacyTemporalMigration.verify(provider, WORKSPACE, snapshot).consistent()).isTrue();
    }

    @Test
    void reconcileIsIdempotentForUnchangedContent() {
        var provider = InMemoryStorageProvider.create();
        var snapshot = legacySnapshot(
            List.of(document("doc-1")),
            List.of(relation("rel-1", "A", "B", "works_with", "Alice works with Bob"))
        );
        LegacyTemporalMigration.prefill(provider, WORKSPACE, snapshot, T0);

        var report = LegacyTemporalMigration.reconcile(provider, WORKSPACE, snapshot, T1);

        assertThat(report.insertedAssertions()).isZero();
        assertThat(report.supersededAssertions()).isZero();
        assertThat(report.unchangedAssertions()).isEqualTo(1);
        assertThat(report.documentRecordsAdded()).isZero();
        TemporalSnapshot state = provider.temporalStateStore().capture(WORKSPACE);
        assertThat(state.assertions()).hasSize(1);
        assertThat(state.supersedeLinks()).isEmpty();
    }

    @Test
    void reconcileContentChangeAppendsVersionAndLinksPredecessor() {
        var provider = InMemoryStorageProvider.create();
        var first = legacySnapshot(
            List.of(document("doc-1")),
            List.of(relation("rel-1", "A", "B", "works_with", "Alice works with Bob"))
        );
        LegacyTemporalMigration.prefill(provider, WORKSPACE, first, T0);
        var changed = legacySnapshot(
            List.of(document("doc-1")),
            List.of(relation("rel-1", "A", "B", "works_with", "Alice leads the Bob project"))
        );

        var report = LegacyTemporalMigration.reconcile(provider, WORKSPACE, changed, T1);

        assertThat(report.supersededAssertions()).isEqualTo(1);
        TemporalSnapshot state = provider.temporalStateStore().capture(WORKSPACE);
        assertThat(state.assertions()).hasSize(2);
        RelationAssertion previous = assertion(state.assertions(), "rel-1");
        RelationAssertion next = assertion(state.assertions(), "rel-1#v2");
        assertThat(previous.status()).isEqualTo(AssertionStatus.SUPERSEDED);
        assertThat(previous.supersededAt()).isEqualTo(T1);
        assertThat(next.status()).isEqualTo(AssertionStatus.ACTIVE);
        assertThat(next.versionNo()).isEqualTo(2);
        assertThat(next.factId()).isEqualTo(previous.factId());
        assertThat(state.supersedeLinks()).singleElement().satisfies(link -> {
            assertThat(link.previousAssertionId()).isEqualTo("rel-1");
            assertThat(link.nextAssertionId()).isEqualTo("rel-1#v2");
            assertThat(link.supersedeOpId()).startsWith(LegacyTemporalMigration.SUPERSEDE_OP_PREFIX);
        });
        assertThat(LegacyTemporalMigration.verify(provider, WORKSPACE, changed).consistent()).isTrue();
    }

    @Test
    void reconcileRemovalRetractsWithLegacySourceMissingAndEmitsTombstone() {
        var provider = InMemoryStorageProvider.create();
        var first = legacySnapshot(
            List.of(document("doc-1")),
            List.of(relation("rel-1", "A", "B", "works_with", "Alice works with Bob"))
        );
        LegacyTemporalMigration.prefill(provider, WORKSPACE, first, T0);
        var removed = legacySnapshot(List.of(document("doc-1")), List.of());

        var report = LegacyTemporalMigration.reconcile(provider, WORKSPACE, removed, T1);

        assertThat(report.retractedAssertions()).isEqualTo(1);
        TemporalSnapshot state = provider.temporalStateStore().capture(WORKSPACE);
        assertThat(state.assertions()).singleElement().satisfies(assertion -> {
            assertThat(assertion.status()).isEqualTo(AssertionStatus.RETRACTED);
            assertThat(assertion.retractedAt()).isEqualTo(T1);
            assertThat(assertion.endReason()).isEqualTo(EndReason.LEGACY_SOURCE_MISSING);
        });
        assertThat(state.outboxEvents()).singleElement().satisfies(event -> {
            assertThat(event.tombstone()).isTrue();
            assertThat(event.edgeId()).isEqualTo(projectedEdgeId("works_with"));
        });
        assertThat(LegacyTemporalMigration.verify(provider, WORKSPACE, removed).consistent()).isTrue();
    }

    @Test
    void reconcileReappearingRelationCreatesNewVersionAgainstRetractedHistory() {
        var provider = InMemoryStorageProvider.create();
        var relation = relation("rel-1", "A", "B", "works_with", "Alice works with Bob");
        LegacyTemporalMigration.prefill(provider, WORKSPACE, legacySnapshot(List.of(document("doc-1")), List.of(relation)), T0);
        LegacyTemporalMigration.reconcile(provider, WORKSPACE, legacySnapshot(List.of(document("doc-1")), List.of()), T1);

        var report = LegacyTemporalMigration.reconcile(
            provider, WORKSPACE, legacySnapshot(List.of(document("doc-1")), List.of(relation)), T2
        );

        assertThat(report.supersededAssertions()).isEqualTo(1);
        TemporalSnapshot state = provider.temporalStateStore().capture(WORKSPACE);
        assertThat(state.assertions()).hasSize(2);
        assertThat(assertion(state.assertions(), "rel-1").status()).isEqualTo(AssertionStatus.RETRACTED);
        assertThat(assertion(state.assertions(), "rel-1#v2").status()).isEqualTo(AssertionStatus.ACTIVE);
        assertThat(state.supersedeLinks()).singleElement().satisfies(link ->
            assertThat(link.nextAssertionId()).isEqualTo("rel-1#v2")
        );
    }

    @Test
    void drainRebuildsAndRemovesEdgeProjections() {
        var provider = InMemoryStorageProvider.create();
        var snapshot = legacySnapshot(
            List.of(document("doc-1")),
            List.of(relation("rel-1", "A", "B", "works_with", "Alice works with Bob"))
        );
        LegacyTemporalMigration.prefill(provider, WORKSPACE, snapshot, T0);

        LegacyTemporalMigration.drain(provider, WORKSPACE, "migration-worker", 100);

        Optional<RelationEdgeProjection> projected = provider.relationProjectionStore()
            .find(WORKSPACE, projectedEdgeId("works_with"));
        assertThat(projected).isPresent();
        assertThat(projected.get().tombstone()).isFalse();
        assertThat(provider.relationProjectionOutbox().lag(WORKSPACE)).isZero();

        LegacyTemporalMigration.reconcile(
            provider, WORKSPACE, legacySnapshot(List.of(document("doc-1")), List.of()), T1
        );
        LegacyTemporalMigration.drain(provider, WORKSPACE, "migration-worker", 100);

        Optional<RelationEdgeProjection> removed = provider.relationProjectionStore()
            .find(WORKSPACE, projectedEdgeId("works_with"));
        assertThat(removed).isEmpty();
        assertThat(provider.relationProjectionOutbox().lag(WORKSPACE)).isZero();
    }

    private static String projectedEdgeId(String relationType) {
        return LegacyTemporalBackfill.projectedEdgeId(
            relation("rel-1", "A", "B", relationType, "Alice works with Bob"),
            WORKSPACE
        );
    }

    private static RelationAssertion assertion(List<RelationAssertion> assertions, String assertionId) {
        return assertions.stream()
            .filter(assertion -> assertion.assertionId().equals(assertionId))
            .findFirst()
            .orElseThrow();
    }

    private static SnapshotStore.Snapshot legacySnapshot(
        List<DocumentStore.DocumentRecord> documents,
        List<GraphStore.RelationRecord> relations
    ) {
        return new SnapshotStore.Snapshot(
            documents,
            List.of(new ChunkStore.ChunkRecord(
                "doc-1:0", "doc-1", "Alice works with Bob", 4, 0, Map.of()
            )),
            List.of(),
            relations,
            Map.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of()
        );
    }

    private static DocumentStore.DocumentRecord document(String id) {
        return new DocumentStore.DocumentRecord(id, "Legacy document", "Alice works with Bob", Map.of());
    }

    private static GraphStore.RelationRecord relation(
        String relationId,
        String srcId,
        String tgtId,
        String keywords,
        String description
    ) {
        return new GraphStore.RelationRecord(
            relationId, srcId, tgtId, keywords, description, 0.8d, "doc-1:0", "", Map.of()
        );
    }
}
