package io.github.lightrag.storage.temporal;

import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.EdgeStatus;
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

class TemporalEdgeCodecTest {

    private static final String WORKSPACE = "ws-codec";
    private static final String EDGE_ID = "rel-0123456789abcdef0123456789abcdef";
    private static final Instant T0 = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant T1 = Instant.parse("2024-06-01T00:00:00Z");
    private static final Instant UPDATED = Instant.parse("2024-07-01T12:30:00Z");

    @Test
    void propertiesCoverEveryProjectionFieldAndRoundTrip() {
        RelationEdgeProjection projection = projection();

        Map<String, Object> properties = TemporalEdgeCodec.toProperties(projection);

        assertThat(properties.get(TemporalEdgeCodec.PROPERTY_EDGE_ID)).isEqualTo(EDGE_ID);
        assertThat(properties.get(TemporalEdgeCodec.PROPERTY_WORKSPACE_ID)).isEqualTo(WORKSPACE);
        assertThat(properties.get(TemporalEdgeCodec.PROPERTY_RELATION_TYPE)).isEqualTo("works_for");
        assertThat(properties.get(TemporalEdgeCodec.PROPERTY_DIRECTIONALITY)).isEqualTo("DIRECTED");
        assertThat(properties.get(TemporalEdgeCodec.PROPERTY_PROJECTION_VERSION)).isEqualTo(7L);
        assertThat(properties.get(TemporalEdgeCodec.PROPERTY_SOURCE_WATERMARK)).isEqualTo(11L);
        assertThat(properties.get(TemporalEdgeCodec.PROPERTY_TOMBSTONE)).isEqualTo(false);
        assertThat(properties.get(TemporalEdgeCodec.PROPERTY_UPDATED_AT_MS)).isEqualTo(UPDATED.toEpochMilli());
        // List/map fields are deterministic JSON strings so every graph dialect can store them.
        assertThat(properties.get(TemporalEdgeCodec.PROPERTY_VALIDITY_WINDOWS)).isInstanceOf(String.class);
        assertThat(properties.get(TemporalEdgeCodec.PROPERTY_ASSERTION_IDS)).isInstanceOf(String.class);
        assertThat(properties.get(TemporalEdgeCodec.PROPERTY_ATTRIBUTES)).isInstanceOf(String.class);

        assertThat(TemporalEdgeCodec.fromProperties(properties)).isEqualTo(projection);
    }

    @Test
    void jsonFormRoundTripsAndDecodesAnExplicitTombstoneAsNull() {
        RelationEdgeProjection projection = projection();

        String json = TemporalEdgeCodec.toJson(projection);

        assertThat(TemporalEdgeCodec.fromJson(json)).isEqualTo(projection);
        assertThat(TemporalEdgeCodec.fromJson(TemporalEdgeCodec.toJson(
            new RelationEdgeProjection(
                EDGE_ID, WORKSPACE, "works_for", Directionality.DIRECTED, "person:alice", "org:acme",
                List.of(new TimeInterval(T0, null, TimePrecision.DAY)), T0, null, TimeKind.STATE,
                Set.of(TimeKind.STATE), TimePrecision.DAY, false, EdgeStatus.ACTIVE, List.of("assert-1"),
                "ontology-v1", "contract-abc", 0.9d, Map.of("role", "engineer"), List.of(), "edge",
                "keyword", 1.0d, List.of("chunk-1"), List.of("docs/source.md"), 7L, UPDATED, 11L,
                true, false, false, List.of())))).isNull();
    }

    @Test
    void tombstonePropertiesRetainOnlyTheFencingKey() {
        Map<String, Object> properties =
            TemporalEdgeCodec.tombstoneProperties(WORKSPACE, EDGE_ID, 11L, 8L, UPDATED);

        assertThat(properties)
            .containsEntry(TemporalEdgeCodec.PROPERTY_EDGE_ID, EDGE_ID)
            .containsEntry(TemporalEdgeCodec.PROPERTY_WORKSPACE_ID, WORKSPACE)
            .containsEntry(TemporalEdgeCodec.PROPERTY_SOURCE_WATERMARK, 11L)
            .containsEntry(TemporalEdgeCodec.PROPERTY_PROJECTION_VERSION, 8L)
            .containsEntry(TemporalEdgeCodec.PROPERTY_TOMBSTONE, true);
        assertThat(properties).doesNotContainKeys(
            TemporalEdgeCodec.PROPERTY_SRC_ID,
            TemporalEdgeCodec.PROPERTY_TGT_ID,
            TemporalEdgeCodec.PROPERTY_RELATION_TYPE
        );
        assertThat(TemporalEdgeCodec.fromProperties(properties)).isNull();

        StoredProjection stored = StoredProjection.fromProperties(WORKSPACE, properties);
        assertThat(stored.tombstone()).isTrue();
        assertThat(stored.edgeId()).isEqualTo(EDGE_ID);
        assertThat(stored.key()).isEqualTo(new ProjectionVersionKey(11L, 8L));
    }

    @Test
    void scopedIdsSeparateWorkspaces() {
        assertThat(TemporalEdgeCodec.scopedId("ws-a", EDGE_ID))
            .isNotEqualTo(TemporalEdgeCodec.scopedId("ws-b", EDGE_ID))
            .startsWith("ws-a");
    }

    @Test
    void projectionVersionKeyComparesWatermarkFirstThenVersion() {
        ProjectionVersionKey base = new ProjectionVersionKey(10L, 5L);

        assertThat(new ProjectionVersionKey(10L, 6L).isNewerThan(base)).isTrue();
        assertThat(new ProjectionVersionKey(11L, 0L).isNewerThan(base)).isTrue();
        assertThat(new ProjectionVersionKey(9L, Long.MAX_VALUE).isNewerThan(base)).isFalse();
        assertThat(new ProjectionVersionKey(10L, 5L).isNewerThan(base)).isFalse();
        assertThat(base.compareTo(new ProjectionVersionKey(10L, 6L))).isNegative();
    }

    private static RelationEdgeProjection projection() {
        return new RelationEdgeProjection(
            EDGE_ID,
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
            Map.of("role", "engineer", "senior", true, "years", 5),
            List.of("title"),
            "Alice works for Acme",
            "employment,acme",
            1.5d,
            List.of("chunk-1", "chunk-2"),
            List.of("docs/alice.md"),
            7L,
            UPDATED,
            11L,
            false,
            true,
            true,
            List.of("doc-1")
        );
    }
}
