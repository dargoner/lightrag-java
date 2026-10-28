package io.github.lightrag.types;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

public record ExtractedRelation(
    String sourceEntityName,
    String targetEntityName,
    String keywords,
    String description,
    Double weight,
    Map<String, Object> attributes,
    String validFromText,
    String validToText,
    String validFromQuote,
    String validToQuote,
    String evidenceQuote,
    Span sourceSpan,
    String sourceTextSha256
) {
    public ExtractedRelation(
        String sourceEntityName,
        String targetEntityName,
        String keywords,
        String description,
        Double weight,
        Map<String, Object> attributes,
        String validFromText,
        String validToText,
        String validFromQuote,
        String validToQuote,
        String evidenceQuote,
        Span sourceSpan
    ) {
        this(sourceEntityName, targetEntityName, keywords, description, weight, attributes,
            validFromText, validToText, validFromQuote, validToQuote, evidenceQuote, sourceSpan, null);
    }

    public ExtractedRelation(String sourceEntityName, String targetEntityName, String keywords,
                             String description, Double weight, Map<String, Object> attributes) {
        this(sourceEntityName, targetEntityName, keywords, description, weight, attributes,
            null, null, null, null, null, null, null);
    }

    public ExtractedRelation withSourceTextSha256(String sha256) {
        return new ExtractedRelation(sourceEntityName, targetEntityName, keywords, description, weight,
            attributes, validFromText, validToText, validFromQuote, validToQuote, evidenceQuote,
            sourceSpan, sha256);
    }

    /** Retains temporal evidence only when both merged rows agree; never combines unrelated dates. */
    public ExtractedRelation withMergedTemporalEvidence(ExtractedRelation left, ExtractedRelation right) {
        if (!left.hasTemporalEvidence()) {
            left = right;
        } else if (!right.hasTemporalEvidence()) {
            right = left;
        }
        if (!Objects.equals(left.validFromText, right.validFromText)
            || !Objects.equals(left.validToText, right.validToText)
            || !Objects.equals(left.validFromQuote, right.validFromQuote)
            || !Objects.equals(left.validToQuote, right.validToQuote)
            || !Objects.equals(left.evidenceQuote, right.evidenceQuote)
            || !Objects.equals(left.sourceSpan, right.sourceSpan)) {
            return new ExtractedRelation(sourceEntityName, targetEntityName, keywords, description, weight,
                attributes, null, null, null, null, null, null, mergedSourceTextSha256(left, right));
        }
        return new ExtractedRelation(sourceEntityName, targetEntityName, keywords, description, weight,
            attributes, left.validFromText, left.validToText, left.validFromQuote, left.validToQuote,
            left.evidenceQuote, left.sourceSpan, mergedSourceTextSha256(left, right));
    }

    /** Rows merged from one chunk share its proof; conflicting proofs are dropped, never combined. */
    private static String mergedSourceTextSha256(ExtractedRelation left, ExtractedRelation right) {
        return Objects.equals(left.sourceTextSha256, right.sourceTextSha256) ? left.sourceTextSha256 : null;
    }
    private boolean hasTemporalEvidence() {
        return validFromText != null || validToText != null || validFromQuote != null || validToQuote != null
            || evidenceQuote != null || sourceSpan != null;
    }

    public ExtractedRelation(
        String sourceEntityName,
        String targetEntityName,
        String keywords,
        String description,
        Double weight
    ) {
        this(sourceEntityName, targetEntityName, keywords, description, weight, Map.of());
    }

    public ExtractedRelation {
        sourceEntityName = requireNonBlank(sourceEntityName, "sourceEntityName");
        targetEntityName = requireNonBlank(targetEntityName, "targetEntityName");
        keywords = requireNonBlank(keywords, "keywords");
        description = description == null ? "" : description.strip();
        weight = weight == null ? 1.0d : weight;
        if (!Double.isFinite(weight)) {
            throw new IllegalArgumentException("weight must be finite");
        }
        attributes = normalizeAttributes(attributes);
        sourceTextSha256 = sourceTextSha256 == null || sourceTextSha256.isBlank() ? null : sourceTextSha256;
    }

    private static Map<String, Object> normalizeAttributes(Map<String, Object> attributes) {
        if (attributes == null || attributes.isEmpty()) {
            return Map.of();
        }
        var sorted = new TreeMap<String, Object>();
        for (var entry : attributes.entrySet()) {
            var key = entry.getKey();
            if (key == null) {
                throw new IllegalArgumentException("attribute key must not be null");
            }
            var value = entry.getValue();
            if (value == null) {
                throw new IllegalArgumentException("attribute value must not be null: " + key);
            }
            sorted.put(key, copyAttributeValue(key, value));
        }
        return Collections.unmodifiableMap(sorted);
    }

    private static Object copyAttributeValue(String key, Object value) {
        if (!(value instanceof List<?> values)) {
            return value;
        }
        for (var element : values) {
            if (element == null) {
                throw new IllegalArgumentException("attribute list value must not contain null: " + key);
            }
        }
        return List.copyOf(values);
    }

    private static String requireNonBlank(String value, String fieldName) {
        Objects.requireNonNull(value, fieldName);
        var normalized = value.strip();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return normalized;
    }
}
