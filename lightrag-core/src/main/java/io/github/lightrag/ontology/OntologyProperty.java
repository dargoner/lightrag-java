package io.github.lightrag.ontology;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Objects;

/**
 * Property declaration for an ontology entity or relation type.
 */
public record OntologyProperty(
    String name,
    OntologyPropertyType type,
    String description,
    @JsonInclude(JsonInclude.Include.NON_NULL) PropertyConstraints constraints,
    SourceBinding sourceBinding
) {
    public OntologyProperty {
        Objects.requireNonNull(name, "name");
        type = type == null ? OntologyPropertyType.STRING : type;
        name = name.strip();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("name must not be blank");
        }
        description = description == null ? null : description.strip();
        constraints = constraints == null || constraints.isEmpty() ? null : constraints.toCanonical();
        if (constraints != null && constraints.defaultValue() != null && type != OntologyPropertyType.LIST) {
            constraints = constraints.withDefaultValue(
                normalizeDefault(constraints.defaultValue(), type));
        }
    }

    private static Object normalizeDefault(Object value, OntologyPropertyType type) {
        Object candidate = value;
        if (type == OntologyPropertyType.DATE && value instanceof java.time.LocalDate date) {
            candidate = date.toString();
        }
        try {
            return AttributeValues.coerce(candidate, type);
        } catch (IllegalArgumentException exception) {
            return value;
        }
    }

    public OntologyProperty(
        String name,
        OntologyPropertyType type,
        String description,
        SourceBinding sourceBinding
    ) {
        this(name, type, description, null, sourceBinding);
    }

    public String identityId() {
        return Identity.identityId(name);
    }

    /** Returns a canonical copy whose {@code name} is the normalized identity key. */
    public OntologyProperty toCanonical() {
        return new OntologyProperty(identityId(), type, description, constraints, sourceBinding);
    }
}
