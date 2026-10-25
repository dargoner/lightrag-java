package io.github.lightrag.temporal.projection;

import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.EdgeStatus;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class InMemoryRelationProjectionStoreTest {

    private static final String WORKSPACE = "ws-in-memory";
    private static final String OTHER_WORKSPACE = "ws-in-memory-other";
    private static final Instant T0 = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant T1 = Instant.parse("2024-02-01T00:00:00Z");
    private static final Instant T2 = Instant.parse("2024-03-01T00:00:00Z");

    private final InMemoryRelationProjectionStore store = new InMemoryRelationProjectionStore();

    @Test
    void sameEndpointsWithDifferentPredicatesAreDistinctEdges() {
        RelationEdgeProjection worksFor = projection(
            WORKSPACE, "works_for", Directionality.DIRECTED, "person:alice", "org:acme", 10L, 1L, T0);
        RelationEdgeProjection employedBy = projection(
            WORKSPACE, "employed_by", Directionality.DIRECTED, "person:alice", "org:acme", 10L, 1L, T0);

        assertThat(worksFor.edgeId()).isNotEqualTo(employedBy.edgeId());

        store.save(worksFor);
        store.save(employedBy);

        assertThat(store.findAll(WORKSPACE))
            .extracting(RelationEdgeProjection::relationType)
            .containsExactlyInAnyOrder("works_for", "employed_by");
        assertThat(store.find(WORKSPACE, worksFor.edgeId())).isPresent();
        assertThat(store.find(WORKSPACE, employedBy.edgeId())).isPresent();
    }

    @Test
    void symmetricAndUndirectedPredicatesCanonicalizeEndpointOrder() {
        RelationEdgeProjection forward = projection(
            WORKSPACE, "knows", Directionality.SYMMETRIC, "Person:A", "Person:B", 10L, 1L, T0);
        RelationEdgeProjection reversed = projection(
            WORKSPACE, "knows", Directionality.SYMMETRIC, "person:b", " person:a ", 10L, 2L, T1);
        RelationEdgeProjection undirected = projection(
            WORKSPACE, "knows", Directionality.UNDIRECTED, "person:b", "person:a", 11L, 1L, T2);

        assertThat(reversed.edgeId()).isEqualTo(forward.edgeId());
        assertThat(undirected.edgeId()).isEqualTo(forward.edgeId());

        store.save(forward);
        store.save(reversed);

        assertThat(store.findAll(WORKSPACE)).hasSize(1);
        assertThat(store.find(WORKSPACE, forward.edgeId())).isPresent();
        assertThat(store.versions(WORKSPACE)).containsEntry(forward.edgeId(), 2L);
    }

    @Test
    void conditionalWriteRejectsOlderWatermarkOrVersion() {
        RelationEdgeProjection current = projection(
            WORKSPACE, "works_for", Directionality.DIRECTED, "person:alice", "org:acme", 10L, 5L, T1);
        store.save(current);

        assertThat(store.saveIfNewer(projection(
            WORKSPACE, "works_for", Directionality.DIRECTED, "person:alice", "org:acme", 10L, 4L, T2)))
            .satisfies(result -> {
                assertThat(result.accepted()).isFalse();
                assertThat(result.currentProjectionVersion()).isEqualTo(5L);
            });
        // The watermark is compared before the projection version, so a smaller watermark loses
        // even when it carries a much larger version.
        assertThat(store.saveIfNewer(projection(
            WORKSPACE, "works_for", Directionality.DIRECTED, "person:alice", "org:acme", 9L, 99L, T2)))
            .satisfies(result -> assertThat(result.accepted()).isFalse());

        assertThat(store.saveIfNewer(projection(
            WORKSPACE, "works_for", Directionality.DIRECTED, "person:alice", "org:acme", 10L, 6L, T2)))
            .satisfies(result -> {
                assertThat(result.accepted()).isTrue();
                assertThat(result.currentProjectionVersion()).isEqualTo(6L);
            });

        assertThat(store.find(WORKSPACE, current.edgeId()))
            .get()
            .extracting(RelationEdgeProjection::projectionVersion)
            .isEqualTo(6L);
    }

    @Test
    void tombstoneBlocksLateUpsertsButAllowsANewerRevision() {
        RelationEdgeProjection initial = projection(
            WORKSPACE, "works_for", Directionality.DIRECTED, "person:alice", "org:acme", 10L, 5L, T0);
        store.save(initial);

        store.delete(WORKSPACE, initial.edgeId(), 10L, 6L, T1);

        assertThat(store.find(WORKSPACE, initial.edgeId())).isEmpty();
        assertThat(store.findAll(WORKSPACE)).isEmpty();
        assertThat(store.versions(WORKSPACE)).containsEntry(initial.edgeId(), 6L);
        assertThat(store.tombstones(WORKSPACE)).containsKey(initial.edgeId());

        // A late event carrying the payload that was current before the delete must not resurrect it.
        assertThat(store.saveIfNewer(projection(
            WORKSPACE, "works_for", Directionality.DIRECTED, "person:alice", "org:acme", 10L, 5L, T2)))
            .satisfies(result -> {
                assertThat(result.accepted()).isFalse();
                assertThat(result.currentProjectionVersion()).isEqualTo(6L);
            });
        assertThat(store.find(WORKSPACE, initial.edgeId())).isEmpty();

        // A genuinely newer revision is a legitimate re-assertion and may recreate the edge.
        assertThat(store.saveIfNewer(projection(
            WORKSPACE, "works_for", Directionality.DIRECTED, "person:alice", "org:acme", 12L, 1L, T2)))
            .satisfies(result -> assertThat(result.accepted()).isTrue());
        assertThat(store.find(WORKSPACE, initial.edgeId())).isPresent();
        assertThat(store.tombstones(WORKSPACE)).doesNotContainKey(initial.edgeId());
    }

    @Test
    void deleteIsIdempotentAndIgnoresOlderKeys() {
        RelationEdgeProjection initial = projection(
            WORKSPACE, "works_for", Directionality.DIRECTED, "person:alice", "org:acme", 10L, 5L, T0);
        store.save(initial);

        store.delete(WORKSPACE, initial.edgeId(), 10L, 6L, T1);
        store.delete(WORKSPACE, initial.edgeId(), 10L, 6L, T2);
        store.delete(WORKSPACE, initial.edgeId(), 9L, 99L, T2);

        assertThat(store.find(WORKSPACE, initial.edgeId())).isEmpty();
        assertThat(store.versions(WORKSPACE)).containsEntry(initial.edgeId(), 6L);
        assertThat(store.tombstones(WORKSPACE)).containsKey(initial.edgeId());
    }

    @Test
    void unconditionalSaveClearsAPreviousTombstone() {
        RelationEdgeProjection initial = projection(
            WORKSPACE, "works_for", Directionality.DIRECTED, "person:alice", "org:acme", 10L, 5L, T0);
        store.save(initial);
        store.delete(WORKSPACE, initial.edgeId(), 10L, 6L, T1);

        store.save(initial);

        assertThat(store.find(WORKSPACE, initial.edgeId())).isPresent();
        assertThat(store.tombstones(WORKSPACE)).doesNotContainKey(initial.edgeId());
    }

    @Test
    void workspaceIsolationPreventsCrossWorkspaceReadsAndDeletes() {
        RelationEdgeProjection initial = projection(
            WORKSPACE, "works_for", Directionality.DIRECTED, "person:alice", "org:acme", 10L, 5L, T0);
        store.save(initial);

        assertThat(store.find(OTHER_WORKSPACE, initial.edgeId())).isEmpty();
        assertThat(store.findAll(OTHER_WORKSPACE)).isEmpty();
        assertThat(store.versions(OTHER_WORKSPACE)).isEmpty();

        store.delete(OTHER_WORKSPACE, initial.edgeId(), 99L, 99L, T2);

        assertThat(store.find(WORKSPACE, initial.edgeId())).isPresent();
        assertThat(store.versions(WORKSPACE)).containsEntry(initial.edgeId(), 5L);
    }

    @Test
    void readsPreserveWindowsAssertionsAndAttributes() {
        RelationEdgeProjection detailed = new RelationEdgeProjection(
            FactIdentity.edgeId(WORKSPACE, "works_for", Directionality.DIRECTED, "person:alice", "org:acme"),
            WORKSPACE,
            "works_for",
            Directionality.DIRECTED,
            "person:alice",
            "org:acme",
            List.of(new TimeInterval(T0, T1, TimePrecision.DAY)),
            T0,
            T1,
            TimeKind.STATE,
            Set.of(TimeKind.STATE, TimeKind.EVENT),
            TimePrecision.DAY,
            false,
            EdgeStatus.CONFLICT,
            List.of("assert-1", "assert-2"),
            "ontology-v1",
            "contract-abc",
            0.75d,
            Map.of("role", "engineer", "senior", true),
            List.of("title"),
            "Alice works for Acme",
            "employment,acme",
            1.5d,
            List.of("chunk-1", "chunk-2"),
            List.of("docs/alice.md"),
            7L,
            T2,
            11L,
            false,
            true,
            true,
            List.of("doc-1")
        );

        store.save(detailed);
        RelationEdgeProjection loaded = store.find(WORKSPACE, detailed.edgeId()).orElseThrow();

        assertThat(loaded.validityWindows()).containsExactly(new TimeInterval(T0, T1, TimePrecision.DAY));
        assertThat(loaded.assertionIds()).containsExactly("assert-1", "assert-2");
        assertThat(loaded.attributes()).containsEntry("role", "engineer");
        assertThat(loaded.timeKinds()).containsExactlyInAnyOrder(TimeKind.STATE, TimeKind.EVENT);
        assertThat(loaded.status()).isEqualTo(EdgeStatus.CONFLICT);
        assertThat(loaded.sourceWatermark()).isEqualTo(11L);
        assertThat(loaded.documentScoped()).isTrue();
        assertThat(loaded.documentIds()).containsExactly("doc-1");
    }

    private static RelationEdgeProjection projection(
        String workspaceId,
        String relationType,
        Directionality directionality,
        String srcId,
        String tgtId,
        long sourceWatermark,
        long projectionVersion,
        Instant updatedAt
    ) {
        return new RelationEdgeProjection(
            FactIdentity.edgeId(workspaceId, relationType, directionality, srcId, tgtId),
            workspaceId,
            relationType,
            directionality,
            srcId,
            tgtId,
            List.of(new TimeInterval(T0, null, TimePrecision.DAY)),
            T0,
            null,
            TimeKind.STATE,
            Set.of(TimeKind.STATE),
            TimePrecision.DAY,
            false,
            EdgeStatus.ACTIVE,
            List.of("assert-1"),
            "ontology-v1",
            "contract-abc",
            0.9d,
            Map.of("role", "engineer"),
            List.of(),
            "edge",
            "keyword",
            1.0d,
            List.of("chunk-1"),
            List.of("docs/source.md"),
            projectionVersion,
            updatedAt,
            sourceWatermark,
            false,
            false,
            false,
            List.of()
        );
    }
}
