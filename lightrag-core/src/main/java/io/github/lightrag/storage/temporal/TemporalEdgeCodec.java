package io.github.lightrag.storage.temporal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.EdgeStatus;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Encodes a {@link RelationEdgeProjection} into the unified graph edge property set from the
 * bitemporal plan (§9.3). Scalar fields become native properties; list/map fields are stored as
 * deterministic JSON strings so every graph dialect can round-trip them without backend-specific
 * collection types.
 *
 * <p>The guard node and the physical {@code TEMPORAL_RELATION} relationship share this property
 * set, which keeps the read model identical regardless of whether a backend can index edge
 * properties or only node properties.</p>
 */
public final class TemporalEdgeCodec {

    public static final String PROPERTY_EDGE_ID = "edgeId";
    public static final String PROPERTY_WORKSPACE_ID = "workspaceId";
    public static final String PROPERTY_RELATION_TYPE = "relationType";
    public static final String PROPERTY_DIRECTIONALITY = "directionality";
    public static final String PROPERTY_SRC_ID = "srcId";
    public static final String PROPERTY_TGT_ID = "tgtId";
    public static final String PROPERTY_VALIDITY_WINDOWS = "validityWindows";
    public static final String PROPERTY_VALID_FROM_MS = "validFromMs";
    public static final String PROPERTY_VALID_TO_MS = "validToMs";
    public static final String PROPERTY_PRIMARY_TIME_KIND = "primaryTimeKind";
    public static final String PROPERTY_TIME_KINDS = "timeKinds";
    public static final String PROPERTY_TIME_PRECISION = "timePrecision";
    public static final String PROPERTY_TIME_UNKNOWN = "timeUnknown";
    public static final String PROPERTY_STATUS = "status";
    public static final String PROPERTY_ASSERTION_IDS = "assertionIds";
    public static final String PROPERTY_ONTOLOGY_VERSION = "ontologyVersion";
    public static final String PROPERTY_CONTRACT_HASH = "contractHash";
    public static final String PROPERTY_CONFIDENCE = "confidence";
    public static final String PROPERTY_ATTRIBUTES = "attributes";
    public static final String PROPERTY_ATTRIBUTE_CONFLICTS = "attributeConflicts";
    public static final String PROPERTY_DESCRIPTION = "description";
    public static final String PROPERTY_KEYWORDS = "keywords";
    public static final String PROPERTY_WEIGHT = "weight";
    public static final String PROPERTY_SOURCE_CHUNK_IDS = "sourceChunkIds";
    public static final String PROPERTY_FILE_PATHS = "filePaths";
    public static final String PROPERTY_PROJECTION_VERSION = "projectionVersion";
    public static final String PROPERTY_SOURCE_WATERMARK = "sourceWatermark";
    public static final String PROPERTY_TOMBSTONE = "tombstone";
    public static final String PROPERTY_PROJECTION_DIRTY = "projectionDirty";
    public static final String PROPERTY_DOCUMENT_SCOPED = "documentScoped";
    public static final String PROPERTY_DOCUMENT_IDS = "documentIds";
    public static final String PROPERTY_UPDATED_AT_MS = "updatedAtMs";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<List<Map<String, Object>>> WINDOW_LIST = new TypeReference<>() {
    };
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {
    };
    private static final TypeReference<Map<String, Object>> OBJECT_MAP = new TypeReference<>() {
    };

    private TemporalEdgeCodec() {
    }

    /** Stable guard-node key: workspace and edge id never collide across workspaces. */
    public static String scopedId(String workspaceId, String edgeId) {
        return workspaceId + "\u0000" + edgeId;
    }

    /** Full property map for both the guard node and the physical relation. */
    public static Map<String, Object> toProperties(RelationEdgeProjection projection) {
        Objects.requireNonNull(projection, "projection");
        Map<String, Object> properties = new LinkedHashMap<>();
        put(properties, PROPERTY_EDGE_ID, projection.edgeId());
        put(properties, PROPERTY_WORKSPACE_ID, projection.workspaceId());
        put(properties, PROPERTY_RELATION_TYPE, projection.relationType());
        put(properties, PROPERTY_DIRECTIONALITY, projection.directionality().name());
        put(properties, PROPERTY_SRC_ID, projection.srcId());
        put(properties, PROPERTY_TGT_ID, projection.tgtId());
        put(properties, PROPERTY_VALIDITY_WINDOWS, windowsJson(projection.validityWindows()));
        put(properties, PROPERTY_VALID_FROM_MS, epochMillis(projection.validFrom()));
        put(properties, PROPERTY_VALID_TO_MS, epochMillis(projection.validTo()));
        put(properties, PROPERTY_PRIMARY_TIME_KIND, projection.primaryTimeKind().name());
        put(properties, PROPERTY_TIME_KINDS, stringListJson(
            projection.timeKinds().stream().map(TimeKind::name).toList()));
        put(properties, PROPERTY_TIME_PRECISION, projection.timePrecision().name());
        put(properties, PROPERTY_TIME_UNKNOWN, projection.timeUnknown());
        put(properties, PROPERTY_STATUS, projection.status().name());
        put(properties, PROPERTY_ASSERTION_IDS, stringListJson(projection.assertionIds()));
        put(properties, PROPERTY_ONTOLOGY_VERSION, projection.ontologyVersion());
        put(properties, PROPERTY_CONTRACT_HASH, projection.contractHash());
        put(properties, PROPERTY_CONFIDENCE, projection.confidence());
        put(properties, PROPERTY_ATTRIBUTES, mapJson(projection.attributes()));
        put(properties, PROPERTY_ATTRIBUTE_CONFLICTS, stringListJson(projection.attributeConflicts()));
        put(properties, PROPERTY_DESCRIPTION, projection.description());
        put(properties, PROPERTY_KEYWORDS, projection.keywords());
        put(properties, PROPERTY_WEIGHT, projection.weight());
        put(properties, PROPERTY_SOURCE_CHUNK_IDS, stringListJson(projection.sourceChunkIds()));
        put(properties, PROPERTY_FILE_PATHS, stringListJson(projection.filePaths()));
        put(properties, PROPERTY_PROJECTION_VERSION, projection.projectionVersion());
        put(properties, PROPERTY_SOURCE_WATERMARK, projection.sourceWatermark());
        put(properties, PROPERTY_TOMBSTONE, projection.tombstone());
        put(properties, PROPERTY_PROJECTION_DIRTY, projection.projectionDirty());
        put(properties, PROPERTY_DOCUMENT_SCOPED, projection.documentScoped());
        put(properties, PROPERTY_DOCUMENT_IDS, stringListJson(projection.documentIds()));
        put(properties, PROPERTY_UPDATED_AT_MS, projection.updatedAt().toEpochMilli());
        return Map.copyOf(properties);
    }

    /** Minimal guard-node properties for a delete; no projection payload is retained. */
    public static Map<String, Object> tombstoneProperties(
        String workspaceId,
        String edgeId,
        long sourceWatermark,
        long projectionVersion,
        Instant at
    ) {
        Map<String, Object> properties = new LinkedHashMap<>();
        put(properties, PROPERTY_WORKSPACE_ID, workspaceId);
        put(properties, PROPERTY_EDGE_ID, edgeId);
        put(properties, PROPERTY_SOURCE_WATERMARK, sourceWatermark);
        put(properties, PROPERTY_PROJECTION_VERSION, projectionVersion);
        put(properties, PROPERTY_TOMBSTONE, true);
        put(properties, PROPERTY_PROJECTION_DIRTY, false);
        put(properties, PROPERTY_UPDATED_AT_MS, Objects.requireNonNull(at, "at").toEpochMilli());
        return Map.copyOf(properties);
    }

    /**
     * Reconstructs a projection from the unified property set. Returns {@code null} for a tombstone
     * without payload; callers must treat that as a deleted edge and never resurrect it implicitly.
     */
    public static RelationEdgeProjection fromProperties(Map<String, Object> properties) {
        Objects.requireNonNull(properties, "properties");
        if (isTrue(properties.get(PROPERTY_TOMBSTONE))) {
            return null;
        }
        return new RelationEdgeProjection(
            text(properties, PROPERTY_EDGE_ID, ""),
            text(properties, PROPERTY_WORKSPACE_ID, ""),
            text(properties, PROPERTY_RELATION_TYPE, ""),
            enumValue(Directionality.class, text(properties, PROPERTY_DIRECTIONALITY, null), Directionality.DIRECTED),
            text(properties, PROPERTY_SRC_ID, ""),
            text(properties, PROPERTY_TGT_ID, ""),
            windows(properties.get(PROPERTY_VALIDITY_WINDOWS)),
            instant(properties.get(PROPERTY_VALID_FROM_MS)),
            instant(properties.get(PROPERTY_VALID_TO_MS)),
            enumValue(TimeKind.class, text(properties, PROPERTY_PRIMARY_TIME_KIND, null), TimeKind.STATE),
            timeKinds(properties.get(PROPERTY_TIME_KINDS)),
            enumValue(TimePrecision.class, text(properties, PROPERTY_TIME_PRECISION, null), TimePrecision.UNKNOWN),
            isTrue(properties.get(PROPERTY_TIME_UNKNOWN)),
            enumValue(EdgeStatus.class, text(properties, PROPERTY_STATUS, null), EdgeStatus.ACTIVE),
            stringList(properties.get(PROPERTY_ASSERTION_IDS)),
            text(properties, PROPERTY_ONTOLOGY_VERSION, null),
            text(properties, PROPERTY_CONTRACT_HASH, null),
            number(properties.get(PROPERTY_CONFIDENCE)),
            attributes(properties.get(PROPERTY_ATTRIBUTES)),
            stringList(properties.get(PROPERTY_ATTRIBUTE_CONFLICTS)),
            text(properties, PROPERTY_DESCRIPTION, null),
            text(properties, PROPERTY_KEYWORDS, null),
            number(properties.get(PROPERTY_WEIGHT)),
            stringList(properties.get(PROPERTY_SOURCE_CHUNK_IDS)),
            stringList(properties.get(PROPERTY_FILE_PATHS)),
            longValue(properties.get(PROPERTY_PROJECTION_VERSION), 0L),
            instantOrEpoch(properties.get(PROPERTY_UPDATED_AT_MS)),
            longValue(properties.get(PROPERTY_SOURCE_WATERMARK), 0L),
            isTrue(properties.get(PROPERTY_TOMBSTONE)),
            isTrue(properties.get(PROPERTY_PROJECTION_DIRTY)),
            isTrue(properties.get(PROPERTY_DOCUMENT_SCOPED)),
            stringList(properties.get(PROPERTY_DOCUMENT_IDS))
        );
    }

    /** JSON form used when a backend can only persist a single payload property. */
    public static String toJson(RelationEdgeProjection projection) {
        try {
            return MAPPER.writeValueAsString(toProperties(projection));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to encode temporal edge projection", exception);
        }
    }

    public static RelationEdgeProjection fromJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return fromProperties(MAPPER.readValue(json, OBJECT_MAP));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to decode temporal edge projection", exception);
        }
    }

    private static void put(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    private static String windowsJson(List<TimeInterval> windows) {
        List<Map<String, Object>> encoded = new ArrayList<>(windows.size());
        for (TimeInterval window : windows) {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("from", window.from().toString());
            if (window.to() != null) {
                value.put("to", window.to().toString());
            }
            value.put("precision", window.precision().name());
            encoded.add(value);
        }
        return json(encoded);
    }

    private static List<TimeInterval> windows(Object value) {
        if (value == null) {
            return List.of();
        }
        try {
            List<Map<String, Object>> encoded;
            if (value instanceof String text) {
                if (text.isBlank()) {
                    return List.of();
                }
                encoded = MAPPER.readValue(text, WINDOW_LIST);
            } else if (value instanceof List<?> list) {
                encoded = MAPPER.convertValue(list, WINDOW_LIST);
            } else {
                return List.of();
            }
            List<TimeInterval> result = new ArrayList<>(encoded.size());
            for (Map<String, Object> window : encoded) {
                result.add(new TimeInterval(
                    Instant.parse(String.valueOf(window.get("from"))),
                    window.get("to") == null ? null : Instant.parse(String.valueOf(window.get("to"))),
                    enumValue(TimePrecision.class, String.valueOf(window.get("precision")), TimePrecision.UNKNOWN)
                ));
            }
            return result;
        } catch (RuntimeException | JsonProcessingException exception) {
            throw new IllegalStateException("Corrupt temporal edge validity windows", exception);
        }
    }

    private static Set<TimeKind> timeKinds(Object value) {
        Set<TimeKind> result = new LinkedHashSet<>();
        for (String kind : stringList(value)) {
            result.add(enumValue(TimeKind.class, kind, TimeKind.STATE));
        }
        return result;
    }

    private static List<String> stringList(Object value) {
        if (value == null) {
            return List.of();
        }
        try {
            if (value instanceof String text) {
                return text.isBlank() ? List.of() : MAPPER.readValue(text, STRING_LIST);
            }
            if (value instanceof List<?> list) {
                List<String> result = new ArrayList<>(list.size());
                for (Object element : list) {
                    if (element != null) {
                        result.add(String.valueOf(element));
                    }
                }
                return List.copyOf(result);
            }
            return List.of();
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Corrupt temporal edge string list", exception);
        }
    }

    private static Map<String, Object> attributes(Object value) {
        if (value == null) {
            return Map.of();
        }
        try {
            if (value instanceof String text) {
                return text.isBlank() ? Map.of() : MAPPER.readValue(text, OBJECT_MAP);
            }
            if (value instanceof Map<?, ?> map) {
                Map<String, Object> result = new LinkedHashMap<>();
                map.forEach((key, nested) -> result.put(String.valueOf(key), nested));
                return Map.copyOf(result);
            }
            return Map.of();
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Corrupt temporal edge attributes", exception);
        }
    }

    private static String stringListJson(List<String> values) {
        return json(values == null ? List.of() : values);
    }

    private static String mapJson(Map<String, Object> values) {
        return json(values == null ? Map.of() : values);
    }

    private static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to encode temporal edge JSON", exception);
        }
    }

    private static String text(Map<String, Object> properties, String key, String fallback) {
        Object value = properties.get(key);
        return value == null ? fallback : String.valueOf(value);
    }

    private static boolean isTrue(Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        return value != null && Boolean.parseBoolean(String.valueOf(value));
    }

    private static long longValue(Object value, long fallback) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) {
            return fallback;
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    private static double number(Object value) {
        if (value instanceof Number numeric) {
            return numeric.doubleValue();
        }
        if (value == null) {
            return 0.0d;
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException exception) {
            return 0.0d;
        }
    }

    private static Instant instant(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof Number number) {
            return Instant.ofEpochMilli(number.longValue());
        }
        return Instant.ofEpochMilli(Long.parseLong(String.valueOf(value)));
    }

    private static Instant instantOrEpoch(Object value) {
        Instant instant = instant(value);
        return instant == null ? Instant.EPOCH : instant;
    }

    private static Long epochMillis(Instant instant) {
        return instant == null ? null : instant.toEpochMilli();
    }

    private static <E extends Enum<E>> E enumValue(Class<E> type, String value, E fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException exception) {
            return fallback;
        }
    }
}
