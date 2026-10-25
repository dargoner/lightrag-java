package io.github.lightrag.storage.nebula;

import com.vesoft.nebula.client.graph.SessionPool;
import com.vesoft.nebula.client.graph.data.ResultSet;
import io.github.lightrag.support.NebulaTestContainers;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.EdgeStatus;
import io.github.lightrag.temporal.ProjectionIncident;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Live NebulaGraph checks for the predicate-level physical mirror: two distinct predicates between
 * the same endpoints must keep two {@code temporal_relation} edges, which requires a non-zero rank.
 */
class NebulaTemporalProjectionStoreTest {

    private static final NebulaTestContainers.Cluster CLUSTER = NebulaTestContainers.shared();
    private static final String SPACE = "lightrag_temporal_rank";
    private static final String WORKSPACE = "ws-temporal-rank";
    private static final String SRC = "alice";
    private static final String TGT = "acme";

    @Test
    void distinctPredicatesBetweenIdenticalEndpointsKeepSeparatePhysicalEdges() {
        try (var graph = new NebulaGraphStore(config(), WORKSPACE)) {
            var store = graph.temporalRelationProjectionStore();
            store.save(projection(WORKSPACE, "edge-a", 1L, 10L));
            store.save(projection(WORKSPACE, "edge-b", 1L, 10L));

            assertThat(store.findAll(WORKSPACE))
                .extracting(RelationEdgeProjection::edgeId)
                .containsExactlyInAnyOrder("edge-a", "edge-b");
            assertThat(physicalEdgeIds()).containsExactlyInAnyOrder("edge-a", "edge-b");

            store.delete(WORKSPACE, "edge-a", 2L, Instant.now());

            assertThat(store.find(WORKSPACE, "edge-a")).isEmpty();
            assertThat(store.find(WORKSPACE, "edge-b")).isPresent();
            assertThat(physicalEdgeIds()).containsExactly("edge-b");
        }
    }

    @Test
    void rebuiltPredicateReplacesOnlyItsOwnPhysicalEdge() {
        var workspace = WORKSPACE + "-" + UUID.randomUUID().toString().substring(0, 8);
        try (var graph = new NebulaGraphStore(config(), workspace)) {
            var store = graph.temporalRelationProjectionStore();
            store.save(projection(workspace, "edge-a", 1L, 10L));
            store.save(projection(workspace, "edge-b", 1L, 10L));
            store.save(projection(workspace, "edge-a", 2L, 11L));

            assertThat(physicalEdgeIds(workspace)).containsExactlyInAnyOrder("edge-a", "edge-b");
            assertThat(store.find(workspace, "edge-a").orElseThrow().projectionVersion()).isEqualTo(2L);
        }
    }

    @Test
    void aValidatedIncidentClearsEveryObservationItCovers() {
        var workspace = WORKSPACE + "-" + UUID.randomUUID().toString().substring(0, 8);
        try (var graph = new NebulaGraphStore(config(), workspace)) {
            var store = graph.temporalRelationProjectionStore();
            Instant t0 = Instant.parse("2026-10-24T00:00:00Z");

            // Descending fences in observation order: the merged token keeps the latest observation
            // time so the clear covers both records, but its fence must stay the greatest observed
            // one, otherwise a snapshot marker could restore below the tombstone already reached.
            store.recordProjectionIncident(
                workspace, "edge-descending", ProjectionIncident.Reason.LEASE_LOST, 100L, 10L, t0);
            store.recordProjectionIncident(
                workspace, "edge-descending", ProjectionIncident.Reason.LEASE_LOST, 10L, 3L,
                t0.plusSeconds(5));

            ProjectionIncident descending = store.projectionIncidents(workspace).get(0);
            assertThat(descending.sourceWatermark()).isEqualTo(100L);
            assertThat(descending.projectionVersion()).isEqualTo(10L);
            assertThat(descending.recordedAt()).isEqualTo(t0.plusSeconds(5));
            assertThat(store.clearProjectionIncident(workspace, "edge-descending", descending)).isTrue();
            assertThat(store.hasProjectionIncident(workspace, "edge-descending")).isFalse();

            // Mixed reasons keep LEASE_LOST and the latest observation time.
            store.recordProjectionIncident(
                workspace, "edge-mixed", ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL, 5L, 1L, t0);
            store.recordProjectionIncident(
                workspace, "edge-mixed", ProjectionIncident.Reason.LEASE_LOST, 7L, 2L,
                t0.plusSeconds(3));
            store.recordProjectionIncident(
                workspace, "edge-mixed", ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL, 9L, 4L,
                t0.plusSeconds(9));

            ProjectionIncident mixed = store.projectionIncidents(workspace).get(0);
            assertThat(mixed.reason()).isEqualTo(ProjectionIncident.Reason.LEASE_LOST);
            assertThat(mixed.sourceWatermark()).isEqualTo(9L);
            assertThat(mixed.projectionVersion()).isEqualTo(4L);
            assertThat(mixed.recordedAt()).isEqualTo(t0.plusSeconds(9));
            assertThat(store.clearProjectionIncident(workspace, "edge-mixed", mixed)).isTrue();
            assertThat(store.hasProjectionIncident(workspace, "edge-mixed")).isFalse();
        }
    }

    private static List<String> physicalEdgeIds() {
        return physicalEdgeIds(WORKSPACE);
    }

    private static List<String> physicalEdgeIds(String workspace) {
        SessionPool pool = NebulaSupport.openSessionPool(config());
        try {
            ResultSet result = pool.execute(
                "MATCH (a)-[e:" + NebulaTemporalProjectionStore.RELATION_TYPE + "]->(b)"
                    + " WHERE e.workspace_id == " + NebulaSupport.quoted(workspace)
                    + " RETURN e.edge_id AS edge_id;"
            );
            if (result == null || !result.isSucceeded()) {
                throw new IllegalStateException(
                    "physical edge lookup failed: " + NebulaSupport.errorText(result));
            }
            List<String> ids = new ArrayList<>();
            for (var index = 0; index < result.rowsSize(); index++) {
                ids.add(NebulaSupport.string(
                    result.rowValues(index).get("edge_id"), "physical edge id"));
            }
            return ids;
        } catch (Exception exception) {
            throw new IllegalStateException("physical edge lookup failed", exception);
        } finally {
            pool.close();
        }
    }

    private static NebulaGraphConfig config() {
        return new NebulaGraphConfig(
            CLUSTER.host(),
            CLUSTER.port(),
            NebulaGraphConfig.DEFAULT_USERNAME,
            NebulaGraphConfig.DEFAULT_PASSWORD,
            SPACE,
            1,
            1
        );
    }

    private static RelationEdgeProjection projection(
        String workspace,
        String edgeId,
        long version,
        long watermark
    ) {
        return new RelationEdgeProjection(
            edgeId,
            workspace,
            "works_for",
            Directionality.DIRECTED,
            SRC,
            TGT,
            List.of(),
            null,
            null,
            TimeKind.STATE,
            Set.of(TimeKind.STATE),
            TimePrecision.UNKNOWN,
            false,
            EdgeStatus.ACTIVE,
            List.of(),
            "ont-v1",
            "contract-1",
            0.9d,
            Map.of(),
            List.of(),
            "alice works for acme",
            "employment",
            1.0d,
            List.of(),
            List.of(),
            version,
            Instant.parse("2024-04-01T00:00:00Z"),
            watermark,
            false,
            false,
            false,
            List.of()
        );
    }
}
