package io.github.lightrag.storage;

import java.util.Map;
import java.util.Objects;

/**
 * One edge or assertion vector write. Deletions are tombstones that keep the version key so a
 * late, older upsert cannot resurrect the record.
 */
public record VectorProjectionRecord(
    String recordId,
    String edgeId,
    String assertionId,
    Map<String, Object> metadata,
    float[] embedding,
    boolean tombstone
) {
    public VectorProjectionRecord {
        recordId = requireNonBlank(recordId, "recordId");
        edgeId = blankToNull(edgeId);
        assertionId = blankToNull(assertionId);
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        embedding = embedding == null ? new float[0] : embedding.clone();
        if (!tombstone && embedding.length == 0) {
            throw new IllegalArgumentException("embedding must not be empty for a live vector record");
        }
    }

    @Override
    public float[] embedding() {
        return embedding.clone();
    }

    private static String requireNonBlank(String value, String field) {
        Objects.requireNonNull(value, field);
        var stripped = value.strip();
        if (stripped.isEmpty()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return stripped;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
