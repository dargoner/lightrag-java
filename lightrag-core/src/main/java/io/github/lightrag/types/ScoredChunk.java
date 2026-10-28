package io.github.lightrag.types;

import java.util.Objects;

public record ScoredChunk(
    String chunkId,
    Chunk chunk,
    double score,
    java.util.List<EdgeTemporalEvidence> edges,
    java.util.List<String> originChunkIds
) {
    public ScoredChunk(String chunkId, Chunk chunk, double score, java.util.List<EdgeTemporalEvidence> edges) {
        this(chunkId, chunk, score, edges, java.util.List.of());
    }

    public ScoredChunk(String chunkId, Chunk chunk, double score) {
        this(chunkId, chunk, score, java.util.List.of(), java.util.List.of());
    }

    public ScoredChunk {
        edges = edges == null ? java.util.List.of() : java.util.List.copyOf(edges);
        originChunkIds = originChunkIds == null
            ? java.util.List.of()
            : java.util.List.copyOf(new java.util.LinkedHashSet<>(originChunkIds));
        chunkId = requireNonBlank(chunkId, "chunkId");
        chunk = Objects.requireNonNull(chunk, "chunk");
        if (!chunk.id().equals(chunkId)) {
            throw new IllegalArgumentException("chunkId must match chunk.id");
        }
        if (!Double.isFinite(score)) {
            throw new IllegalArgumentException("score must be finite");
        }
    }

    /** The lineage a chunk must carry once it is selected directly by a strategy. */
    public ScoredChunk withOwnOrigin() {
        return originChunkIds.contains(chunkId)
            ? this
            : new ScoredChunk(chunkId, chunk, score, edges,
                java.util.stream.Stream.concat(originChunkIds.stream(), java.util.stream.Stream.of(chunkId)).toList());
    }

    private static String requireNonBlank(String value, String fieldName) {
        Objects.requireNonNull(value, fieldName);
        var normalized = value.strip();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return normalized;
    }
}
