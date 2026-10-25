package io.github.lightrag.persistence;

import io.github.lightrag.storage.DocumentStore;
import io.github.lightrag.storage.GraphStore;
import io.github.lightrag.storage.SnapshotStore;
import io.github.lightrag.temporal.AssertionParticipant;
import io.github.lightrag.temporal.AssertionStatus;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.DocumentProvisionValidity;
import io.github.lightrag.temporal.DocumentStatus;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.DocumentValidity;
import io.github.lightrag.temporal.ProjectionEvent;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.TemporalSnapshot;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.ValiditySource;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Backfill for content exports written before schema v2. Legacy relations carry no time model, so
 * they become time-unknown {@code ASSERTION_ONLY} assertions (UNDIRECTED, keeping the old
 * bidirectional behaviour) and documents become validity-unknown records that require review.
 * Nothing is inferred: a missing validity is recorded as unknown instead of inventing windows.
 */
public final class LegacyTemporalBackfill {

    public static final String LEGACY_RELATION_PREFIX = "legacy:";
    public static final String DEFAULT_RELATION_TYPE = "RELATED_TO";
    public static final String LEGACY_RELATION_ID = "legacyRelationId";
    public static final String LEGACY_KEYWORDS = "legacyKeywords";
    public static final String LEGACY_FILE_PATH = "legacyFilePath";
    public static final String LEGACY_CONTENT_HASH = "legacyContentHash";

    private LegacyTemporalBackfill() {
    }

    public static TemporalSnapshot from(
        SnapshotStore.Snapshot snapshot,
        String workspaceId
    ) {
        return from(snapshot, workspaceId, Instant.now());
    }

    public static TemporalSnapshot from(
        SnapshotStore.Snapshot snapshot,
        String workspaceId,
        Instant now
    ) {
        var source = Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(workspaceId, "workspaceId");
        var recordedAt = Objects.requireNonNull(now, "now");
        var chunkIds = new java.util.HashSet<String>();
        source.chunks().forEach(chunk -> chunkIds.add(chunk.id()));

        Map<String, RelationAssertion> assertions = new LinkedHashMap<>();
        List<ProjectionEvent> outbox = new ArrayList<>();
        long watermark = 0L;
        for (GraphStore.RelationRecord relation : source.relations()) {
            RelationAssertion assertion = legacyAssertion(relation, workspaceId, recordedAt, chunkIds);
            assertions.put(assertion.assertionId(), assertion);
            if (assertion.projectedEdgeId() == null) {
                continue;
            }
            watermark++;
            outbox.add(new ProjectionEvent(
                workspaceId,
                "legacy-outbox:" + relation.id(),
                assertion.projectedEdgeId(),
                assertion.assertionId(),
                assertion.factId(),
                ProjectionEvent.UPSERT,
                LEGACY_RELATION_PREFIX + relation.id(),
                1L,
                watermark,
                0,
                null,
                0L,
                1L,
                null,
                false
            ));
        }

        List<DocumentValidity> validities = new ArrayList<>();
        for (DocumentStore.DocumentRecord document : source.documents()) {
            validities.add(legacyValidity(document, workspaceId));
        }

        return new TemporalSnapshot(
            new ArrayList<>(assertions.values()),
            List.of(),
            validities,
            List.of(),
            List.<DocumentProvisionValidity>of(),
            List.of(),
            outbox
        );
    }

    /**
     * Builds the v1 assertion for a legacy relation. Also used by the frozen-write migration so
     * both stages derive identical identities and content fingerprints.
     */
    public static RelationAssertion assertion(
        GraphStore.RelationRecord relation,
        String workspaceId,
        Instant recordedAt,
        java.util.Set<String> chunkIds
    ) {
        return legacyAssertion(relation, workspaceId, recordedAt, chunkIds);
    }

    /** Builds the validity-unknown record for a legacy document. */
    public static DocumentValidity validity(DocumentStore.DocumentRecord document, String workspaceId) {
        return legacyValidity(document, workspaceId);
    }

    /**
     * Predicate-level edge id used for the migrated assertion. Legacy self-loops cannot be
     * projected and return {@code null} so they stay queryable only through the assertion store.
     */
    public static String projectedEdgeId(GraphStore.RelationRecord relation, String workspaceId) {
        Objects.requireNonNull(relation, "relation");
        if (Objects.equals(relation.srcId(), relation.tgtId())) {
            return null;
        }
        return io.github.lightrag.temporal.FactIdentity.edgeId(
            workspaceId,
            relationType(relation.keywords()),
            Directionality.UNDIRECTED,
            relation.srcId(),
            relation.tgtId()
        );
    }

    /**
     * Content fingerprint used by migration reconciliation. The legacy relation id is deliberately
     * excluded: it identifies the record, not its content.
     */
    public static String fingerprint(GraphStore.RelationRecord relation) {
        Objects.requireNonNull(relation, "relation");
        StringBuilder canonical = new StringBuilder();
        appendFingerprintPart(canonical, relation.srcId());
        appendFingerprintPart(canonical, relation.tgtId());
        appendFingerprintPart(canonical, relation.keywords());
        appendFingerprintPart(canonical, relation.description());
        appendFingerprintPart(canonical, Double.toString(relation.weight()));
        appendFingerprintPart(canonical, relation.sourceId());
        appendFingerprintPart(canonical, relation.filePath());
        for (Map.Entry<String, Object> entry : canonicalAttributes(relation.attributes()).entrySet()) {
            appendFingerprintPart(canonical, entry.getKey());
            appendFingerprintPart(canonical, String.valueOf(entry.getValue()));
        }
        return sha256(canonical.toString());
    }

    private static void appendFingerprintPart(StringBuilder builder, String value) {
        builder.append(value == null ? "" : value.strip()).append('\u0001');
    }

    private static Map<String, Object> canonicalAttributes(Map<String, Object> attributes) {
        Map<String, Object> sorted = new java.util.TreeMap<>();
        if (attributes != null) {
            attributes.forEach((key, value) -> sorted.put(String.valueOf(key), value));
        }
        return sorted;
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is not available", exception);
        }
    }

    private static RelationAssertion legacyAssertion(
        GraphStore.RelationRecord relation,
        String workspaceId,
        Instant recordedAt,
        java.util.Set<String> chunkIds
    ) {
        String sourceId = relation.sourceId();
        String sourceChunkId = sourceId != null && chunkIds.contains(sourceId) ? sourceId : null;
        String sourceDocumentId = sourceId != null && sourceChunkId == null ? sourceId : null;
        Map<String, Object> attributes = new LinkedHashMap<>(relation.attributes());
        attributes.put(LEGACY_RELATION_ID, relation.relationId());
        attributes.put(LEGACY_KEYWORDS, relation.keywords());
        attributes.put(LEGACY_CONTENT_HASH, fingerprint(relation));
        if (relation.filePath() != null) {
            attributes.put(LEGACY_FILE_PATH, relation.filePath());
        }
        return RelationAssertion.builder()
            .assertionId(relation.relationId())
            .factId(relation.relationId())
            .versionNo(1)
            .idempotencyKey(LEGACY_RELATION_PREFIX + relation.relationId())
            .workspaceId(workspaceId)
            .relationType(relationType(relation.keywords()))
            .directionality(Directionality.UNDIRECTED)
            .addParticipant(new AssertionParticipant(
                AssertionParticipant.SUBJECT, relation.srcId(), 0, null
            ))
            .addParticipant(new AssertionParticipant(
                AssertionParticipant.OBJECT, relation.tgtId(), 1, null
            ))
            .timeKind(TimeKind.STATE)
            .timePrecision(TimePrecision.UNKNOWN)
            .timeZone("UTC")
            .timeUnknown(true)
            .validitySource(ValiditySource.ASSERTION_ONLY)
            .recordedAt(recordedAt)
            .status(AssertionStatus.ACTIVE)
            .confidence(clamp(relation.weight()))
            .description(relation.description())
            .attributes(attributes)
            .sourceDocumentId(sourceDocumentId)
            .sourceChunkId(sourceChunkId)
            .projectedEdgeId(projectedEdgeId(relation, workspaceId))
            .build();
    }

    private static DocumentValidity legacyValidity(DocumentStore.DocumentRecord document, String workspaceId) {
        return new DocumentValidity(
            workspaceId,
            document.id(),
            null,
            null,
            DocumentType.OTHER,
            document.title(),
            null,
            null,
            null,
            null,
            null,
            List.of(),
            TimePrecision.UNKNOWN,
            null,
            true,
            DocumentStatus.UNKNOWN,
            0L,
            null,
            null,
            List.of(),
            null
        );
    }

    private static String relationType(String keywords) {
        if (keywords == null || keywords.isBlank()) {
            return DEFAULT_RELATION_TYPE;
        }
        for (String keyword : keywords.split("[,;|]")) {
            String candidate = keyword.strip();
            if (!candidate.isEmpty()) {
                return candidate;
            }
        }
        return DEFAULT_RELATION_TYPE;
    }

    private static double clamp(double weight) {
        if (Double.isNaN(weight) || weight < 0.0d) {
            return 0.0d;
        }
        return Math.min(weight, 1.0d);
    }
}
