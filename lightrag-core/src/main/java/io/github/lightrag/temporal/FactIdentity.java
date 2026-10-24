package io.github.lightrag.temporal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;

/**
 * Deterministic business identity for facts and predicate-level edges.
 */
public final class FactIdentity {

    public static final String EDGE_ID_PREFIX = "rel-";

    private FactIdentity() {
    }

    public static String factId(
        String workspaceId,
        String relationType,
        Directionality directionality,
        List<AssertionParticipant> participants
    ) {
        return sha256(canonicalFactKey(workspaceId, relationType, directionality, participants));
    }

    /**
     * Alias-aware grouping identity. {@code factId} itself is never rewritten.
     */
    public static String factGroupId(
        String workspaceId,
        String relationType,
        Directionality directionality,
        List<AssertionParticipant> participants,
        Function<String, String> aliasResolver
    ) {
        Objects.requireNonNull(aliasResolver, "aliasResolver");
        List<AssertionParticipant> resolved = new ArrayList<>(participants.size());
        for (AssertionParticipant participant : participants) {
            String canonical = aliasResolver.apply(participant.entityId());
            resolved.add(new AssertionParticipant(
                participant.role(),
                canonical == null ? participant.entityId() : canonical,
                participant.ordinal(),
                participant.entityType()
            ));
        }
        return factId(workspaceId, relationType, directionality, resolved);
    }

    /**
     * Predicate-level, direction-aware, workspace-scoped edge identity.
     * Symmetric predicates normalize endpoint order.
     */
    public static String edgeId(
        String workspaceId,
        String relationType,
        Directionality directionality,
        String srcId,
        String tgtId
    ) {
        String workspace = normalize(workspaceId);
        String predicate = normalize(relationType);
        String source = normalize(srcId);
        String target = normalize(tgtId);
        if (source.equals(target)) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_INVALID_INTERVAL,
                "self-loop relations are not allowed"
            );
        }
        if (Objects.requireNonNull(directionality, "directionality").isSymmetric() && source.compareTo(target) > 0) {
            String swap = source;
            source = target;
            target = swap;
        }
        String key = workspace + "|" + source + "|" + predicate + "|" + target;
        return EDGE_ID_PREFIX + md5Hex(key);
    }

    public static String idempotencyKey(
        String workspaceId,
        String relationType,
        List<AssertionParticipant> participants,
        String sourceDocumentId,
        String sourceChunkId,
        String sourceRevisionId,
        java.time.Instant validFrom,
        java.time.Instant validTo,
        String description,
        java.util.Map<String, Object> attributes
    ) {
        StringBuilder builder = new StringBuilder();
        appendText(builder, normalize(workspaceId));
        appendText(builder, normalize(relationType));
        List<String> participantKeys = new ArrayList<>(participants.size());
        for (AssertionParticipant participant : participants) {
            StringBuilder key = new StringBuilder();
            appendText(key, participant.role());
            appendText(key, normalize(participant.entityId()));
            key.append(participant.ordinal()).append(';');
            participantKeys.add(key.toString());
        }
        participantKeys.sort(String::compareTo);
        builder.append(participantKeys.size()).append('[');
        participantKeys.forEach(builder::append);
        builder.append(']');
        appendNullableText(builder, sourceDocumentId);
        appendNullableText(builder, sourceChunkId);
        appendNullableText(builder, sourceRevisionId);
        appendNullableText(builder, validFrom == null ? null : validFrom.toString());
        appendNullableText(builder, validTo == null ? null : validTo.toString());
        appendNullableText(builder, description);
        appendNullableText(builder, canonicalAttributes(attributes));
        return sha256(builder.toString());
    }

    /**
     * Typed, length-prefixed encoding of attribute values. Type tags and lengths keep values such as
     * {@code 1}, {@code "1"}, {@code "A|B"} and {@code "A"} + {@code "B"} distinct.
     */
    private static String canonicalAttributes(java.util.Map<String, Object> attributes) {
        if (attributes == null || attributes.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        java.util.TreeMap<String, Object> sorted = new java.util.TreeMap<>();
        attributes.forEach((key, value) -> sorted.put(String.valueOf(key), value));
        builder.append(sorted.size()).append('{');
        sorted.forEach((key, value) -> {
            appendText(builder, key);
            appendValue(builder, value);
        });
        return builder.append('}').toString();
    }

    private static void appendValue(StringBuilder builder, Object value) {
        if (value == null) {
            builder.append('0');
            return;
        }
        if (value instanceof String text) {
            builder.append('s');
            appendText(builder, text);
            return;
        }
        if (value instanceof Boolean flag) {
            builder.append(flag ? 'T' : 'F');
            return;
        }
        if (value instanceof Number number) {
            builder.append('n');
            appendText(builder, canonicalNumber(number));
            return;
        }
        if (value instanceof java.util.Map<?, ?> map) {
            java.util.TreeMap<String, Object> sorted = new java.util.TreeMap<>();
            map.forEach((key, nested) -> sorted.put(String.valueOf(key), nested));
            builder.append('m').append(sorted.size()).append('{');
            sorted.forEach((key, nested) -> {
                appendText(builder, key);
                appendValue(builder, nested);
            });
            builder.append('}');
            return;
        }
        if (value instanceof java.util.Collection<?> collection) {
            builder.append('l').append(collection.size()).append('[');
            for (Object nested : collection) {
                appendValue(builder, nested);
            }
            builder.append(']');
            return;
        }
        builder.append('x');
        appendText(builder, value.getClass().getName());
        appendText(builder, String.valueOf(value));
    }

    private static String canonicalNumber(Number number) {
        if (number instanceof Double value && !Double.isFinite(value)) {
            return value.toString();
        }
        if (number instanceof Float value && !Float.isFinite(value)) {
            return value.toString();
        }
        try {
            return new java.math.BigDecimal(number.toString()).stripTrailingZeros().toPlainString();
        } catch (NumberFormatException exception) {
            return number.toString();
        }
    }

    private static void appendNullableText(StringBuilder builder, String value) {
        if (value == null) {
            builder.append('-');
            return;
        }
        builder.append('+');
        appendText(builder, value);
    }

    private static void appendText(StringBuilder builder, String value) {
        builder.append(value.length()).append(':').append(value);
    }

    private static String canonicalFactKey(
        String workspaceId,
        String relationType,
        Directionality directionality,
        List<AssertionParticipant> participants
    ) {
        Objects.requireNonNull(participants, "participants");
        Objects.requireNonNull(directionality, "directionality");
        List<String> identityValues = new ArrayList<>(2);
        AssertionParticipant subject = null;
        AssertionParticipant object = null;
        for (AssertionParticipant participant : participants) {
            if (participant.isSubject()) {
                if (subject != null) {
                    throw new TemporalValidationException(
                        TemporalDiagnostics.ASSERTION_PARTICIPANT_INVALID,
                        "exactly one SUBJECT participant is required"
                    );
                }
                subject = participant;
            } else if (participant.isObject()) {
                if (object != null) {
                    throw new TemporalValidationException(
                        TemporalDiagnostics.ASSERTION_PARTICIPANT_INVALID,
                        "exactly one OBJECT participant is required"
                    );
                }
                object = participant;
            }
        }
        if (subject == null || object == null) {
            throw new TemporalValidationException(
                TemporalDiagnostics.ASSERTION_PARTICIPANT_INVALID,
                "exactly one SUBJECT and one OBJECT participant are required"
            );
        }
        if (directionality.isSymmetric()) {
            identityValues.add(normalize(subject.entityId()));
            identityValues.add(normalize(object.entityId()));
            identityValues.sort(String::compareTo);
        } else {
            identityValues.add(AssertionParticipant.SUBJECT + ":" + normalize(subject.entityId()));
            identityValues.add(AssertionParticipant.OBJECT + ":" + normalize(object.entityId()));
            identityValues.sort(String::compareTo);
        }
        return normalize(workspaceId) + "|" + normalize(relationType) + "|" + String.join("|", identityValues);
    }

    private static String normalize(String value) {
        return Objects.requireNonNull(value, "value").strip().toLowerCase(Locale.ROOT);
    }

    public static String sha256(String value) {
        return digest("SHA-256", value);
    }

    public static String md5Hex(String value) {
        return digest("MD5", value);
    }

    private static String digest(String algorithm, String value) {
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance(algorithm).digest(value.getBytes(StandardCharsets.UTF_8))
            );
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(algorithm + " digest is unavailable", exception);
        }
    }
}
