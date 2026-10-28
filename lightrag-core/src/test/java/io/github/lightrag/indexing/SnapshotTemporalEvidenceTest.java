package io.github.lightrag.indexing;

import io.github.lightrag.api.ChunkExtractStatus;
import io.github.lightrag.storage.DocumentGraphSnapshotStore;
import io.github.lightrag.storage.postgres.JdbcJsonCodec;
import io.github.lightrag.types.Span;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SnapshotTemporalEvidenceTest {
    @Test
    void snapshotJsonAndMaterializationRetainDatesQuotesOffsetsAndOriginalText() {
        String text = "A owns B since 2024-01-02.";
        var row = new DocumentGraphSnapshotStore.ExtractedRelationRecord("A", "B", "owns", "ownership", 1.0d,
            Map.of(), "2024-01-02", null, "2024-01-02", null, text, new Span(0, text.length()));
        var restored = JdbcJsonCodec.readExtractedRelationRecordList(JdbcJsonCodec.writeExtractedRelationRecordList(List.of(row)));
        assertThat(restored).containsExactly(row);
        var snapshot = new DocumentGraphSnapshotStore.ChunkGraphSnapshot("doc", "chunk", 0, "hash",
            ChunkExtractStatus.SUCCEEDED, List.of(), restored, Instant.now(), null);
        var chunk = GraphMaterializationPipeline.toChunkExtractions(List.of(snapshot), Map.of(), Map.of("chunk", text)).get(0);
        assertThat(chunk.sourceText()).isEqualTo(text);
        assertThat(chunk.extraction().relations().get(0).validFromText()).isEqualTo("2024-01-02");
        assertThat(chunk.extraction().relations().get(0).sourceSpan()).isEqualTo(row.sourceSpan());
    }

    @Test
    void sourceTextProofRoundTripsAndLegacyRowsStayNull() {
        String text = "A owns B since 2024-01-02.";
        String proof = io.github.lightrag.temporal.SourceTextProof.sha256(text);
        var row = new DocumentGraphSnapshotStore.ExtractedRelationRecord("A", "B", "owns", "ownership", 1.0d,
            Map.of(), "2024-01-02", null, "2024-01-02", null, text, new Span(0, text.length()), proof);
        var restored = JdbcJsonCodec.readExtractedRelationRecordList(
            JdbcJsonCodec.writeExtractedRelationRecordList(List.of(row)));
        assertThat(restored).containsExactly(row);
        assertThat(restored.get(0).sourceTextSha256()).isEqualTo(proof);

        var legacy = new DocumentGraphSnapshotStore.ExtractedRelationRecord("A", "B", "owns", "ownership", 1.0d,
            Map.of(), "2024-01-02", null, "2024-01-02", null, text, new Span(0, text.length()));
        assertThat(legacy.sourceTextSha256()).isNull();
        assertThat(JdbcJsonCodec.writeExtractedRelationRecordList(List.of(legacy)))
            .doesNotContain("sourceTextSha256");
    }

    @Test
    void oldSnapshotWithoutTemporalFieldsStillDeserializes() {
        var rows = JdbcJsonCodec.readExtractedRelationRecordList("""
            [{"sourceEntityName":"A","targetEntityName":"B","keywords":"owns",
              "description":"ownership","weight":1.0}]
            """);
        assertThat(rows.get(0).validFromText()).isNull();
        assertThat(rows.get(0).evidenceQuote()).isNull();
    }
}
