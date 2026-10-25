package io.github.lightrag.ontology;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Enforces {@link PropertyConstraints} on coerced attribute values.
 *
 * <p>Values reaching this class have already passed {@link AttributeValues#coerce},
 * so the checks here are semantic: enum membership, regular expressions, numeric
 * and date bounds, and element counts. Constraints are enforced in Java; SHACL
 * is only the exchange format.
 */
public final class PropertyConstraintValidator {

    private PropertyConstraintValidator() {}

    /**
     * Checks one coerced value against the property's constraints.
     *
     * @param property the declaration; a {@code null} or unconstrained
     *                 property always passes
     * @param value    the coerced value ({@code List} for LIST properties)
     * @return a violation description, or empty when the value is acceptable
     */
    public static Optional<String> violation(OntologyProperty property, Object value) {
        if (property == null || property.constraints() == null) {
            return Optional.empty();
        }
        PropertyConstraints constraints = property.constraints();
        List<Object> elements = property.type() == OntologyPropertyType.LIST
            ? listElements(value)
            : List.of(value);

        Optional<String> countViolation = countViolation(constraints, elements.size());
        if (countViolation.isPresent()) {
            return countViolation;
        }
        if (constraints.unsatisfiable()) {
            return Optional.of("declarations are contradictory; no value is allowed");
        }
        for (Object element : elements) {
            Optional<String> elementViolation = elementViolation(
                property.type(), constraints, element);
            if (elementViolation.isPresent()) {
                return elementViolation;
            }
        }
        return Optional.empty();
    }

    /** Checks a raw (not yet coerced) value after applying the declared type. */
    public static Optional<String> violationRaw(OntologyProperty property, Object rawValue) {
        if (property == null) {
            return Optional.empty();
        }
        Object coerced;
        try {
            coerced = AttributeValues.coerce(rawValue, property.type());
        } catch (IllegalArgumentException exception) {
            return Optional.of("value cannot be coerced to " + property.type().name());
        }
        return violation(property, coerced);
    }

    private static List<Object> listElements(Object value) {
        if (value instanceof List<?> list) {
            return new ArrayList<>(list);
        }
        return value == null ? List.of() : List.of(value);
    }

    private static Optional<String> countViolation(PropertyConstraints constraints, int count) {
        if (constraints.minCount() != null && count < constraints.minCount()) {
            return Optional.of("count " + count + " is below minCount " + constraints.minCount());
        }
        if (constraints.maxCount() != null
            && constraints.maxCount() != -1
            && count > constraints.maxCount()) {
            return Optional.of("count " + count + " exceeds maxCount " + constraints.maxCount());
        }
        return Optional.empty();
    }

    private static Optional<String> elementViolation(
        OntologyPropertyType type,
        PropertyConstraints constraints,
        Object element
    ) {
        if (constraints.enumValues() != null
            && constraints.enumValues().stream().noneMatch(
                allowed -> enumMatches(type, element, allowed))) {
            return Optional.of("value '" + element + "' is not one of "
                + constraints.enumValues());
        }
        for (String pattern : constraints.patterns()) {
            if (!(element instanceof String text)) {
                return Optional.of("regex constraint applies to string values only");
            }
            try {
                if (!Pattern.compile(pattern).matcher(text).matches()) {
                    return Optional.of("value does not match pattern " + pattern);
                }
            } catch (PatternSyntaxException exception) {
                return Optional.of("constraint regex is invalid: " + exception.getDescription());
            }
        }
        if (constraints.minValue() != null || constraints.maxValue() != null) {
            if (!(element instanceof Number number)) {
                return Optional.of("numeric range constraint applies to numbers only");
            }
            BigDecimal value = new BigDecimal(number.toString());
            if (constraints.minValue() != null && value.compareTo(constraints.minValue()) < 0) {
                return Optional.of("value is below minimum " + constraints.minValue());
            }
            if (constraints.maxValue() != null && value.compareTo(constraints.maxValue()) > 0) {
                return Optional.of("value is above maximum " + constraints.maxValue());
            }
        }
        if (constraints.minDate() != null || constraints.maxDate() != null) {
            LocalDate date;
            try {
                date = LocalDate.parse(String.valueOf(element));
            } catch (DateTimeParseException exception) {
                return Optional.of("value is not an ISO date");
            }
            if (constraints.minDate() != null && date.isBefore(constraints.minDate())) {
                return Optional.of("value is before minimum date " + constraints.minDate());
            }
            if (constraints.maxDate() != null && date.isAfter(constraints.maxDate())) {
                return Optional.of("value is after maximum date " + constraints.maxDate());
            }
        }
        return Optional.empty();
    }

    private static boolean enumMatches(
        OntologyPropertyType type,
        Object element,
        String allowed
    ) {
        if (element == null) {
            return false;
        }
        OntologyPropertyType effective = type == OntologyPropertyType.LIST
            ? inferElementType(element)
            : type;
        if (effective == OntologyPropertyType.INTEGER || effective == OntologyPropertyType.FLOAT) {
            if (!(element instanceof Number number)) {
                return false;
            }
            try {
                return new BigDecimal(number.toString()).compareTo(new BigDecimal(allowed)) == 0;
            } catch (NumberFormatException exception) {
                return false;
            }
        }
        if (effective == OntologyPropertyType.BOOLEAN) {
            return String.valueOf(element).equalsIgnoreCase(allowed.strip());
        }
        if (type == OntologyPropertyType.LIST) {
            // LIST elements are not normalized, so blank padding is significant.
            return String.valueOf(element).equals(allowed);
        }
        return String.valueOf(element).equals(allowed.strip());
    }

    private static OntologyPropertyType inferElementType(Object element) {
        if (element instanceof Number) {
            return OntologyPropertyType.FLOAT;
        }
        if (element instanceof Boolean) {
            return OntologyPropertyType.BOOLEAN;
        }
        return OntologyPropertyType.STRING;
    }
}
