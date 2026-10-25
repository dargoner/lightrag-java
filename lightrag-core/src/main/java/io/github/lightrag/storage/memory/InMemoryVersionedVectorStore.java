package io.github.lightrag.storage.memory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lightrag.storage.HybridVectorStore;
import io.github.lightrag.storage.VectorProjectionRecord;
import io.github.lightrag.storage.VectorStore;
import io.github.lightrag.storage.VectorVersionKey;
import io.github.lightrag.storage.VersionedVectorStore;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Reference conditional-write store over any {@link VectorStore}. The version map lives beside
 * the vectors and is workspace/namespace scoped.
 */
public final class InMemoryVersionedVectorStore implements VersionedVectorStore {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final VectorStore target;
    private final Map<String, VectorVersionKey> versions = new HashMap<>();

    public InMemoryVersionedVectorStore(VectorStore target) {
        this.target = Objects.requireNonNull(target, "target");
    }

    @Override
    public synchronized int saveIfNewer(
        String workspaceId,
        String namespace,
        List<VectorProjectionRecord> records,
        VectorVersionKey key
    ) {
        var workspace = requireNonBlank(workspaceId, "workspaceId");
        var targetNamespace = requireNonBlank(namespace, "namespace");
        Objects.requireNonNull(records, "records");
        var versionKey = Objects.requireNonNull(key, "key");
        int accepted = 0;
        for (var record : records) {
            var normalized = Objects.requireNonNull(record, "record");
            var mapKey = mapKey(workspace, targetNamespace, normalized.recordId());
            var current = versions.get(mapKey);
            if (current != null && current.compareTo(versionKey) >= 0) {
                continue;
            }
            if (normalized.tombstone()) {
                target.deleteIds(targetNamespace, List.of(normalized.recordId()));
            } else {
                saveLive(targetNamespace, normalized);
            }
            versions.put(mapKey, versionKey);
            accepted++;
        }
        return accepted;
    }

    /** Fence keys belong to the same atomic unit as the vectors, so rollbacks must restore them. */
    public synchronized Map<String, VectorVersionKey> snapshotVersions() {
        return Map.copyOf(versions);
    }

    public synchronized void restoreVersions(Map<String, VectorVersionKey> snapshot) {
        versions.clear();
        versions.putAll(Objects.requireNonNull(snapshot, "snapshot"));
    }

    @Override
    public synchronized Optional<VectorVersionKey> storedVersion(
        String workspaceId,
        String namespace,
        String recordId
    ) {
        var workspace = requireNonBlank(workspaceId, "workspaceId");
        var targetNamespace = requireNonBlank(namespace, "namespace");
        var id = requireNonBlank(recordId, "recordId");
        return Optional.ofNullable(versions.get(mapKey(workspace, targetNamespace, id)));
    }

    private void saveLive(String namespace, VectorProjectionRecord record) {
        if (target instanceof HybridVectorStore hybrid) {
            hybrid.saveAllEnriched(namespace, List.of(new HybridVectorStore.EnrichedVectorRecord(
                record.recordId(),
                toDoubles(record.embedding()),
                "",
                List.of(),
                "",
                "",
                "",
                "",
                "",
                "",
                "",
                "",
                "",
                "",
                true,
                toWireMetadata(record.metadata())
            )));
            return;
        }
        target.saveAll(
            namespace,
            List.of(new VectorStore.VectorRecord(record.recordId(), toDoubles(record.embedding())))
        );
    }

    /**
     * Enriched records carry {@code Map<String, String>}; structured values (ids, source chunks)
     * are JSON encoded so they stay unambiguous when read back.
     */
    private static Map<String, String> toWireMetadata(Map<String, Object> metadata) {
        Map<String, String> wire = new LinkedHashMap<>();
        for (var entry : metadata.entrySet()) {
            var value = entry.getValue();
            if (value == null) {
                continue;
            }
            wire.put(entry.getKey(), value instanceof Collection<?> || value instanceof Map<?, ?>
                ? json(value)
                : String.valueOf(value));
        }
        return Map.copyOf(wire);
    }

    private static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("vector metadata value is not serializable: " + value, exception);
        }
    }

    private static List<Double> toDoubles(float[] embedding) {
        var values = new ArrayList<Double>(embedding.length);
        for (var value : embedding) {
            values.add((double) value);
        }
        return values;
    }

    private static String mapKey(String workspaceId, String namespace, String recordId) {
        return workspaceId + '\u0000' + namespace + '\u0000' + recordId;
    }

    private static String requireNonBlank(String value, String field) {
        Objects.requireNonNull(value, field);
        var stripped = value.strip();
        if (stripped.isEmpty()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return stripped;
    }
}
