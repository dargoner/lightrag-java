package io.github.lightrag.temporal.extraction;

import java.util.Objects;

/**
 * Non-throwing diagnostic produced while normalizing or validating an extraction.
 */
public record ExtractionDiagnostic(String code, String message) {

    public static final String EXTRACTION_TIME_UNPARSED = "EXTRACTION_TIME_UNPARSED";
    public static final String EXTRACTION_TIME_INVALID = "EXTRACTION_TIME_INVALID";
    public static final String EXTRACTION_TIME_ZONE_INVALID = "EXTRACTION_TIME_ZONE_INVALID";
    public static final String EXTRACTION_TIME_RANGE_INVALID = "EXTRACTION_TIME_RANGE_INVALID";
    public static final String EXTRACTION_TIME_UNKNOWN = "EXTRACTION_TIME_UNKNOWN";
    public static final String EXTRACTION_ATTRIBUTE_REQUIRED = "EXTRACTION_ATTRIBUTE_REQUIRED";
    public static final String EXTRACTION_PROFILE_KIND_MISMATCH = "EXTRACTION_PROFILE_KIND_MISMATCH";

    public ExtractionDiagnostic {
        code = Objects.requireNonNull(code, "code").strip();
        message = message == null ? "" : message.strip();
        if (code.isEmpty()) {
            throw new IllegalArgumentException("diagnostic code must not be blank");
        }
    }

    public static ExtractionDiagnostic of(String code, String message) {
        return new ExtractionDiagnostic(code, message);
    }
}
