package io.github.lightrag.indexing.refinement;

import io.github.lightrag.temporal.SourceTextProof;
import io.github.lightrag.types.Chunk;
import io.github.lightrag.types.ExtractedRelation;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DefaultAttributionResolverTest {
    @Test
    void distributesRelationPatchToAllSupportingChunks() {
        var resolver = new DefaultAttributionResolver(false);
        var window = window(
            "doc-1",
            chunk("chunk-1", "订单系统依赖"),
            chunk("chunk-2", "PostgreSQL 事务")
        );
        var refined = new RefinedWindowExtraction(
            List.of(),
            List.of(new RefinedRelationPatch(
                new ExtractedRelation("订单系统", "PostgreSQL", "依赖", "订单系统依赖 PostgreSQL 进行事务存储", 1.0d),
                List.of("chunk-1", "chunk-2")
            )),
            List.of(),
            true
        );

        var patches = resolver.distribute(refined, window);

        assertThat(patches).hasSize(2);
        assertThat(patches).extracting(ChunkExtractionPatch::chunkId).containsExactly("chunk-1", "chunk-2");
    }

    @Test
    void keepsPatchedRelationOnEachTargetChunk() {
        var resolver = new DefaultAttributionResolver(false);
        var window = window(
            "doc-1",
            chunk("chunk-1", "订单系统依赖"),
            chunk("chunk-2", "PostgreSQL 事务")
        );
        var refined = new RefinedWindowExtraction(
            List.of(),
            List.of(new RefinedRelationPatch(
                new ExtractedRelation("订单系统", "PostgreSQL", "依赖", "订单系统依赖 PostgreSQL 进行事务存储", 1.0d),
                List.of("chunk-1", "chunk-2")
            )),
            List.of(),
            true
        );

        var patches = resolver.distribute(refined, window);

        var textByChunk = Map.of("chunk-1", "订单系统依赖", "chunk-2", "PostgreSQL 事务");
        assertThat(patches).allSatisfy(patch -> assertThat(patch.relations()).containsExactly(
            new ExtractedRelation("订单系统", "PostgreSQL", "依赖", "订单系统依赖 PostgreSQL 进行事务存储", 1.0d)
                .withSourceTextSha256(SourceTextProof.sha256(textByChunk.get(patch.chunkId())))
        ));
    }

    @Test
    void reLocalizesEvidencePerChunkAndDropsQuotesThatAreNotUniqueThere() {
        var resolver = new DefaultAttributionResolver(false);
        var window = window(
            "doc-1",
            chunk("chunk-1", "发布发生于 2024-01-02 生效"),
            chunk("chunk-2", "仅在 2024-01-03 提及"),
            chunk("chunk-3", "2024-01-02 与 2024-01-02 重复出现")
        );
        var refined = new RefinedWindowExtraction(
            List.of(),
            List.of(new RefinedRelationPatch(
                new ExtractedRelation(
                    "订单系统", "PostgreSQL", "依赖", "依赖关系", 1.0d, Map.of(),
                    "2024-01-02", null, "2024-01-02", null, "2024-01-02", null
                ),
                List.of("chunk-1", "chunk-2", "chunk-3")
            )),
            List.of(),
            true
        );

        var patches = resolver.distribute(refined, window);

        assertThat(patches).hasSize(3);
        assertThat(patches).allSatisfy(patch -> {
            ExtractedRelation relation = patch.relations().get(0);
            String text = switch (patch.chunkId()) {
                case "chunk-1" -> "发布发生于 2024-01-02 生效";
                case "chunk-2" -> "仅在 2024-01-03 提及";
                default -> "2024-01-02 与 2024-01-02 重复出现";
            };
            assertThat(relation.sourceTextSha256()).isEqualTo(SourceTextProof.sha256(text));
            if (patch.chunkId().equals("chunk-1")) {
                assertThat(relation.validFromText()).isEqualTo("2024-01-02");
                assertThat(relation.validFromQuote()).isEqualTo("2024-01-02");
                assertThat(relation.evidenceQuote()).isEqualTo("2024-01-02");
            } else {
                assertThat(relation.validFromText()).isNull();
                assertThat(relation.validFromQuote()).isNull();
                assertThat(relation.evidenceQuote()).isNull();
            }
        });
    }

    @Test
    void doesNotFallbackWhenSupportingChunkIdsDoNotMatchWindow() {
        var resolver = new DefaultAttributionResolver(false);
        var window = window("doc-1", chunk("chunk-1", "订单系统依赖"));
        var refined = new RefinedWindowExtraction(
            List.of(),
            List.of(new RefinedRelationPatch(
                new ExtractedRelation("订单系统", "PostgreSQL", "依赖", "订单系统依赖 PostgreSQL", 1.0d),
                List.of("chunk-9")
            )),
            List.of(),
            true
        );

        assertThat(resolver.distribute(refined, window)).isEmpty();
    }

    @Test
    void fallsBackToDeterministicChunkMatchWhenEnabled() {
        var resolver = new DefaultAttributionResolver(true);
        var window = window("doc-1", chunk("chunk-1", "订单系统依赖 PostgreSQL 进行事务存储"));
        var refined = new RefinedWindowExtraction(
            List.of(),
            List.of(new RefinedRelationPatch(
                new ExtractedRelation("订单系统", "PostgreSQL", "依赖", "订单系统依赖 PostgreSQL 进行事务存储", 1.0d),
                List.of()
            )),
            List.of(),
            true
        );

        assertThat(resolver.distribute(refined, window))
            .extracting(ChunkExtractionPatch::chunkId)
            .containsExactly("chunk-1");
    }

    private static RefinementWindow window(String documentId, Chunk... chunks) {
        return new RefinementWindow(documentId, List.of(chunks), 0, RefinementScope.ADJACENT, 16);
    }

    private static Chunk chunk(String chunkId, String text) {
        return new Chunk(chunkId, "doc-1", text, text.length(), 0, Map.of());
    }
}
