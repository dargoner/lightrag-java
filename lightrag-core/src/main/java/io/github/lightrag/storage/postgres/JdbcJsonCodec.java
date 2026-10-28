package io.github.lightrag.storage.postgres;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lightrag.ontology.AttributeJsonCodec;
import io.github.lightrag.storage.DocumentGraphSnapshotStore;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class JdbcJsonCodec {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final TypeReference<Object> OBJECT = new TypeReference<>() {
    };
    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() {
    };
    private static final TypeReference<Map<String, Object>> OBJECT_MAP = new TypeReference<>() {
    };
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {
    };
    private static final TypeReference<List<DocumentGraphSnapshotStore.ExtractedEntityRecord>> EXTRACTED_ENTITY_LIST =
        new TypeReference<>() {
        };
    private static final TypeReference<List<DocumentGraphSnapshotStore.ExtractedRelationRecord>> EXTRACTED_RELATION_LIST =
        new TypeReference<>() {
        };

    private JdbcJsonCodec() {
    }

    public static String writeStringMap(Map<String, String> value) {
        return writeJson(Objects.requireNonNull(value, "value"));
    }

    public static Map<String, String> readStringMap(String value) {
        return readJson(value, STRING_MAP);
    }

    public static String writeObjectMap(Map<String, Object> value) {
        return writeJson(Objects.requireNonNull(value, "value"));
    }

    public static Map<String, Object> readObjectMap(String value) {
        return readJson(value, OBJECT_MAP);
    }

    /** Generic JSON text to plain Java value ({@code Map}, {@code List}, scalar or {@code null}). */
    public static Object readJsonValue(String value) {
        return readJson(value, OBJECT);
    }

    /** Generic JSON serialization used by the temporal stores' structured columns. */
    public static String writeJsonValue(Object value) {
        return writeJson(Objects.requireNonNull(value, "value"));
    }

    /** Generic JSON deserialization used by the temporal stores' structured columns. */
    public static <T> T readJsonValue(String value, TypeReference<T> typeReference) {
        return readJson(value, typeReference);
    }

    public static String writeStringList(List<String> value) {
        return writeJson(Objects.requireNonNull(value, "value"));
    }

    public static List<String> readStringList(String value) {
        return readJson(value, STRING_LIST);
    }

    public static String writeExtractedEntityRecordList(List<DocumentGraphSnapshotStore.ExtractedEntityRecord> value) {
        return writeJson(Objects.requireNonNull(value, "value"));
    }

    public static List<DocumentGraphSnapshotStore.ExtractedEntityRecord> readExtractedEntityRecordList(String value) {
        return readJson(value, EXTRACTED_ENTITY_LIST).stream()
            .map(entity -> new DocumentGraphSnapshotStore.ExtractedEntityRecord(
                entity.name(),
                entity.type(),
                entity.description(),
                entity.aliases(),
                canonicalAttributes(entity.attributes())
            ))
            .toList();
    }

    public static String writeExtractedRelationRecordList(List<DocumentGraphSnapshotStore.ExtractedRelationRecord> value) {
        return writeJson(Objects.requireNonNull(value, "value"));
    }

    public static List<DocumentGraphSnapshotStore.ExtractedRelationRecord> readExtractedRelationRecordList(String value) {
        return readJson(value, EXTRACTED_RELATION_LIST).stream()
            .map(relation -> new DocumentGraphSnapshotStore.ExtractedRelationRecord(
                relation.sourceEntityName(),
                relation.targetEntityName(),
                relation.keywords(),
                relation.description(),
                relation.weight(),
                canonicalAttributes(relation.attributes()),
                relation.validFromText(), relation.validToText(),
                relation.validFromQuote(), relation.validToQuote(),
                relation.evidenceQuote(), relation.sourceSpan(),
                relation.sourceTextSha256()
            ))
            .toList();
    }

    private static Map<String, Object> canonicalAttributes(Map<String, Object> attributes) {
        return AttributeJsonCodec.fromJson(AttributeJsonCodec.toJson(attributes));
    }

    private static String writeJson(Object value) {
        try {
            return OBJECT_MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("Failed to serialize JSON value", exception);
        }
    }

    private static <T> T readJson(String value, TypeReference<T> typeReference) {
        try {
            return OBJECT_MAPPER.readValue(Objects.requireNonNull(value, "value"), typeReference);
        } catch (IOException exception) {
            throw new IllegalArgumentException("Failed to deserialize JSON value", exception);
        }
    }
}
