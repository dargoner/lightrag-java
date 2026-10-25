package io.github.lightrag.temporal.projection;

import io.github.lightrag.temporal.RelationEdgeProjection;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Builds the edge/assertion vector metadata documented by the temporal target plan.
 *
 * <p>Document status is deliberately absent: it is derived from document validity and writing it
 * into vectors would force a rebuild on every lifecycle transition. Filtering by document status
 * happens on the document validity layer after vector recall.
 */
public final class TemporalVectorMetadata {

    public static final String WORKSPACE_ID = "workspaceId";
    public static final String EDGE_ID = "edgeId";
    public static final String ASSERTION_ID = "assertionId";
    public static final String RELATION_TYPE = "relationType";
    public static final String STATUS = "status";
    public static final String TIME_KIND = "timeKind";
    public static final String VALID_FROM_MS = "validFromMs";
    public static final String VALID_TO_MS = "validToMs";
    public static final String TIME_UNKNOWN = "timeUnknown";
    public static final String ONTOLOGY_VERSION = "ontologyVersion";
    public static final String CONTRACT_HASH = "contractHash";
    public static final String DOCUMENT_SCOPED = "documentScoped";
    public static final String DOCUMENT_IDS = "documentIds";
    public static final String SOURCE_CHUNK_IDS = "sourceChunkIds";
    public static final String EMBEDDING_MODEL_VERSION = "embeddingModelVersion";
    public static final String SOURCE_WATERMARK = "sourceWatermark";
    public static final String PROJECTION_VERSION = "projectionVersion";
    public static final String TOMBSTONE = "tombstone";

    /**
     * Fields that are immutable for a given edge version and may therefore narrow vector recall
     * with an equality/in filter before assertion-level temporal checks run.
     */
    private static final Set<String> PRE_FILTER_FIELDS = Set.of(
        WORKSPACE_ID,
        EDGE_ID,
        RELATION_TYPE,
        TIME_KIND,
        VALID_FROM_MS,
        VALID_TO_MS,
        TIME_UNKNOWN,
        ONTOLOGY_VERSION,
        CONTRACT_HASH,
        DOCUMENT_SCOPED,
        EMBEDDING_MODEL_VERSION,
        SOURCE_WATERMARK,
        PROJECTION_VERSION,
        TOMBSTONE
    );

    private TemporalVectorMetadata() {
    }

    public static Map<String, Object> edgeMetadata(
        RelationEdgeProjection projection,
        String embeddingModelVersion
    ) {
        return edgeMetadata(projection, null, embeddingModelVersion);
    }

    /**
     * @param projection           current predicate-level edge projection
     * @param assertionId          assertion that produced this vector, or {@code null} for an
     *                             edge-level vector
     * @param embeddingModelVersion model/version tag stored with the embedding
     */
    public static Map<String, Object> edgeMetadata(
        RelationEdgeProjection projection,
        String assertionId,
        String embeddingModelVersion
    ) {
        Objects.requireNonNull(projection, "projection");
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(WORKSPACE_ID, projection.workspaceId());
        metadata.put(EDGE_ID, projection.edgeId());
        putIfText(metadata, ASSERTION_ID, assertionId);
        metadata.put(RELATION_TYPE, projection.relationType());
        metadata.put(STATUS, projection.status().name());
        metadata.put(TIME_KIND, projection.primaryTimeKind().name());
        if (projection.validFrom() != null) {
            metadata.put(VALID_FROM_MS, projection.validFrom().toEpochMilli());
        }
        if (projection.validTo() != null) {
            metadata.put(VALID_TO_MS, projection.validTo().toEpochMilli());
        }
        metadata.put(TIME_UNKNOWN, projection.timeUnknown());
        putIfText(metadata, ONTOLOGY_VERSION, projection.ontologyVersion());
        putIfText(metadata, CONTRACT_HASH, projection.contractHash());
        metadata.put(DOCUMENT_SCOPED, projection.documentScoped());
        if (!projection.documentIds().isEmpty()) {
            metadata.put(DOCUMENT_IDS, projection.documentIds());
        }
        if (!projection.sourceChunkIds().isEmpty()) {
            metadata.put(SOURCE_CHUNK_IDS, projection.sourceChunkIds());
        }
        putIfText(metadata, EMBEDDING_MODEL_VERSION, embeddingModelVersion);
        metadata.put(SOURCE_WATERMARK, projection.sourceWatermark());
        metadata.put(PROJECTION_VERSION, projection.projectionVersion());
        metadata.put(TOMBSTONE, projection.tombstone());
        return Collections.unmodifiableMap(metadata);
    }

    /**
     * Narrows metadata down to fields that may pre-filter recall.
     *
     * <p>{@code status} is a transactional value: an assertion that is {@code SUPERSEDED} now can
     * still be a valid fact for a {@code knownAsOf} query. It is only allowed as a hint for
     * current queries and is dropped for historical ones.
     */
    public static Map<String, Object> preFilterFields(Map<String, Object> metadata, boolean currentQuery) {
        Objects.requireNonNull(metadata, "metadata");
        Map<String, Object> fields = new LinkedHashMap<>();
        for (var entry : metadata.entrySet()) {
            if (PRE_FILTER_FIELDS.contains(entry.getKey())) {
                fields.put(entry.getKey(), entry.getValue());
            }
        }
        if (currentQuery) {
            var status = metadata.get(STATUS);
            if (status != null) {
                fields.put(STATUS, status);
            }
        }
        return Collections.unmodifiableMap(fields);
    }

    private static void putIfText(Map<String, Object> metadata, String key, String value) {
        if (value != null && !value.isBlank()) {
            metadata.put(key, value);
        }
    }
}
