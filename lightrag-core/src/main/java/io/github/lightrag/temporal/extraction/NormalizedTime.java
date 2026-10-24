package io.github.lightrag.temporal.extraction;

import io.github.lightrag.temporal.DocumentValiditySnapshot;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.ValiditySource;

import java.time.Instant;
import java.util.List;

/**
 * Result of applying the extraction contract and document validity to a raw temporal expression.
 */
public record NormalizedTime(
    Instant validFrom,
    Instant validTo,
    Instant textValidFrom,
    Instant textValidTo,
    TimeKind timeKind,
    TimePrecision precision,
    String timeZone,
    boolean timeUnknown,
    ValiditySource validitySource,
    DocumentValiditySnapshot snapshot,
    List<ExtractionDiagnostic> diagnostics
) {
    public NormalizedTime {
        timeKind = timeKind == null ? TimeKind.STATE : timeKind;
        precision = precision == null ? TimePrecision.UNKNOWN : precision;
        validitySource = validitySource == null ? ValiditySource.ASSERTION_ONLY : validitySource;
        diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
    }
}
