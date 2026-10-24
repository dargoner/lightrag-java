package io.github.lightrag.temporal;

import java.util.Objects;

/**
 * Structured patch applied by a CORRECT event.
 */
public record EventCorrection(String field, String oldValueJson, String newValueJson) {

    public static final String FIELD_EFFECTIVE_AT = "effectiveAt";
    public static final String FIELD_EFFECTIVE_TO = "effectiveTo";
    public static final String FIELD_OVERRIDE_DOCUMENT_WINDOW = "overrideDocumentWindow";
    public static final String FIELD_PRECISION = "precision";

    public EventCorrection {
        field = Objects.requireNonNull(field, "field").strip();
        newValueJson = Objects.requireNonNull(newValueJson, "newValueJson");
        if (!isSupportedField(field)) {
            throw new TemporalValidationException(
                TemporalDiagnostics.CORRECTION_FIELD_UNSUPPORTED,
                "unsupported correction field: " + field
            );
        }
    }

    public static boolean isSupportedField(String field) {
        return FIELD_EFFECTIVE_AT.equals(field)
            || FIELD_EFFECTIVE_TO.equals(field)
            || FIELD_OVERRIDE_DOCUMENT_WINDOW.equals(field)
            || FIELD_PRECISION.equals(field);
    }
}
