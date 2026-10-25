package io.github.lightrag.ontology;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PropertyConstraintsTest {

    @Test
    void normalizesEnumsRegexAndDecimals() {
        PropertyConstraints constraints = new PropertyConstraints(
            false,
            null,
            null,
            false,
            List.of(" b ", "a", "b", "  "),
            "  ",
            new BigDecimal("1.500"),
            new BigDecimal("-2.00"),
            null,
            null,
            null
        );

        assertThat(constraints.enumValues()).containsExactly("  ", " b ", "a", "b");
        assertThat(constraints.regex()).isNull();
        assertThat(constraints.minValue()).isEqualTo(new BigDecimal("1.5"));
        assertThat(constraints.maxValue()).isEqualTo(new BigDecimal("-2"));
    }

    @Test
    void emptyConstraintSetIsCanonicalizedAway() {
        PropertyConstraints constraints = new PropertyConstraints(
            false,
            null,
            null,
            false,
            List.of(),
            " ",
            null,
            null,
            null,
            null,
            null
        );

        assertThat(constraints.isEmpty()).isTrue();
        OntologyProperty property = new OntologyProperty(
            "name", OntologyPropertyType.STRING, null, constraints, null);
        assertThat(property.constraints()).isNull();
    }

    @Test
    void mergeKeepsTheTightestDeclaration() {
        PropertyConstraints left = new PropertyConstraints(
            false,
            0,
            5,
            true,
            List.of("a", "b"),
            "[a-z]+",
            new BigDecimal("1"),
            new BigDecimal("10"),
            LocalDate.parse("2020-01-01"),
            LocalDate.parse("2024-12-31"),
            "a"
        );
        PropertyConstraints right = new PropertyConstraints(
            true,
            2,
            -1,
            false,
            List.of("b", "c"),
            "[a-c]+",
            new BigDecimal("3"),
            new BigDecimal("8"),
            LocalDate.parse("2021-01-01"),
            LocalDate.parse("2023-12-31"),
            "c"
        );

        PropertyConstraints merged = PropertyConstraints.merge(left, right);

        assertThat(merged.required()).isTrue();
        assertThat(merged.minCount()).isEqualTo(2);
        assertThat(merged.maxCount()).isEqualTo(5);
        assertThat(merged.unique()).isTrue();
        assertThat(merged.enumValues()).containsExactly("b");
        assertThat(merged.patterns()).containsExactly("[a-c]+", "[a-z]+");
        assertThat(merged.regex()).isEqualTo("[a-c]+");
        assertThat(merged.minValue()).isEqualTo(new BigDecimal("3"));
        assertThat(merged.maxValue()).isEqualTo(new BigDecimal("8"));
        assertThat(merged.minDate()).isEqualTo(LocalDate.parse("2021-01-01"));
        assertThat(merged.maxDate()).isEqualTo(LocalDate.parse("2023-12-31"));
        assertThat(merged.defaultValue()).isEqualTo("a");
    }

    @Test
    void mergeWithNullReturnsTheOtherSide() {
        PropertyConstraints constraints = new PropertyConstraints(
            true, 1, 1, false, null, null, null, null, null, null, null);

        assertThat(PropertyConstraints.merge(null, constraints)).isSameAs(constraints);
        assertThat(PropertyConstraints.merge(constraints, null)).isSameAs(constraints);
    }

    @Test
    void mergeOfDisjointEnumsProducesAnImpossibleDeclaration() {
        PropertyConstraints left = new PropertyConstraints(
            false, null, null, false, List.of("a"), null, null, null, null, null, null);
        PropertyConstraints right = new PropertyConstraints(
            false, null, null, false, List.of("b"), null, null, null, null, null, null);

        PropertyConstraints merged = PropertyConstraints.merge(left, right);
        assertThat(merged.enumValues()).isNull();
        assertThat(merged.unsatisfiable()).isTrue();
        assertThat(PropertyConstraintValidator.violation(
            new OntologyProperty("value", OntologyPropertyType.STRING, null, merged, null),
            "anything"
        )).isPresent();
    }

    @Test
    void mergedRegexRequiresBothPatternsToMatchTheWholeValue() {
        PropertyConstraints merged = PropertyConstraints.merge(
            new PropertyConstraints(
                false, null, null, false, null, "[a-z]+", null, null, null, null, null),
            new PropertyConstraints(
                false, null, null, false, null, "[a-c]+", null, null, null, null, null)
        );
        OntologyProperty property = new OntologyProperty(
            "value", OntologyPropertyType.STRING, null, merged, null);

        assertThat(PropertyConstraintValidator.violation(property, "abc")).isEmpty();
        assertThat(PropertyConstraintValidator.violation(property, "az!")).isPresent();
        assertThat(PropertyConstraintValidator.violation(property, "a\nb")).isPresent();
    }

    @Test
    void enumIntersectionComparesNumbersByValueForNumericProperties() {
        PropertyConstraints left = new PropertyConstraints(
            false, null, null, false, List.of("1"), null, null, null, null, null, null);
        PropertyConstraints right = new PropertyConstraints(
            false, null, null, false, List.of("1.0"), null, null, null, null, null, null);

        PropertyConstraints merged = PropertyConstraints.merge(
            left, right, OntologyPropertyType.FLOAT);
        assertThat(merged.unsatisfiable()).isFalse();
        assertThat(PropertyConstraintValidator.violation(
            new OntologyProperty("value", OntologyPropertyType.FLOAT, null, merged, null),
            1.0d
        )).isEmpty();
    }

    @Test
    void enumIntersectionStaysExactForStringProperties() {
        PropertyConstraints left = new PropertyConstraints(
            false, null, null, false, List.of("01"), null, null, null, null, null, null);
        PropertyConstraints right = new PropertyConstraints(
            false, null, null, false, List.of("1"), null, null, null, null, null, null);

        PropertyConstraints merged = PropertyConstraints.merge(
            left, right, OntologyPropertyType.STRING);
        assertThat(merged.unsatisfiable()).isTrue();
    }

    @Test
    void stringEnumIntersectionIgnoresBlankPadding() {
        PropertyConstraints left = new PropertyConstraints(
            false, null, null, false, List.of(" active "), null, null, null, null, null, null);
        PropertyConstraints right = new PropertyConstraints(
            false, null, null, false, List.of("active"), null, null, null, null, null, null);

        PropertyConstraints merged = PropertyConstraints.merge(
            left, right, OntologyPropertyType.STRING);
        assertThat(merged.unsatisfiable()).isFalse();
        assertThat(PropertyConstraintValidator.violation(
            new OntologyProperty("value", OntologyPropertyType.STRING, null, merged, null),
            "active"
        )).isEmpty();
    }

    @Test
    void listEnumIntersectionKeepsExactText() {
        PropertyConstraints left = new PropertyConstraints(
            false, null, null, false, List.of(" a "), null, null, null, null, null, null);
        PropertyConstraints right = new PropertyConstraints(
            false, null, null, false, List.of("a"), null, null, null, null, null, null);

        PropertyConstraints merged = PropertyConstraints.merge(
            left, right, OntologyPropertyType.LIST);
        assertThat(merged.unsatisfiable()).isTrue();
    }

    @Test
    void explicitUnsatisfiableStateSurvivesMerge() {
        PropertyConstraints unsatisfiable = new PropertyConstraints(
            false, null, null, false, null, null, null, null, null, null, null, null, true);
        PropertyConstraints plain = new PropertyConstraints(
            false, null, null, false, null, "a", null, null, null, null, null);

        PropertyConstraints merged = PropertyConstraints.merge(unsatisfiable, plain);
        assertThat(merged.unsatisfiable()).isTrue();
        assertThat(merged.patterns()).containsExactly("a");
    }

    @Test
    void captureGroupsAndBackreferencesStayIndependentPerPattern() {
        PropertyConstraints merged = PropertyConstraints.merge(
            new PropertyConstraints(
                false, null, null, false, null, "a(b)", null, null, null, null, null),
            new PropertyConstraints(
                false, null, null, false, null, "(.)\\1", null, null, null, null, null)
        );
        OntologyProperty property = new OntologyProperty(
            "value", OntologyPropertyType.STRING, null, merged, null);

        assertThat(merged.patterns()).containsExactly("(.)\\1", "a(b)");
        // The left pattern accepts "ab" but the right one does not.
        assertThat(PropertyConstraintValidator.violation(property, "ab")).isPresent();
        assertThat(PropertyConstraintValidator.violation(property, "aa")).isPresent();
    }

    @Test
    void duplicateNamedGroupsRemainSeparateCompiledPatterns() {
        PropertyConstraints merged = PropertyConstraints.merge(
            new PropertyConstraints(
                false, null, null, false, null, "(?<x>a)", null, null, null, null, null),
            new PropertyConstraints(
                false, null, null, false, null, "(?<x>a+)", null, null, null, null, null)
        );
        OntologyProperty property = new OntologyProperty(
            "value", OntologyPropertyType.STRING, null, merged, null);

        assertThat(merged.patterns()).containsExactly("(?<x>a)", "(?<x>a+)");
        assertThat(PropertyConstraintValidator.violation(property, "a")).isEmpty();
        assertThat(PropertyConstraintValidator.violation(property, "b")).isPresent();
    }

    @Test
    void multiPatternSetsSurviveJson() {
        OntologyProperty code = new OntologyProperty(
            "code",
            OntologyPropertyType.STRING,
            null,
            new PropertyConstraints(
                true, null, null, false, null, "[a-z]+", null, null, null, null, null,
                List.of("[a-c]+"), false),
            null
        );
        Ontology ontology = new Ontology(
            List.of(new OntologyEntityType("Person", null, List.of(code), null)),
            List.of(),
            null,
            Map.of()
        );

        String json = OntologyJsonCodec.write(ontology);
        assertThat(json).contains("\"additionalRegexes\"");

        Ontology parsed = OntologyJsonCodec.read(json);
        assertThat(parsed.entityTypes().get(0).properties())
            .containsExactlyInAnyOrderElementsOf(ontology.entityTypes().get(0).properties());
        assertThat(parsed.entityTypes().get(0).properties().get(0).constraints().patterns())
            .containsExactly("[a-c]+", "[a-z]+");
    }

    @Test
    void legacyJsonWithoutNewFieldsReadsAsUnconstrainedDefaults() {
        PropertyConstraints constraints = new PropertyConstraints(
            false, null, null, false, null, "[a-z]+", null, null, null, null, null);

        assertThat(constraints.additionalRegexes()).isNull();
        assertThat(constraints.unsatisfiable()).isFalse();

        OntologyProperty property = new OntologyProperty(
            "code", OntologyPropertyType.STRING, null, constraints, null);
        Ontology ontology = new Ontology(
            List.of(new OntologyEntityType("Person", null, List.of(property), null)),
            List.of(),
            null,
            Map.of()
        );
        String legacyJson = OntologyJsonCodec.write(ontology);
        assertThat(legacyJson).doesNotContain("additionalRegexes").doesNotContain("unsatisfiable");

        Ontology parsed = OntologyJsonCodec.read(legacyJson);
        PropertyConstraints read = parsed.entityTypes().get(0).properties().get(0).constraints();
        assertThat(read.patterns()).containsExactly("[a-z]+");
        assertThat(read.unsatisfiable()).isFalse();
    }
}
