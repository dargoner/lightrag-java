package io.github.lightrag.temporal;

import java.util.Objects;

/**
 * A named participant of a relation assertion. First release requires exactly one SUBJECT and one OBJECT.
 */
public record AssertionParticipant(String role, String entityId, int ordinal, String entityType) {

    public static final String SUBJECT = "SUBJECT";
    public static final String OBJECT = "OBJECT";
    public static final String AUXILIARY_PREFIX = "AUXILIARY_";

    public AssertionParticipant {
        role = Objects.requireNonNull(role, "role").strip().toUpperCase(java.util.Locale.ROOT);
        entityId = Objects.requireNonNull(entityId, "entityId").strip();
        if (role.isEmpty()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.ASSERTION_PARTICIPANT_INVALID,
                "participant role must not be blank"
            );
        }
        if (entityId.isEmpty()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.ASSERTION_PARTICIPANT_INVALID,
                "participant entityId must not be blank"
            );
        }
        if (ordinal < 0) {
            throw new TemporalValidationException(
                TemporalDiagnostics.ASSERTION_PARTICIPANT_INVALID,
                "participant ordinal must be non-negative"
            );
        }
        entityType = entityType == null ? null : entityType.strip();
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isSubject() {
        return SUBJECT.equals(role);
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isObject() {
        return OBJECT.equals(role);
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isIdentityRole() {
        return isSubject() || isObject();
    }
}
