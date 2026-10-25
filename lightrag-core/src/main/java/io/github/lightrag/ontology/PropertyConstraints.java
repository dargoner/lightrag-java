package io.github.lightrag.ontology;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Data constraints declared on an ontology property.
 *
 * <p>Constraints are optional; {@code null} on {@link OntologyProperty} means
 * the property is unconstrained. The record normalizes its inputs so that two
 * equal declarations always serialize identically: blank regexes are dropped,
 * enum values keep their exact text (LIST elements are not normalized at
 * execution time), de-duplicated and sorted, and numeric bounds lose trailing
 * zeros.
 *
 * <p>Constraint execution happens in Java, not through SHACL: SHACL is the
 * exchange format. {@link OntologyStructureValidator} rejects impossible
 * declarations, and {@link PropertyConstraintValidator} enforces values before
 * they are materialized.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PropertyConstraints(
    boolean required,
    Integer minCount,
    Integer maxCount,
    boolean unique,
    List<String> enumValues,
    String regex,
    BigDecimal minValue,
    BigDecimal maxValue,
    LocalDate minDate,
    LocalDate maxDate,
    Object defaultValue,
    List<String> additionalRegexes,
    @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean unsatisfiable
) {

    public PropertyConstraints(
        boolean required,
        Integer minCount,
        Integer maxCount,
        boolean unique,
        List<String> enumValues,
        String regex,
        BigDecimal minValue,
        BigDecimal maxValue,
        LocalDate minDate,
        LocalDate maxDate,
        Object defaultValue
    ) {
        this(
            required,
            minCount,
            maxCount,
            unique,
            enumValues,
            regex,
            minValue,
            maxValue,
            minDate,
            maxDate,
            defaultValue,
            null,
            false
        );
    }

    /**
     * Merging two declarations keeps every pattern; a single Java pattern cannot express the
     * intersection of two arbitrary regular expressions without changing their meaning.
     */
    public List<String> patterns() {
        List<String> patterns = new ArrayList<>();
        if (regex != null) {
            patterns.add(regex);
        }
        if (additionalRegexes != null) {
            patterns.addAll(additionalRegexes);
        }
        return List.copyOf(patterns);
    }

    public PropertyConstraints {
        enumValues = normalizeEnumValues(enumValues);
        List<String> canonicalPatterns = normalizePatterns(regex, additionalRegexes);
        regex = canonicalPatterns.isEmpty() ? null : canonicalPatterns.get(0);
        additionalRegexes = canonicalPatterns.size() <= 1
            ? null
            : List.copyOf(canonicalPatterns.subList(1, canonicalPatterns.size()));
        minValue = normalizeDecimal(minValue);
        maxValue = normalizeDecimal(maxValue);
    }

    /** Returns the tightest combination of two declarations for the same property. */
    public static PropertyConstraints merge(PropertyConstraints left, PropertyConstraints right) {
        return merge(left, right, null);
    }

    /**
     * Returns the tightest combination of two declarations for the same property,
     * comparing enum members with the semantics their declared type will use at
     * execution time. Without a type, members compare by exact text.
     */
    public static PropertyConstraints merge(
        PropertyConstraints left,
        PropertyConstraints right,
        OntologyPropertyType type
    ) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        List<String> patterns = mergePatterns(left.patterns(), right.patterns());
        List<String> mergedEnums = intersectEnums(left.enumValues, right.enumValues, type);
        boolean unsatisfiable = left.unsatisfiable
            || right.unsatisfiable
            || (left.enumValues != null
                && right.enumValues != null
                && mergedEnums.isEmpty());
        return new PropertyConstraints(
            left.required || right.required,
            maxNullable(left.minCount, right.minCount),
            minNullable(left.maxCount, right.maxCount, true),
            left.unique || right.unique,
            mergedEnums == null || mergedEnums.isEmpty() ? null : mergedEnums,
            patterns.isEmpty() ? null : patterns.get(0),
            maxDecimal(left.minValue, right.minValue),
            minDecimal(left.maxValue, right.maxValue),
            maxDate(left.minDate, right.minDate),
            minDate(left.maxDate, right.maxDate),
            left.defaultValue != null ? left.defaultValue : right.defaultValue,
            patterns.size() <= 1 ? null : List.copyOf(patterns.subList(1, patterns.size())),
            unsatisfiable
        );
    }

    /** Returns {@code true} when no constraint is declared. */
    @JsonIgnore
    public boolean isEmpty() {
        return !required
            && minCount == null
            && maxCount == null
            && !unique
            && enumValues == null
            && regex == null
            && minValue == null
            && maxValue == null
            && minDate == null
            && maxDate == null
            && defaultValue == null
            && (additionalRegexes == null || additionalRegexes.isEmpty())
            && !unsatisfiable;
    }

    /** Returns the declaration normalized for hashing and persistence. */
    public PropertyConstraints toCanonical() {
        return this;
    }

    /** Returns the same declaration with a different pattern list. */
    public PropertyConstraints withPatterns(List<String> patterns) {
        List<String> replacement = patterns == null ? List.of() : patterns;
        return new PropertyConstraints(
            required,
            minCount,
            maxCount,
            unique,
            enumValues,
            replacement.isEmpty() ? null : replacement.get(0),
            minValue,
            maxValue,
            minDate,
            maxDate,
            defaultValue,
            replacement.size() <= 1
                ? null
                : List.copyOf(replacement.subList(1, replacement.size())),
            unsatisfiable
        );
    }

    /** Validates every compiled regex, throwing for an invalid pattern. */
    public void validateRegex() {
        for (String pattern : patterns()) {
            try {
                Pattern.compile(pattern);
            } catch (PatternSyntaxException exception) {
                throw new IllegalArgumentException(
                    "Property constraint regex is not a valid pattern: "
                        + exception.getDescription(),
                    exception
                );
            }
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /**
     * Keeps every pattern, de-duplicated and sorted so an equal constraint set always
     * serializes identically regardless of the order it was declared or imported in.
     */
    private static List<String> normalizePatterns(String primary, List<String> extra) {
        java.util.TreeSet<String> normalized = new java.util.TreeSet<>();
        String first = blankToNull(primary);
        if (first != null) {
            normalized.add(first);
        }
        if (extra != null) {
            for (String value : extra) {
                String pattern = blankToNull(value);
                if (pattern != null) {
                    normalized.add(pattern);
                }
            }
        }
        return List.copyOf(normalized);
    }

    private static List<String> mergePatterns(List<String> left, List<String> right) {
        LinkedHashSet<String> merged = new LinkedHashSet<>(left);
        merged.addAll(right);
        return List.copyOf(merged);
    }

    private static List<String> normalizeEnumValues(List<String> values) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String value : values) {
            if (value != null) {
                normalized.add(value);
            }
        }
        if (normalized.isEmpty()) {
            return null;
        }
        return List.copyOf(new java.util.TreeSet<>(normalized));
    }

    private static BigDecimal normalizeDecimal(BigDecimal value) {
        if (value == null) {
            return null;
        }
        BigDecimal stripped = value.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
    }

    private static Integer maxNullable(Integer left, Integer right) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        return Math.max(left, right);
    }

    /** For maxCount, {@code -1} means unbounded, so it must lose against any finite bound. */
    private static Integer minNullable(Integer left, Integer right, boolean unboundedIsNegativeOne) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        if (unboundedIsNegativeOne) {
            if (left == -1) {
                return right;
            }
            if (right == -1) {
                return left;
            }
        }
        return Math.min(left, right);
    }

    private static List<String> intersectEnums(
        List<String> left,
        List<String> right,
        OntologyPropertyType type
    ) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        List<String> intersection = new ArrayList<>();
        for (String value : left) {
            for (String candidate : right) {
                if (enumValuesEqual(value, candidate, type)) {
                    intersection.add(value);
                    break;
                }
            }
        }
        return List.copyOf(intersection);
    }

    /**
     * Compares two enum declarations the way the executor does: numerically for
     * numeric properties, case-insensitively for booleans, with surrounding
     * blanks ignored for stripped STRING scalars, and by exact text otherwise.
     * LIST has no declared element type and the comparison at execution time
     * depends on each element's runtime type, so only an exact text match is
     * guaranteed to hold for every element; anything looser would accept values
     * one of the declarations rejects.
     */
    private static boolean enumValuesEqual(
        String left,
        String right,
        OntologyPropertyType type
    ) {
        if (left.equals(right)) {
            return true;
        }
        if (type == null || type == OntologyPropertyType.LIST) {
            // LIST elements keep their exact text, so only an exact match is guaranteed.
            return false;
        }
        if (type == OntologyPropertyType.STRING) {
            // Scalars are stripped by AttributeValues.coerce, so surrounding blanks
            // cannot distinguish two STRING members.
            return left.strip().equals(right.strip());
        }
        if (type == OntologyPropertyType.DATE) {
            return false;
        }
        if (type == OntologyPropertyType.BOOLEAN) {
            Boolean leftBoolean = parseBooleanLiteral(left);
            Boolean rightBoolean = parseBooleanLiteral(right);
            return leftBoolean != null && leftBoolean.equals(rightBoolean);
        }
        BigDecimal leftNumber = parseDecimalLiteral(left);
        BigDecimal rightNumber = parseDecimalLiteral(right);
        return leftNumber != null
            && rightNumber != null
            && leftNumber.compareTo(rightNumber) == 0;
    }

    private static Boolean parseBooleanLiteral(String value) {
        return switch (value.strip().toLowerCase(java.util.Locale.ROOT)) {
            case "true" -> Boolean.TRUE;
            case "false" -> Boolean.FALSE;
            default -> null;
        };
    }

    private static BigDecimal parseDecimalLiteral(String value) {
        try {
            return new BigDecimal(value.strip());
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private static BigDecimal maxDecimal(BigDecimal left, BigDecimal right) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        return left.compareTo(right) >= 0 ? left : right;
    }

    private static BigDecimal minDecimal(BigDecimal left, BigDecimal right) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        return left.compareTo(right) <= 0 ? left : right;
    }

    private static LocalDate maxDate(LocalDate left, LocalDate right) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        return left.isAfter(right) ? left : right;
    }

    private static LocalDate minDate(LocalDate left, LocalDate right) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        return left.isBefore(right) ? left : right;
    }

    /** Returns a builder-free copy with a replaced default value. */
    public PropertyConstraints withDefaultValue(Object value) {
        return new PropertyConstraints(
            required, minCount, maxCount, unique, enumValues, regex,
            minValue, maxValue, minDate, maxDate, value, additionalRegexes, unsatisfiable
        );
    }

    /** Returns a copy with a replaced required flag. */
    public PropertyConstraints withRequired(boolean value) {
        return new PropertyConstraints(
            value, minCount, maxCount, unique, enumValues, regex,
            minValue, maxValue, minDate, maxDate, defaultValue, additionalRegexes, unsatisfiable
        );
    }
}
