package io.github.lightrag.temporal.assertion;

import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalValidationException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Function-dependency scope for cardinality admission. {@code keyRoles} may be a subset of
 * {@code {SUBJECT, OBJECT}} and decides "counted per whom", not the fact identity.
 */
public record CardinalityRule(
    String relationType,
    Set<String> keyRoles,
    Cardinality cardinality,
    boolean perTimePoint
) {
    public CardinalityRule {
        Objects.requireNonNull(relationType, "relationType");
        relationType = relationType.strip();
        if (relationType.isEmpty()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_MISSING_TIME,
                "relationType must not be blank"
            );
        }
        cardinality = Objects.requireNonNull(cardinality, "cardinality");
        Set<String> normalized = new LinkedHashSet<>();
        if (keyRoles != null) {
            for (String role : keyRoles) {
                if (role == null) {
                    continue;
                }
                String stripped = role.strip().toUpperCase(Locale.ROOT);
                if (!stripped.isEmpty()) {
                    normalized.add(stripped);
                }
            }
        }
        if (normalized.isEmpty()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.ASSERTION_PARTICIPANT_INVALID,
                "cardinality keyRoles must not be empty"
            );
        }
        keyRoles = Collections.unmodifiableSet(normalized);
    }
}
