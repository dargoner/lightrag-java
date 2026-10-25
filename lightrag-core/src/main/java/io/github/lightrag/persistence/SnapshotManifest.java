package io.github.lightrag.persistence;

import java.util.List;
import java.util.Objects;

/**
 * Manifest describing a file snapshot.
 *
 * <p>Schema version history:
 * <ul>
 *   <li>1 - payload without entity/relation attributes; attributes read as empty</li>
 *   <li>2 - payload carries the {@code attributes} map on graph and extracted records</li>
 *   <li>3 - payload carries workspace-scoped temporal state; the manifest records its
 *       dimensions so an operator can verify an artifact without parsing the payload</li>
 * </ul>
 *
 * <p>New snapshots are always written with {@link #CURRENT_SCHEMA_VERSION}; loading accepts
 * every version from {@link #LEGACY_SCHEMA_VERSION} through {@link #CURRENT_SCHEMA_VERSION}
 * and rejects newer versions instead of silently degrading.
 */
public record SnapshotManifest(
    int schemaVersion,
    String createdAt,
    String payloadFile,
    int temporalSchemaVersion,
    int assertionCount,
    int edgeCount,
    int documentValidityCount,
    long documentEventHighWatermark,
    List<String> contractHashes,
    long outboxHighWatermark
) {
    /** Oldest manifest version this SDK can still read. */
    public static final int LEGACY_SCHEMA_VERSION = 1;
    /** Version written by this SDK. */
    public static final int CURRENT_SCHEMA_VERSION = 3;

    /** Whether a payload with this manifest version carries attribute maps. */
    public static boolean carriesAttributes(int schemaVersion) {
        return schemaVersion >= 2;
    }

    /** Whether a payload with this manifest version carries temporal state. */
    public static boolean carriesTemporalState(int schemaVersion) {
        return schemaVersion >= 3;
    }

    /** Convenience constructor for manifests without temporal metadata. */
    public SnapshotManifest(int schemaVersion, String createdAt, String payloadFile) {
        this(schemaVersion, createdAt, payloadFile, 0, 0, 0, 0, 0L, List.of(), 0L);
    }

    public SnapshotManifest {
        if (schemaVersion <= 0) {
            throw new IllegalArgumentException("schemaVersion must be positive");
        }
        createdAt = Objects.requireNonNull(createdAt, "createdAt").strip();
        if (createdAt.isEmpty()) {
            throw new IllegalArgumentException("createdAt must not be blank");
        }
        payloadFile = Objects.requireNonNull(payloadFile, "payloadFile").strip();
        if (payloadFile.isEmpty()) {
            throw new IllegalArgumentException("payloadFile must not be blank");
        }
        if (temporalSchemaVersion < 0) {
            throw new IllegalArgumentException("temporalSchemaVersion must not be negative");
        }
        if (assertionCount < 0 || edgeCount < 0 || documentValidityCount < 0 || outboxHighWatermark < 0) {
            throw new IllegalArgumentException("temporal counts must not be negative");
        }
        contractHashes = contractHashes == null
            ? List.of()
            : contractHashes.stream()
                .filter(Objects::nonNull)
                .map(String::strip)
                .filter(value -> !value.isEmpty())
                .distinct()
                .sorted()
                .toList();
    }
}
