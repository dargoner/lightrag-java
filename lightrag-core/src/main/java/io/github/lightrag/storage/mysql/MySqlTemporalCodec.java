package io.github.lightrag.storage.mysql;

import com.fasterxml.jackson.core.type.TypeReference;
import io.github.lightrag.temporal.AssertionEvidence;
import io.github.lightrag.temporal.AssertionParticipant;
import io.github.lightrag.temporal.DocumentValiditySnapshot;
import io.github.lightrag.temporal.EventCorrection;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimePrecision;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Structured JSON columns of the temporal stores. Millisecond epochs keep the encoding lossless;
 * the generic codec keeps this package's JSON configuration identical to the rest of the store set.
 */
final class MySqlTemporalCodec {

    private static final TypeReference<List<Map<String, Object>>> MAP_LIST = new TypeReference<>() {
    };
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    private MySqlTemporalCodec() {
    }

    static Long millis(Instant value) {
        return value == null ? null : value.toEpochMilli();
    }

    static Instant instant(Long value) {
        return value == null ? null : Instant.ofEpochMilli(value);
    }

    static Instant instant(java.sql.ResultSet resultSet, String column) throws SQLException {
        long value = resultSet.getLong(column);
        return resultSet.wasNull() ? null : Instant.ofEpochMilli(value);
    }

    static void setLong(PreparedStatement statement, int index, Long value) throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.BIGINT);
        } else {
            statement.setLong(index, value);
        }
    }

    static void setInstant(PreparedStatement statement, int index, Instant value) throws SQLException {
        setLong(statement, index, millis(value));
    }

    static Long longValue(java.sql.ResultSet resultSet, String column) throws SQLException {
        long value = resultSet.getLong(column);
        return resultSet.wasNull() ? null : value;
    }

    static String writeIntervals(List<TimeInterval> windows) {
        List<Map<String, Object>> encoded = new ArrayList<>();
        if (windows != null) {
            for (TimeInterval window : windows) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("from", millis(window.from()));
                entry.put("to", millis(window.to()));
                entry.put("precision", window.precision().name());
                encoded.add(entry);
            }
        }
        return MySqlJsonCodec.writeJsonValue(encoded);
    }

    static List<TimeInterval> readIntervals(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        return intervals(MySqlJsonCodec.readJsonValue(json, MAP_LIST));
    }

    static String writeParticipants(List<AssertionParticipant> participants) {
        List<Map<String, Object>> encoded = new ArrayList<>();
        if (participants != null) {
            for (AssertionParticipant participant : participants) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("role", participant.role());
                entry.put("entityId", participant.entityId());
                entry.put("ordinal", participant.ordinal());
                entry.put("entityType", participant.entityType());
                encoded.add(entry);
            }
        }
        return MySqlJsonCodec.writeJsonValue(encoded);
    }

    static List<AssertionParticipant> readParticipants(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        List<AssertionParticipant> participants = new ArrayList<>();
        for (Map<String, Object> entry : MySqlJsonCodec.readJsonValue(json, MAP_LIST)) {
            participants.add(new AssertionParticipant(
                text(entry.get("role")),
                text(entry.get("entityId")),
                integer(entry.get("ordinal")),
                text(entry.get("entityType"))
            ));
        }
        return List.copyOf(participants);
    }

    static String writeEvidence(List<AssertionEvidence> evidence) {
        List<Map<String, Object>> encoded = new ArrayList<>();
        if (evidence != null) {
            for (AssertionEvidence item : evidence) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("chunkId", item.chunkId());
                entry.put("documentId", item.documentId());
                entry.put("quote", item.quote());
                entry.put("startOffset", item.startOffset());
                entry.put("endOffset", item.endOffset());
                entry.put("confidence", item.confidence());
                entry.put("sourceFile", item.sourceFile());
                encoded.add(entry);
            }
        }
        return MySqlJsonCodec.writeJsonValue(encoded);
    }

    static List<AssertionEvidence> readEvidence(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        List<AssertionEvidence> evidence = new ArrayList<>();
        for (Map<String, Object> entry : MySqlJsonCodec.readJsonValue(json, MAP_LIST)) {
            evidence.add(new AssertionEvidence(
                text(entry.get("chunkId")),
                text(entry.get("documentId")),
                text(entry.get("quote")),
                integer(entry.get("startOffset")),
                integer(entry.get("endOffset")),
                decimal(entry.get("confidence")),
                text(entry.get("sourceFile"))
            ));
        }
        return List.copyOf(evidence);
    }

    static String writeCorrections(List<EventCorrection> corrections) {
        List<Map<String, Object>> encoded = new ArrayList<>();
        if (corrections != null) {
            for (EventCorrection correction : corrections) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("field", correction.field());
                entry.put("oldValueJson", correction.oldValueJson());
                entry.put("newValueJson", correction.newValueJson());
                encoded.add(entry);
            }
        }
        return MySqlJsonCodec.writeJsonValue(encoded);
    }

    static List<EventCorrection> readCorrections(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        List<EventCorrection> corrections = new ArrayList<>();
        for (Map<String, Object> entry : MySqlJsonCodec.readJsonValue(json, MAP_LIST)) {
            corrections.add(new EventCorrection(
                text(entry.get("field")),
                text(entry.get("oldValueJson")),
                text(entry.get("newValueJson"))
            ));
        }
        return List.copyOf(corrections);
    }

    static String writeSnapshot(DocumentValiditySnapshot snapshot) {
        if (snapshot == null) {
            return null;
        }
        Map<String, Object> encoded = new LinkedHashMap<>();
        encoded.put("documentId", snapshot.documentId());
        encoded.put("windows", encodedIntervals(snapshot.inForceWindows()));
        encoded.put("precision", snapshot.precision().name());
        encoded.put("timeZone", snapshot.timeZone());
        encoded.put("validityUnknown", snapshot.validityUnknown());
        encoded.put("documentLifecycleEventId", snapshot.documentLifecycleEventId());
        encoded.put("capturedAt", millis(snapshot.capturedAt()));
        return MySqlJsonCodec.writeJsonValue(encoded);
    }

    static DocumentValiditySnapshot readSnapshot(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        Map<String, Object> entry = MySqlJsonCodec.readJsonValue(json, MAP);
        String documentId = text(entry.get("documentId"));
        if (documentId == null) {
            return null;
        }
        return new DocumentValiditySnapshot(
            documentId,
            intervals(castList(entry.get("windows"))),
            precision(entry.get("precision")),
            text(entry.get("timeZone")),
            bool(entry.get("validityUnknown")),
            text(entry.get("documentLifecycleEventId")),
            instant(longValue(entry.get("capturedAt")))
        );
    }

    static String writeStringList(List<String> values) {
        return MySqlJsonCodec.writeStringList(values == null ? List.of() : values);
    }

    static List<String> readStringList(String json) {
        return json == null || json.isBlank() ? List.of() : MySqlJsonCodec.readStringList(json);
    }

    private static List<Map<String, Object>> encodedIntervals(List<TimeInterval> windows) {
        List<Map<String, Object>> encoded = new ArrayList<>();
        if (windows != null) {
            for (TimeInterval window : windows) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("from", millis(window.from()));
                entry.put("to", millis(window.to()));
                entry.put("precision", window.precision().name());
                encoded.add(entry);
            }
        }
        return encoded;
    }

    private static List<TimeInterval> intervals(List<Map<String, Object>> encoded) {
        List<TimeInterval> windows = new ArrayList<>();
        if (encoded == null) {
            return List.of();
        }
        for (Map<String, Object> entry : encoded) {
            Long from = longValue(entry.get("from"));
            if (from == null) {
                continue;
            }
            windows.add(new TimeInterval(
                Instant.ofEpochMilli(from),
                instant(longValue(entry.get("to"))),
                precision(entry.get("precision"))
            ));
        }
        return List.copyOf(windows);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castList(Object value) {
        return value instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
    }

    private static TimePrecision precision(Object value) {
        String name = text(value);
        if (name == null) {
            return TimePrecision.UNKNOWN;
        }
        try {
            return TimePrecision.valueOf(name);
        } catch (IllegalArgumentException exception) {
            return TimePrecision.UNKNOWN;
        }
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static int integer(Object value) {
        return value instanceof Number number ? number.intValue() : 0;
    }

    private static double decimal(Object value) {
        return value instanceof Number number ? number.doubleValue() : 0.0d;
    }

    private static boolean bool(Object value) {
        return value instanceof Boolean flag ? flag : Boolean.parseBoolean(String.valueOf(value));
    }

    private static Long longValue(Object value) {
        return value instanceof Number number ? number.longValue() : null;
    }
}
