package io.github.lightrag.ontology;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Objects;

/**
 * Relation type declaration in an ontology.
 */
public record OntologyRelationType(
    String label,
    String description,
    List<OntologyPattern> patterns,
    List<OntologyProperty> properties,
    SourceBinding sourceBinding,
    @JsonInclude(JsonInclude.Include.NON_NULL) OntologyRelationContract contract
) implements HasIdentity {
    public OntologyRelationType {
        Objects.requireNonNull(label, "label");
        label = label.strip();
        if (label.isEmpty()) {
            throw new IllegalArgumentException("label must not be blank");
        }
        description = description == null ? null : description.strip();
        patterns = patterns == null ? List.of() : List.copyOf(patterns);
        properties = properties == null ? List.of() : List.copyOf(properties);
    }

    public OntologyRelationType(
        String label,
        String description,
        List<OntologyPattern> patterns,
        List<OntologyProperty> properties,
        SourceBinding sourceBinding
    ) {
        this(label, description, patterns, properties, sourceBinding, null);
    }

    @Override
    public String identityId() {
        return Identity.identityId(label);
    }

    /** Returns a canonical copy whose {@code label}, pattern labels, and property names are normalized identity keys. */
    public OntologyRelationType toCanonical() {
        return new OntologyRelationType(
            identityId(),
            description,
            patterns.stream().map(OntologyPattern::toCanonical).toList(),
            properties.stream().map(OntologyProperty::toCanonical).toList(),
            sourceBinding,
            contract == null ? null : contract.toCanonical()
        );
    }
}
