package io.github.lightrag.ontology;

import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * Logical-fact cardinality constraint declared by a relation contract.
 */
public record OntologyCardinality(Set<String> keyRoles, int maxCount, boolean perTimePoint) {
    public OntologyCardinality {
        keyRoles = keyRoles == null
            ? Set.of()
            : java.util.Collections.unmodifiableSet(new TreeSet<>(keyRoles.stream()
                .map(role -> role.strip().toUpperCase(Locale.ROOT))
                .toList()));
    }

    public OntologyCardinality(Set<String> keyRoles, boolean perTimePoint) {
        this(keyRoles, 1, perTimePoint);
    }

    public OntologyCardinality toCanonical() {
        return this;
    }
}
