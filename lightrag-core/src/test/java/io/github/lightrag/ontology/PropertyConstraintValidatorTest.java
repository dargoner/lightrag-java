package io.github.lightrag.ontology;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PropertyConstraintValidatorTest {

    private static OntologyProperty property(
        OntologyPropertyType type,
        PropertyConstraints constraints
    ) {
        return new OntologyProperty("value", type, null, constraints, null);
    }

    @Test
    void unconstrainedPropertiesAlwaysPass() {
        assertThat(PropertyConstraintValidator.violation(
            new OntologyProperty("value", OntologyPropertyType.STRING, null, null),
            "anything"
        )).isEmpty();
        assertThat(PropertyConstraintValidator.violation(null, "anything")).isEmpty();
    }

    @Test
    void enforcesEnumMembershipCaseSensitivelyForStrings() {
        OntologyProperty closed = property(
            OntologyPropertyType.STRING,
            new PropertyConstraints(
                false, null, null, false, List.of("ACTIVE", "INACTIVE"),
                null, null, null, null, null, null)
        );

        assertThat(PropertyConstraintValidator.violation(closed, "ACTIVE")).isEmpty();
        assertThat(PropertyConstraintValidator.violation(closed, "active"))
            .hasValueSatisfying(message -> assertThat(message).contains("not one of"));
    }

    @Test
    void comparesNumericEnumsByValue() {
        OntologyProperty closed = property(
            OntologyPropertyType.INTEGER,
            new PropertyConstraints(
                false, null, null, false, List.of("1", "2"),
                null, null, null, null, null, null)
        );

        assertThat(PropertyConstraintValidator.violation(closed, 1L)).isEmpty();
        assertThat(PropertyConstraintValidator.violation(closed, 3L)).isPresent();
    }

    @Test
    void enforcesRegexAndNumericAndDateBounds() {
        OntologyProperty code = property(
            OntologyPropertyType.STRING,
            new PropertyConstraints(
                false, null, null, false, null, "[A-Z]{2}[0-9]+",
                null, null, null, null, null)
        );
        assertThat(PropertyConstraintValidator.violation(code, "AB12")).isEmpty();
        assertThat(PropertyConstraintValidator.violation(code, "ab12")).isPresent();

        OntologyProperty score = property(
            OntologyPropertyType.FLOAT,
            new PropertyConstraints(
                false, null, null, false, null, null,
                new BigDecimal("1.5"), new BigDecimal("9.5"), null, null, null)
        );
        assertThat(PropertyConstraintValidator.violation(score, 1.5d)).isEmpty();
        assertThat(PropertyConstraintValidator.violation(score, 1.4d)).isPresent();
        assertThat(PropertyConstraintValidator.violation(score, 9.6d)).isPresent();

        OntologyProperty signed = property(
            OntologyPropertyType.DATE,
            new PropertyConstraints(
                false, null, null, false, null, null,
                null, null, LocalDate.parse("2020-01-01"),
                LocalDate.parse("2024-12-31"), null)
        );
        assertThat(PropertyConstraintValidator.violation(signed, "2022-06-01")).isEmpty();
        assertThat(PropertyConstraintValidator.violation(signed, "2019-12-31")).isPresent();
        assertThat(PropertyConstraintValidator.violation(signed, "2025-01-01")).isPresent();
    }

    @Test
    void listConstraintsApplyPerElementAndToCount() {
        OntologyProperty tags = property(
            OntologyPropertyType.LIST,
            new PropertyConstraints(
                false, 1, 2, false, List.of("a", "b"), "[ab]+",
                null, null, null, null, null)
        );

        assertThat(PropertyConstraintValidator.violation(tags, List.of("a", "b"))).isEmpty();
        assertThat(PropertyConstraintValidator.violation(tags, List.of())).isPresent();
        assertThat(PropertyConstraintValidator.violation(tags, List.of("a", "b", "a")))
            .isPresent();
        assertThat(PropertyConstraintValidator.violation(tags, List.of("a", "c")))
            .isPresent();
    }

    @Test
    void rawValuesAreCoercedBeforeValidation() {
        OntologyProperty score = property(
            OntologyPropertyType.INTEGER,
            new PropertyConstraints(
                false, null, null, false, null, null,
                BigDecimal.ONE, BigDecimal.TEN, null, null, null)
        );

        assertThat(PropertyConstraintValidator.violationRaw(score, "5")).isEmpty();
        assertThat(PropertyConstraintValidator.violationRaw(score, "50")).isPresent();
        assertThat(PropertyConstraintValidator.violationRaw(score, "not-a-number")).isPresent();
    }
}
