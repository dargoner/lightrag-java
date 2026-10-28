package io.github.lightrag.indexing.refinement;

import io.github.lightrag.ontology.AttributeValues;
import io.github.lightrag.types.ExtractedEntity;
import io.github.lightrag.types.ExtractedRelation;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

public final class DefaultAttributionResolver implements AttributionResolver {
    private final boolean allowDeterministicFallback;

    public DefaultAttributionResolver(boolean allowDeterministicFallback) {
        this.allowDeterministicFallback = allowDeterministicFallback;
    }

    @Override
    public List<ChunkExtractionPatch> distribute(RefinedWindowExtraction refinedWindow, RefinementWindow window) {
        Objects.requireNonNull(refinedWindow, "refinedWindow");
        Objects.requireNonNull(window, "window");

        var patches = new LinkedHashMap<String, MutableChunkPatch>();
        for (var chunk : window.chunks()) {
            patches.put(chunk.id(), new MutableChunkPatch(chunk.id()));
        }
        var chunksById = new LinkedHashMap<String, io.github.lightrag.types.Chunk>();
        for (var chunk : window.chunks()) {
            chunksById.put(chunk.id(), chunk);
        }

        for (var entityPatch : refinedWindow.entityPatches()) {
            distributeEntityPatch(entityPatch, patches);
        }
        for (var relationPatch : refinedWindow.relationPatches()) {
            distributeRelationPatch(relationPatch, patches, window, chunksById);
        }

        return patches.values().stream()
            .filter(MutableChunkPatch::hasContent)
            .map(MutableChunkPatch::toPatch)
            .toList();
    }

    private void distributeEntityPatch(
        RefinedEntityPatch entityPatch,
        LinkedHashMap<String, MutableChunkPatch> patches
    ) {
        var targetChunkIds = entityPatch.supportingChunkIds();
        if (targetChunkIds.isEmpty() && !allowDeterministicFallback) {
            return;
        }
        for (var chunkId : targetChunkIds) {
            var patch = patches.get(chunkId);
            if (patch != null) {
                patch.addEntity(entityPatch.entity());
            }
        }
    }

    private void distributeRelationPatch(
        RefinedRelationPatch relationPatch,
        LinkedHashMap<String, MutableChunkPatch> patches,
        RefinementWindow window,
        Map<String, io.github.lightrag.types.Chunk> chunksById
    ) {
        var targetChunkIds = relationPatch.supportingChunkIds();
        if (targetChunkIds.isEmpty() || targetChunkIds.stream().noneMatch(patches::containsKey)) {
            if (!allowDeterministicFallback) {
                return;
            }
            targetChunkIds = fallbackRelationChunkIds(relationPatch.relation(), window);
        }
        for (var chunkId : targetChunkIds) {
            var patch = patches.get(chunkId);
            if (patch != null) {
                var chunk = chunksById.get(chunkId);
                patch.addRelation(localize(relationPatch.relation(), chunk == null ? null : chunk.text()));
            }
        }
    }

    /**
     * Re-proves a window-level relation against one attributed chunk. Window coordinates are never
     * reused: each quote must occur exactly once in this chunk, and the proof is the hash of this
     * chunk's text. Unprovable evidence is dropped so the assertion stays UNKNOWN (or is rejected
     * by a REQUIRED contract), instead of inheriting another chunk's window.
     */
    static ExtractedRelation localize(ExtractedRelation relation, String chunkText) {
        String hash = io.github.lightrag.temporal.SourceTextProof.sha256(chunkText);
        if (chunkText == null) {
            return withoutTemporalEvidence(relation, hash);
        }
        boolean declared = relation.validFromQuote() != null
            || relation.validToQuote() != null
            || relation.evidenceQuote() != null;
        String fromQuote = uniqueQuote(chunkText, relation.validFromQuote());
        String toQuote = uniqueQuote(chunkText, relation.validToQuote());
        String evidenceQuote = uniqueQuote(chunkText, relation.evidenceQuote());
        if (declared && fromQuote == null && toQuote == null && evidenceQuote == null) {
            return withoutTemporalEvidence(relation, hash);
        }
        return new ExtractedRelation(
            relation.sourceEntityName(),
            relation.targetEntityName(),
            relation.keywords(),
            relation.description(),
            relation.weight(),
            relation.attributes(),
            relation.validFromText(),
            relation.validToText(),
            fromQuote,
            toQuote,
            evidenceQuote,
            null,
            hash
        );
    }

    private static ExtractedRelation withoutTemporalEvidence(ExtractedRelation relation, String hash) {
        return new ExtractedRelation(
            relation.sourceEntityName(),
            relation.targetEntityName(),
            relation.keywords(),
            relation.description(),
            relation.weight(),
            relation.attributes(),
            null, null, null, null, null, null, hash
        );
    }

    private static String uniqueQuote(String text, String quote) {
        if (quote == null || quote.isBlank()) {
            return null;
        }
        int first = text.indexOf(quote);
        return first >= 0 && text.indexOf(quote, first + 1) < 0 ? quote : null;
    }

    private static List<String> fallbackRelationChunkIds(ExtractedRelation relation, RefinementWindow window) {
        var normalizedSource = normalizeChunkText(relation.sourceEntityName());
        var normalizedTarget = normalizeChunkText(relation.targetEntityName());
        var normalizedDescription = normalizeChunkText(relation.description());
        var matchedChunkIds = new LinkedHashSet<String>();
        for (var chunk : window.chunks()) {
            var normalizedChunk = normalizeChunkText(chunk.text());
            if (!normalizedChunk.contains(normalizedSource) || !normalizedChunk.contains(normalizedTarget)) {
                continue;
            }
            if (!normalizedDescription.isEmpty() && !normalizedChunk.contains(normalizedDescription)) {
                continue;
            }
            matchedChunkIds.add(chunk.id());
        }
        return List.copyOf(matchedChunkIds);
    }

    private static final class MutableChunkPatch {
        private final String chunkId;
        private final LinkedHashMap<String, ExtractedEntity> entities = new LinkedHashMap<>();
        private final LinkedHashMap<String, ExtractedRelation> relations = new LinkedHashMap<>();

        private MutableChunkPatch(String chunkId) {
            this.chunkId = chunkId;
        }

        private void addEntity(ExtractedEntity entity) {
            entities.merge(normalize(entity.name()), entity, DefaultAttributionResolver::mergeEntity);
        }

        private void addRelation(ExtractedRelation relation) {
            relations.merge(relationKey(relation), relation, DefaultAttributionResolver::mergeRelation);
        }

        private boolean hasContent() {
            return !entities.isEmpty() || !relations.isEmpty();
        }

        private ChunkExtractionPatch toPatch() {
            return new ChunkExtractionPatch(chunkId, List.copyOf(entities.values()), List.copyOf(relations.values()));
        }
    }

    private static ExtractedEntity mergeEntity(ExtractedEntity first, ExtractedEntity incoming) {
        return new ExtractedEntity(
            first.name(),
            first.type(),
            first.description(),
            first.aliases(),
            AttributeValues.merge(first.attributes(), incoming.attributes())
        );
    }

    private static ExtractedRelation mergeRelation(ExtractedRelation first, ExtractedRelation incoming) {
        return new ExtractedRelation(
            first.sourceEntityName(),
            first.targetEntityName(),
            first.keywords(),
            first.description(),
            first.weight(),
            AttributeValues.merge(first.attributes(), incoming.attributes())
        ).withMergedTemporalEvidence(first, incoming);
    }

    private static String normalize(String value) {
        return Objects.requireNonNull(value, "value").strip().toLowerCase(Locale.ROOT);
    }

    private static String normalizeChunkText(String value) {
        return normalize(value).replaceAll("\\s+", " ");
    }

    private static String relationKey(ExtractedRelation relation) {
        var left = normalize(relation.sourceEntityName());
        var right = normalize(relation.targetEntityName());
        var first = left.compareTo(right) <= 0 ? left : right;
        var second = left.compareTo(right) <= 0 ? right : left;
        return first
            + "\u0000"
            + second
            + "\u0000"
            + canonicalKeywords(relation.keywords());
    }

    private static String canonicalKeywords(String value) {
        var keywords = new java.util.TreeSet<String>();
        for (var rawKeyword : Objects.requireNonNull(value, "value").split(",")) {
            var normalized = normalize(rawKeyword).replaceAll("[\\s_-]+", "_");
            if (!normalized.isEmpty()) {
                keywords.add(normalized);
            }
        }
        return String.join(", ", keywords);
    }
}
