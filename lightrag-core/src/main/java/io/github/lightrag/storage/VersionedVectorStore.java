package io.github.lightrag.storage;

import java.util.List;
import java.util.Optional;

/**
 * Conditional vector writes for the temporal projection. Implementations must persist the
 * version key next to the vector (tombstones included) and reject older or equal writes
 * atomically; stores that cannot do this must not implement this interface.
 */
public interface VersionedVectorStore {

    /** @return the number of accepted records; rejected records are strictly older or equal */
    int saveIfNewer(
        String workspaceId,
        String namespace,
        List<VectorProjectionRecord> records,
        VectorVersionKey key
    );

    Optional<VectorVersionKey> storedVersion(String workspaceId, String namespace, String recordId);
}
