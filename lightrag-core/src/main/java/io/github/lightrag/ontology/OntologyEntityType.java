package io.github.lightrag.ontology;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Objects;

/**
 * Entity type declaration in an ontology.
 */
public record OntologyEntityType(
    String label,
    String description,
    List<OntologyProperty> properties,
    SourceBinding sourceBinding,
    @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> parentTypes,
    @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean abstractType
) implements HasIdentity {
    public OntologyEntityType {
        Objects.requireNonNull(label, "label");
        label = label.strip();
        if (label.isEmpty()) {
            throw new IllegalArgumentException("label must not be blank");
        }
        description = description == null ? null : description.strip();
        properties = properties == null ? List.of() : List.copyOf(properties);
        parentTypes = parentTypes == null
            ? List.of()
            : List.copyOf(parentTypes.stream()
                .map(parent -> Objects.requireNonNull(parent, "parentType").strip())
                .filter(parent -> !parent.isEmpty())
                .toList());
    }

    public OntologyEntityType(
        String label,
        String description,
        List<OntologyProperty> properties,
        SourceBinding sourceBinding
    ) {
        this(label, description, properties, sourceBinding, List.of(), false);
    }

    @Override
    public String identityId() {
        return Identity.identityId(label);
    }

    /** Returns a canonical copy whose {@code label} and property names are normalized identity keys. */
    public OntologyEntityType toCanonical() {
        return new OntologyEntityType(
            identityId(),
            description,
            properties.stream().map(OntologyProperty::toCanonical).toList(),
            sourceBinding,
            parentTypes.stream()
                .map(Identity::identityId)
                .distinct()
                .sorted()
                .toList(),
            abstractType
        );
    }
}
