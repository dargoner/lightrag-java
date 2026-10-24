package io.github.lightrag.temporal;

import java.util.Objects;
import java.util.Set;

/**
 * Normalized temporal profile declared by an ontology relation type.
 */
public record TemporalProfile(
    TemporalProfileKind kind,
    ValidityRequirement validity,
    TimePrecision defaultPrecision,
    boolean openEndedAllowed,
    boolean unknownAllowed,
    ValiditySource validitySource,
    Set<DocumentType> documentTypes
) {
    public TemporalProfile {
        kind = Objects.requireNonNull(kind, "kind");
        validity = validity == null ? ValidityRequirement.OPTIONAL : validity;
        defaultPrecision = defaultPrecision == null ? TimePrecision.UNKNOWN : defaultPrecision;
        validitySource = validitySource == null ? ValiditySource.ASSERTION_ONLY : validitySource;
        documentTypes = documentTypes == null ? Set.of() : Set.copyOf(documentTypes);
        if (kind == TemporalProfileKind.TIMELESS) {
            if (validity != ValidityRequirement.FORBIDDEN) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.UNSUPPORTED_VALIDITY_SOURCE,
                    "TIMELESS profile requires validity=FORBIDDEN"
                );
            }
            if (validitySource != ValiditySource.ASSERTION_ONLY) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.UNSUPPORTED_VALIDITY_SOURCE,
                    "TIMELESS profile cannot inherit document validity"
                );
            }
        } else if (validity == ValidityRequirement.FORBIDDEN) {
            throw new TemporalValidationException(
                TemporalDiagnostics.UNSUPPORTED_VALIDITY_SOURCE,
                kind + " profile cannot forbid validity"
            );
        }
        if (validitySource.isDocumentScoped() && documentTypes.isEmpty()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.UNSUPPORTED_VALIDITY_SOURCE,
                "document-scoped validity requires at least one document type"
            );
        }
    }

    public Set<TimeKind> allowedKinds() {
        return switch (kind) {
            case STATE_WINDOW -> Set.of(TimeKind.STATE);
            case EVENT_BUCKET -> Set.of(TimeKind.EVENT);
            case PLAN_WINDOW -> Set.of(TimeKind.PLAN, TimeKind.STATE);
            case TIMELESS -> Set.of(TimeKind.TIMELESS);
        };
    }

    public TimeKind defaultKind() {
        return kind == TemporalProfileKind.PLAN_WINDOW ? TimeKind.PLAN : allowedKinds().iterator().next();
    }

    public boolean futurePlanAllowed() {
        return kind == TemporalProfileKind.PLAN_WINDOW;
    }

    public static TemporalProfile stateWindow(TimePrecision precision) {
        return new TemporalProfile(
            TemporalProfileKind.STATE_WINDOW, ValidityRequirement.OPTIONAL, precision,
            true, true, ValiditySource.ASSERTION_ONLY, Set.of()
        );
    }

    public static TemporalProfile timeless() {
        return new TemporalProfile(
            TemporalProfileKind.TIMELESS, ValidityRequirement.FORBIDDEN, TimePrecision.UNKNOWN,
            false, false, ValiditySource.ASSERTION_ONLY, Set.of()
        );
    }
}
