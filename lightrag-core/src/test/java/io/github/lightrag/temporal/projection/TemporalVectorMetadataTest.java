package io.github.lightrag.temporal.projection;

import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.EdgeStatus;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class TemporalVectorMetadataTest {

    private static final Instant FROM = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant TO = Instant.parse("2024-12-31T23:59:59Z");

    @Test
    void edgeMetadataCarriesTemporalAndFenceFields() {
        Map<String, Object> metadata = TemporalVectorMetadata.edgeMetadata(projection(TO), "text-embedding-v3");

        assertThat(metadata)
            .containsEntry("workspaceId", "ws-1")
            .containsEntry("edgeId", "edge-1")
            .doesNotContainKey("assertionId")
            .containsEntry("relationType", "works_for")
            .containsEntry("status", "ACTIVE")
            .containsEntry("timeKind", "STATE")
            .containsEntry("validFromMs", FROM.toEpochMilli())
            .containsEntry("validToMs", TO.toEpochMilli())
            .containsEntry("timeUnknown", false)
            .containsEntry("ontologyVersion", "v2")
            .containsEntry("contractHash", "hash")
            .containsEntry("documentScoped", true)
            .containsEntry("documentIds", List.of("doc-1"))
            .containsEntry("sourceChunkIds", List.of("chunk-1"))
            .containsEntry("embeddingModelVersion", "text-embedding-v3")
            .containsEntry("sourceWatermark", 42L)
            .containsEntry("projectionVersion", 7L)
            .containsEntry("tombstone", false)
            .doesNotContainKey("documentStatus");
    }

    @Test
    void openEndedValidityOmitsValidTo() {
        Map<String, Object> metadata = TemporalVectorMetadata.edgeMetadata(projection(null), "model");

        assertThat(metadata).containsEntry("validFromMs", FROM.toEpochMilli());
        assertThat(metadata).doesNotContainKey("validToMs");
    }

    @Test
    void assertionMetadataOverridesAssertionId() {
        Map<String, Object> metadata = TemporalVectorMetadata.edgeMetadata(projection(null), "fact-99", "model");

        assertThat(metadata).containsEntry("assertionId", "fact-99");
    }

    @Test
    void preFilterDropsTransactionalStatusForHistoricalQueries() {
        Map<String, Object> metadata = TemporalVectorMetadata.edgeMetadata(projection(null), "model");

        Map<String, Object> current = TemporalVectorMetadata.preFilterFields(metadata, true);
        Map<String, Object> historical = TemporalVectorMetadata.preFilterFields(metadata, false);

        assertThat(current).containsEntry("status", "ACTIVE");
        assertThat(historical).doesNotContainKey("status");
        assertThat(historical)
            .containsEntry("relationType", "works_for")
            .containsEntry("ontologyVersion", "v2")
            .containsEntry("contractHash", "hash")
            .containsEntry("timeKind", "STATE")
            .doesNotContainKeys("documentIds", "sourceChunkIds", "assertionId", "documentStatus");
    }

    private static RelationEdgeProjection projection(Instant validTo) {
        return new RelationEdgeProjection(
            "edge-1",
            "ws-1",
            "works_for",
            Directionality.DIRECTED,
            "alice",
            "acme",
            List.of(),
            FROM,
            validTo,
            TimeKind.STATE,
            Set.of(TimeKind.STATE),
            TimePrecision.DAY,
            false,
            EdgeStatus.ACTIVE,
            List.of("fact-1"),
            "v2",
            "hash",
            0.9d,
            Map.of(),
            List.of(),
            "alice works for acme",
            "employment",
            1.0d,
            List.of("chunk-1"),
            List.of("doc-1.md"),
            7L,
            Instant.parse("2024-06-01T00:00:00Z"),
            42L,
            false,
            false,
            true,
            List.of("doc-1")
        );
    }
}
