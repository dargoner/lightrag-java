package io.github.lightrag.rdf;

import io.github.lightrag.ontology.Ontology;
import io.github.lightrag.ontology.OntologyCardinality;
import io.github.lightrag.ontology.OntologyConflictPolicy;
import io.github.lightrag.ontology.OntologyEntityType;
import io.github.lightrag.ontology.OntologyPattern;
import io.github.lightrag.ontology.OntologyProperty;
import io.github.lightrag.ontology.OntologyPropertyType;
import io.github.lightrag.ontology.OntologyRelationContract;
import io.github.lightrag.ontology.OntologyRelationType;
import io.github.lightrag.ontology.OntologyRoleConstraint;
import io.github.lightrag.ontology.PropertyConstraints;
import io.github.lightrag.ontology.SourceBinding;
import io.github.lightrag.ontology.rdf.OntologyRdfExporter;
import io.github.lightrag.ontology.rdf.RdfExportOptions;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.TemporalProfile;
import io.github.lightrag.temporal.TemporalProfileKind;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.ValidityRequirement;
import io.github.lightrag.temporal.ValiditySource;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class OntologyRdfRoundTripTest {

    private static final String ONTOLOGY_IRI = "https://example.com/roundtrip";
    private static final RdfExportOptions EXPORT_OPTIONS =
        RdfExportOptions.builder(ONTOLOGY_IRI).build();

    @Test
    void exportThenImportPreservesTheSupportedSubset() {
        Ontology original = sampleOntology();
        String turtle = new OntologyRdfExporter().export(original, EXPORT_OPTIONS);

        ImportResult result = OntologyRdfImporter.importOntology(turtle);
        Ontology expected = original.toCanonical();
        Ontology imported = result.ontology().toCanonical();

        assertThat(imported.version()).isEqualTo(expected.version());
        assertThat(imported.metadata()).isEqualTo(expected.metadata());

        Map<String, OntologyEntityType> importedEntities = imported.entityTypes().stream()
            .collect(Collectors.toMap(OntologyEntityType::identityId, Function.identity()));
        assertThat(importedEntities.keySet())
            .isEqualTo(expected.entityTypes().stream()
                .map(OntologyEntityType::identityId).collect(Collectors.toSet()));
        for (OntologyEntityType expectedType : expected.entityTypes()) {
            OntologyEntityType importedType = importedEntities.get(expectedType.identityId());
            assertThat(importedType.description()).isEqualTo(expectedType.description());
            assertThat(importedType.sourceBinding()).isEqualTo(expectedType.sourceBinding());
            assertThat(importedType.properties())
                .containsExactlyInAnyOrderElementsOf(expectedType.properties());
        }

        Map<String, OntologyRelationType> importedRelations = imported.relationTypes().stream()
            .collect(Collectors.toMap(OntologyRelationType::identityId, Function.identity()));
        assertThat(importedRelations.keySet())
            .isEqualTo(expected.relationTypes().stream()
                .map(OntologyRelationType::identityId).collect(Collectors.toSet()));
        for (OntologyRelationType expectedType : expected.relationTypes()) {
            OntologyRelationType importedType = importedRelations.get(expectedType.identityId());
            assertThat(importedType.description()).isEqualTo(expectedType.description());
            assertThat(importedType.sourceBinding()).isEqualTo(expectedType.sourceBinding());
            assertThat(importedType.properties())
                .containsExactlyInAnyOrderElementsOf(expectedType.properties());
            assertThat(importedType.patterns().stream().map(OntologyPattern::identityId).collect(Collectors.toSet()))
                .isEqualTo(expectedType.patterns().stream().map(OntologyPattern::identityId).collect(Collectors.toSet()));
        }
    }

    @Test
    void exportThenImportPreservesInheritanceAndContracts() {
        Ontology original = contractOntology();
        String turtle = new OntologyRdfExporter().export(original, EXPORT_OPTIONS);

        ImportResult result = OntologyRdfImporter.importOntology(turtle);

        assertThat(result.ontology().toCanonical()).isEqualTo(original.toCanonical());
        assertThat(result.warnings())
            .anyMatch(warning -> warning.startsWith("UNSUPPORTED_CONSTRUCT:")
                && warning.contains("Document"));
    }

    @Test
    void escapedLabelsAndDescriptionsRoundTrip() {
        String label = "Per\"son\\\n\t\u0001";
        String description = "line\\one\nline\ttwo\u007f";
        Ontology original = new Ontology(
            List.of(new OntologyEntityType(label, description, List.of(), null)),
            List.of(),
            null,
            Map.of()
        );

        String turtle = new OntologyRdfExporter().export(original, EXPORT_OPTIONS);
        Ontology imported = OntologyRdfImporter.importOntology(turtle).ontology();

        assertThat(turtle).doesNotContain("\nline\ttwo");
        assertThat(imported.entityTypes()).hasSize(1);
        assertThat(imported.entityTypes().get(0).label()).isEqualTo(label.strip());
        assertThat(imported.entityTypes().get(0).description()).isEqualTo(description.strip());
    }

    @Test
    void exportThenImportPreservesScalarDefaultsNumericEnumsAndListConstraints() {
        List<OntologyProperty> properties = List.of(
            new OntologyProperty(
                "label", OntologyPropertyType.STRING, null,
                new PropertyConstraints(
                    false, null, null, false, List.of("A", "B"), null,
                    null, null, null, null, "A"),
                null),
            new OntologyProperty(
                "count", OntologyPropertyType.INTEGER, null,
                new PropertyConstraints(
                    false, null, null, false, List.of("1", "2"), null,
                    BigDecimal.ONE, new BigDecimal("5"), null, null, 2L),
                null),
            new OntologyProperty(
                "ratio", OntologyPropertyType.FLOAT, null,
                new PropertyConstraints(
                    false, null, null, false, List.of("1", "2.5"), null,
                    new BigDecimal("0.5"), new BigDecimal("9.5"), null, null, 2.5d),
                null),
            new OntologyProperty(
                "active", OntologyPropertyType.BOOLEAN, null,
                new PropertyConstraints(
                    false, null, null, false, List.of("true", "false"), null,
                    null, null, null, null, true),
                null),
            new OntologyProperty(
                "started", OntologyPropertyType.DATE, null,
                new PropertyConstraints(
                    false, null, null, false, null, null,
                    null, null, LocalDate.parse("2000-01-01"),
                    LocalDate.parse("2030-12-31"), LocalDate.parse("2020-01-02")),
                null),
            new OntologyProperty(
                "tags", OntologyPropertyType.LIST, null,
                new PropertyConstraints(
                    true, 2, 3, false, List.of("a", "b"), "[ab]+",
                    null, null, null, null, null),
                null)
        );
        Ontology original = new Ontology(
            List.of(new OntologyEntityType("Widget", null, properties, null)),
            List.of(),
            null,
            Map.of()
        );

        String turtle = new OntologyRdfExporter().export(original, EXPORT_OPTIONS);
        ImportResult result = OntologyRdfImporter.importOntology(turtle);

        assertThat(result.ontology().toCanonical().entityTypes().get(0).properties())
            .containsExactlyInAnyOrderElementsOf(original.toCanonical().entityTypes().get(0).properties());
        assertThat(result.warnings()).noneMatch(warning ->
            warning.contains("UNSUPPORTED_CONSTRUCT") && warning.contains("Widget"));
    }

    @Test
    void exportThenImportPreservesAllScalarDefaultValues() {
        Ontology original = contractOntology();
        String turtle = new OntologyRdfExporter().export(original, EXPORT_OPTIONS);
        Ontology imported = OntologyRdfImporter.importOntology(turtle).ontology().toCanonical();

        OntologyProperty name = imported.entityTypes().stream()
            .filter(type -> type.identityId().equals("person"))
            .findFirst()
            .orElseThrow()
            .properties().stream()
            .filter(property -> property.identityId().equals("name"))
            .findFirst()
            .orElseThrow();
        assertThat(name.constraints().defaultValue()).isEqualTo("Alice");
        assertThat(name.constraints().regex()).isEqualTo("[A-Za-z ]+");
    }

    private static Ontology contractOntology() {
        OntologyProperty age = new OntologyProperty(
            "age",
            OntologyPropertyType.INTEGER,
            null,
            new PropertyConstraints(
                false, null, 1, false, null, null,
                new BigDecimal("0"), new BigDecimal("150"), null, null, null),
            null
        );
        OntologyProperty name = new OntologyProperty(
            "name",
            OntologyPropertyType.STRING,
            null,
            new PropertyConstraints(
                true, null, 1, true, List.of("Alice", "Bob"), "[A-Za-z ]+",
                null, null, null, null, "Alice"),
            null
        );
        OntologyProperty since = new OntologyProperty(
            "since",
            OntologyPropertyType.DATE,
            null,
            new PropertyConstraints(
                true, null, 1, false, null, null, null, null,
                LocalDate.parse("1990-01-01"), null, null),
            null
        );

        OntologyEntityType agent = new OntologyEntityType(
            "Agent", null, List.of(), null, List.of(), true
        );
        OntologyEntityType organization = new OntologyEntityType(
            "Organization", null, List.of(), null
        );
        OntologyEntityType person = new OntologyEntityType(
            "Person", null, List.of(age, name), null, List.of("Agent"), false
        );

        OntologyRelationContract worksAtContract = new OntologyRelationContract(
            Directionality.DIRECTED,
            List.of(
                new OntologyRoleConstraint("SUBJECT", List.of("Person"), 1, 1),
                new OntologyRoleConstraint("OBJECT", List.of("Organization"), 1, 1)
            ),
            List.of("Person"),
            List.of("Organization"),
            new OntologyCardinality(Set.of("SUBJECT"), 1, true),
            new TemporalProfile(
                TemporalProfileKind.STATE_WINDOW,
                ValidityRequirement.REQUIRED,
                TimePrecision.DAY,
                true,
                false,
                ValiditySource.DOCUMENT_ONLY,
                Set.of(DocumentType.LAW, DocumentType.POLICY)
            ),
            OntologyConflictPolicy.PREFER_LATER
        );
        OntologyRelationContract knowsContract = new OntologyRelationContract(
            Directionality.SYMMETRIC, null, List.of(), List.of()
        );

        OntologyRelationType knows = new OntologyRelationType(
            "knows",
            null,
            List.of(
                new OntologyPattern("Person", "Organization"),
                new OntologyPattern("Person", "Person")
            ),
            List.of(),
            null,
            knowsContract
        );
        OntologyRelationType worksAt = new OntologyRelationType(
            "works at",
            null,
            List.of(new OntologyPattern("Person", "Organization")),
            List.of(since),
            null,
            worksAtContract
        );

        return new Ontology(
            List.of(agent, organization, person),
            List.of(knows, worksAt),
            "v2",
            Map.of()
        );
    }

    private static Ontology sampleOntology() {
        OntologyProperty name = new OntologyProperty(
            "name",
            OntologyPropertyType.STRING,
            "full name",
            new SourceBinding("people", "name", null, null, false)
        );
        OntologyProperty age = new OntologyProperty("age", OntologyPropertyType.INTEGER, null, null);
        OntologyProperty tags = new OntologyProperty("tags", OntologyPropertyType.LIST, null, null);

        OntologyEntityType person = new OntologyEntityType(
            "Person",
            "A person",
            List.of(name, age, tags),
            new SourceBinding("people", null, null, null, null)
        );
        OntologyEntityType organization = new OntologyEntityType(
            "Organization",
            "An organization",
            List.of(new OntologyProperty("name", OntologyPropertyType.STRING, "org name", null)),
            null
        );

        OntologyRelationType worksAt = new OntologyRelationType(
            "works at",
            "employment",
            List.of(new OntologyPattern("Person", "Organization")),
            List.of(new OntologyProperty("since", OntologyPropertyType.DATE, "start date", null)),
            new SourceBinding("employments", null, null, null, null)
        );
        OntologyRelationType knows = new OntologyRelationType(
            "knows",
            "social",
            List.of(
                new OntologyPattern("Person", "Person"),
                new OntologyPattern("Person", "Organization")
            ),
            List.of(),
            null
        );

        return new Ontology(
            List.of(person, organization),
            List.of(worksAt, knows),
            "v1",
            Map.of("definitionHash", "hash-1")
        );
    }
}
