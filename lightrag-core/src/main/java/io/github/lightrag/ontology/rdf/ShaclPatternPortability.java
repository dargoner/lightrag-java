package io.github.lightrag.ontology.rdf;

/**
 * Shared predicate for the subset of Java regular expressions whose meaning is preserved when
 * emitted as SPARQL/XPath {@code sh:pattern}. The exporter uses it to decide whether a pattern
 * gets a SHACL twin, and the importer uses it to decide whether a {@code lg:pattern} extension
 * may be deduplicated against such a twin.
 */
public final class ShaclPatternPortability {

    private ShaclPatternPortability() {}

    /**
     * Returns {@code false} for syntax that is valid in Java but absent from XPath regex or
     * means something different there: group modifiers, lookarounds, backreferences,
     * possessive/reluctant quantifiers, character-class operations, nested or empty classes,
     * Java-only escapes such as {@code \b}, {@code \Q} or {@code \z}, and the shorthand classes
     * whose Java and XML Schema definitions differ.
     */
    public static boolean isPortable(String pattern) {
        if (pattern == null) {
            return false;
        }
        boolean inClass = false;
        int classOpen = -1;
        for (int index = 0; index < pattern.length(); index++) {
            char current = pattern.charAt(index);
            if (current == '\\') {
                if (++index >= pattern.length() || !isPortableEscape(pattern.charAt(index))) {
                    return false;
                }
                continue;
            }
            if (inClass) {
                if (current == '[') {
                    return false;
                }
                if (current == '&'
                    && index + 1 < pattern.length()
                    && pattern.charAt(index + 1) == '&') {
                    return false;
                }
                if (current == ']') {
                    String body = pattern.substring(classOpen + 1, index);
                    // XPath requires a non-empty class; "[]" and "[^]" are Java-only shorthands.
                    if (body.startsWith("^")) {
                        body = body.substring(1);
                    }
                    if (body.isEmpty()) {
                        return false;
                    }
                    inClass = false;
                }
                continue;
            }
            switch (current) {
                case '[' -> {
                    inClass = true;
                    classOpen = index;
                }
                case ']' -> {
                    // XPath treats a bare "]" outside a class as a syntax error.
                    return false;
                }
                case '(' -> {
                    if (index + 1 < pattern.length() && pattern.charAt(index + 1) == '?') {
                        return false;
                    }
                }
                case '{' -> {
                    int close = pattern.indexOf('}', index);
                    if (close < 0
                        || !pattern.substring(index + 1, close).matches("[0-9]+(,[0-9]*)?")) {
                        return false;
                    }
                    // The portable subset excludes reluctant and possessive quantifiers
                    // ("{2,3}?" / "{2,3}+") even though XPath supports lazy matching.
                    if (close + 1 < pattern.length()
                        && (pattern.charAt(close + 1) == '?' || pattern.charAt(close + 1) == '+')) {
                        return false;
                    }
                    index = close;
                }
                case '}' -> {
                    return false;
                }
                case '*', '+', '?' -> {
                    // The portable subset excludes reluctant and possessive quantifiers
                    // ("*?", "+?", "??", "*+") even though XPath supports lazy matching.
                    if (index + 1 < pattern.length()
                        && (pattern.charAt(index + 1) == '+'
                            || pattern.charAt(index + 1) == '?')) {
                        return false;
                    }
                }
                default -> {
                }
            }
        }
        return !inClass;
    }

    /**
     * Escapes that mean the same thing in Java and XPath regular expressions. The shorthand
     * classes {@code \d \D \s \S \w \W} are deliberately absent: Java defines them over ASCII
     * (or a different Unicode set for {@code \s}), while XPath uses the XML Schema definitions,
     * so emitting them would tighten or loosen the constraint.
     */
    private static boolean isPortableEscape(char escaped) {
        return switch (escaped) {
            case 't', 'n', 'r',
                 '.', '*', '+', '?', '(', ')', '[', ']', '{', '}', '|', '^', '$', '\\', '-' -> true;
            default -> false;
        };
    }
}
