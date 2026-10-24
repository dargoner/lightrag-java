package io.github.lightrag.ontology;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Participant role constraint declared by a relation contract.
 */
public record OntologyRoleConstraint(
    String role,
    List<String> entityTypes,
    int minCount,
    int maxCount
) {
    public OntologyRoleConstraint {
        role = Objects.requireNonNull(role, "role").strip().toUpperCase(Locale.ROOT);
        if (role.isEmpty()) {
            throw new IllegalArgumentException("role must not be blank");
        }
        entityTypes = entityTypes == null
            ? List.of()
            : entityTypes.stream()
                .map(type -> Objects.requireNonNull(type, "entityType").strip())
                .filter(type -> !type.isEmpty())
                .toList();
    }

    public OntologyRoleConstraint(String role, List<String> entityTypes) {
        this(role, entityTypes, 0, -1);
    }

    public OntologyRoleConstraint toCanonical() {
        return new OntologyRoleConstraint(
            role,
            entityTypes.stream()
                .map(Identity::identityId)
                .distinct()
                .sorted()
                .toList(),
            minCount,
            maxCount
        );
    }
}
