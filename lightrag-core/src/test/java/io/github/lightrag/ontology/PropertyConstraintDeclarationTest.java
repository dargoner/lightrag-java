package io.github.lightrag.ontology;

import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalValidationException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PropertyConstraintDeclarationTest {

    private static Ontology ontologyWith(OntologyProperty property) {
        return new Ontology(
            List.of(new OntologyEntityType("Person", null, List.of(property), null)),
            List.of(),
            null,
            Map.of()
        );
    }

    private static OntologyProperty property(
        OntologyPropertyType type,
        PropertyConstraints constraints
    ) {
        return new OntologyProperty("value", type, null, constraints, null);
    }

    @Test
    void acceptsConsistentConstraints() {
        OntologyProperty property = property(
            OntologyPropertyType.INTEGER,
            new PropertyConstraints(
                true, 1, 1, false, List.of("1", "2"), null,
                BigDecimal.ONE, BigDecimal.TEN, null, null, "1")
        );

        assertThatCode(() -> OntologyStructureValidator.validate(ontologyWith(property)))
            .doesNotThrowAnyException();
    }

    @Test
    void rejectsInvalidRegex() {
        OntologyProperty property = property(
            OntologyPropertyType.STRING,
            new PropertyConstraints(
                false, null, null, false, null, "[unclosed",
                null, null, null, null, null)
        );

        assertThatThrownBy(() -> OntologyStructureValidator.validate(ontologyWith(property)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("not a valid pattern");
    }

    @Test
    void rejectsUniqueOnListAsUnsupported() {
        OntologyProperty property = property(
            OntologyPropertyType.LIST,
            new PropertyConstraints(
                false, null, null, true, null, null,
                null, null, null, null, null)
        );

        assertThatThrownBy(() -> OntologyStructureValidator.validate(ontologyWith(property)))
            .isInstanceOf(TemporalValidationException.class)
            .hasMessageContaining(TemporalDiagnostics.UNSUPPORTED_CONSTRAINT)
            .hasMessageContaining("unique");
    }

    @Test
    void rejectsRequiredAndMinCountDisagreement() {
        OntologyProperty property = property(
            OntologyPropertyType.STRING,
            new PropertyConstraints(
                false, 1, 1, false, null, null,
                null, null, null, null, null)
        );

        assertThatThrownBy(() -> OntologyStructureValidator.validate(ontologyWith(property)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("required and minCount disagree");
    }

    @Test
    void rejectsScalarCardinalityBeyondOne() {
        OntologyProperty property = property(
            OntologyPropertyType.STRING,
            new PropertyConstraints(
                false, null, 2, false, null, null,
                null, null, null, null, null)
        );

        assertThatThrownBy(() -> OntologyStructureValidator.validate(ontologyWith(property)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("scalar properties allow maxCount 1 only");
    }

    @Test
    void rejectsInvertedRanges() {
        OntologyProperty property = property(
            OntologyPropertyType.DATE,
            new PropertyConstraints(
                false, null, null, false, null, null, null, null,
                LocalDate.parse("2024-01-01"), LocalDate.parse("2020-01-01"), null)
        );

        assertThatThrownBy(() -> OntologyStructureValidator.validate(ontologyWith(property)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("minimum date exceeds maximum date");
    }

    @Test
    void rejectsBoundsThatDoNotMatchTheValueType() {
        OntologyProperty numeric = property(
            OntologyPropertyType.STRING,
            new PropertyConstraints(
                false, null, null, false, null, null,
                BigDecimal.ONE, null, null, null, null)
        );
        OntologyProperty date = property(
            OntologyPropertyType.INTEGER,
            new PropertyConstraints(
                false, null, null, false, null, null, null, null,
                LocalDate.parse("2020-01-01"), null, null)
        );

        assertThatThrownBy(() -> OntologyStructureValidator.validate(ontologyWith(numeric)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("numeric bounds");
        assertThatThrownBy(() -> OntologyStructureValidator.validate(ontologyWith(date)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("date bounds");
    }

    @Test
    void rejectsEnumValuesAndDefaultsThatDoNotMatchTheType() {
        OntologyProperty badEnum = property(
            OntologyPropertyType.INTEGER,
            new PropertyConstraints(
                false, null, null, false, List.of("abc"), null,
                null, null, null, null, null)
        );
        OntologyProperty badDefault = property(
            OntologyPropertyType.BOOLEAN,
            new PropertyConstraints(
                false, null, null, false, null, null,
                null, null, null, null, "maybe")
        );

        assertThatThrownBy(() -> OntologyStructureValidator.validate(ontologyWith(badEnum)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("enum value");
        assertThatThrownBy(() -> OntologyStructureValidator.validate(ontologyWith(badDefault)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("default value does not match type");
    }
}
