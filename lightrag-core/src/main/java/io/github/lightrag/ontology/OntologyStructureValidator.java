package io.github.lightrag.ontology;

import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalProfileKind;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.ValiditySource;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Validates the structural integrity of an ontology snapshot.
 *
 * <p>Errors are structural violations that make the snapshot unusable: blank
 * labels, duplicate identities, kernel or fallback reserved labels, duplicate
 * property identities, duplicate patterns, and multiple labels bound to the
 * same normalized source table or column signature. Warnings are advisory
 * diagnostics: relation patterns that reference undeclared entity types,
 * entity types that no declared pattern references, and property names that
 * collide with kernel fields already carried by every entity or relation
 * ({@code name}/{@code type}/{@code description}/{@code aliases},
 * {@code source_entity}/{@code target_entity}/{@code relationship_keywords}/
 * {@code relationship_description}/{@code weight}). Reserved property
 * declarations are accepted for compatibility - they are never materialized,
 * and they never fail validation.
 *
 * <p>Every identity comparison goes through {@link Identity#identityId(String)};
 * table and column signatures are normalized (trimmed, lower-cased, unquoted)
 * before comparison.
 */
public final class OntologyStructureValidator {

    private static final Set<String> NO_STANDALONE_LABELS = Set.of();

    /**
     * Kernel fields already carried by every extracted entity. Declaring them as
     * ontology properties is accepted for compatibility, but they are never
     * materialized into the attribute bag.
     */
    private static final Set<String> RESERVED_ENTITY_PROPERTIES = Set.of(
        "name",
        "type",
        "description",
        "aliases"
    );

    /**
     * Kernel fields already carried by every extracted relation. Declaring them
     * as ontology properties is accepted for compatibility, but they are never
     * materialized into the attribute bag.
     */
    private static final Set<String> RESERVED_RELATION_PROPERTIES = Set.of(
        "sourceentity",
        "targetentity",
        "relationshipkeywords",
        "relationshipdescription",
        "weight"
    );

    private OntologyStructureValidator() {}

    /** Validation knobs; the default only reports warnings for unconnected labels. */
    public record Options(boolean strictUnconnected, Set<String> standaloneLabels) {
        public Options {
            standaloneLabels = standaloneLabels == null
                ? NO_STANDALONE_LABELS
                : standaloneLabels.stream()
                    .map(Identity::identityId)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
        }

        public static Options defaults() {
            return new Options(false, NO_STANDALONE_LABELS);
        }
    }

    /** Validation outcome: the validated ontology plus advisory diagnostics. */
    public record Result(Ontology ontology, List<String> warnings) {
        public Result {
            Objects.requireNonNull(ontology, "ontology");
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }
    }

    /**
     * Validates the ontology and returns it unchanged.
     *
     * @param ontology the ontology to validate
     * @return the same ontology
     * @throws IllegalArgumentException if the ontology is structurally invalid
     */
    public static Ontology validate(Ontology ontology) {
        return validate(ontology, Options.defaults()).ontology();
    }

    /**
     * Validates the ontology and returns the advisory diagnostics.
     *
     * @param ontology the ontology to validate
     * @param options  validation options
     * @return the validated ontology and its warnings
     * @throws IllegalArgumentException if the ontology is structurally invalid
     */
    public static Result validate(Ontology ontology, Options options) {
        Objects.requireNonNull(ontology, "ontology");
        Objects.requireNonNull(options, "options");

        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        Set<String> entityIds = new LinkedHashSet<>();
        for (OntologyEntityType entity : ontology.entityTypes()) {
            String id = entity.identityId();
            if (!entityIds.add(id)) {
                errors.add("Duplicate entity type identity: " + id);
                continue;
            }
            checkReserved("entity", id, errors);
            validateProperties(
                "entity", id, entity.properties(), RESERVED_ENTITY_PROPERTIES, errors, warnings);
        }

        Set<String> relationIds = new LinkedHashSet<>();
        for (OntologyRelationType relation : ontology.relationTypes()) {
            String id = relation.identityId();
            if (!relationIds.add(id)) {
                errors.add("Duplicate relation type identity: " + id);
                continue;
            }
            checkReserved("relation", id, errors);
            validateProperties(
                "relation", id, relation.properties(), RESERVED_RELATION_PROPERTIES, errors, warnings);
            validatePatterns(id, relation, errors);
            validateContract(id, relation.contract(), entityIds, errors);
        }

        validateInheritance(ontology, entityIds, errors);
        validateSourceSignatures(ontology, errors);
        collectPatternDiagnostics(ontology, entityIds, options, warnings, errors);

        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", errors));
        }
        return new Result(ontology, List.copyOf(warnings));
    }

    private static void checkReserved(String kind, String identityId, List<String> errors) {
        if (ReservedLabels.isKernelReserved(identityId)) {
            errors.add(
                "Reserved " + kind + " label conflicts with a kernel structural concept: " + identityId
            );
        } else if (ReservedLabels.isExtractionFallback(identityId)) {
            errors.add(
                "Reserved " + kind + " label conflicts with the extraction fallback: " + identityId
            );
        }
    }

    private static void validateProperties(
        String ownerKind,
        String ownerId,
        List<OntologyProperty> properties,
        Set<String> reservedNames,
        List<String> errors,
        List<String> warnings
    ) {
        Set<String> seen = new HashSet<>();
        for (OntologyProperty property : properties) {
            String id = property.identityId();
            if (!seen.add(id)) {
                errors.add("Duplicate property identity '" + id + "' on " + ownerKind + " '" + ownerId + "'");
                continue;
            }
            if (reservedNames.contains(Identity.separatorFree(id))) {
                warnings.add(
                    "Reserved property '" + id + "' is declared on " + ownerKind + " '" + ownerId
                        + "' and is not materialized");
            }
            validateConstraints(ownerKind, ownerId, property, errors);
        }
    }

    private static void validateConstraints(
        String ownerKind,
        String ownerId,
        OntologyProperty property,
        List<String> errors
    ) {
        PropertyConstraints constraints = property.constraints();
        if (constraints == null) {
            return;
        }
        String label = ownerKind + " '" + ownerId + "' property '" + property.identityId() + "'";
        try {
            constraints.validateRegex();
        } catch (IllegalArgumentException exception) {
            errors.add(label + ": " + exception.getMessage());
            return;
        }

        if (constraints.unique() && property.type() == OntologyPropertyType.LIST) {
            throw new TemporalValidationException(
                TemporalDiagnostics.UNSUPPORTED_CONSTRAINT,
                label + ": unique constraints are not supported on LIST properties"
            );
        }
        if (constraints.minCount() != null && constraints.minCount() < 0) {
            errors.add(label + ": minCount must not be negative");
        }
        if (constraints.maxCount() != null
            && constraints.maxCount() != -1
            && constraints.maxCount() < 1) {
            errors.add(label + ": maxCount must be at least 1 or -1");
        }
        if (constraints.minCount() != null
            && constraints.maxCount() != null
            && constraints.maxCount() != -1
            && constraints.minCount() > constraints.maxCount()) {
            errors.add(label + ": minCount exceeds maxCount");
        }
        boolean minImpliesRequired = constraints.minCount() != null && constraints.minCount() > 0;
        if (constraints.required() != minImpliesRequired && constraints.minCount() != null) {
            errors.add(label + ": required and minCount disagree");
        }
        if (property.type() != OntologyPropertyType.LIST) {
            if (constraints.minCount() != null && constraints.minCount() > 1) {
                errors.add(label + ": scalar properties allow minCount 0 or 1");
            }
            if (constraints.maxCount() != null && constraints.maxCount() != 1) {
                errors.add(label + ": scalar properties allow maxCount 1 only");
            }
        }

        validateEnum(property, constraints, label, errors);
        validateRegexType(property, constraints, label, errors);
        validateRanges(property, constraints, label, errors);
        validateDefault(property, constraints, label, errors);
    }

    private static void validateEnum(
        OntologyProperty property,
        PropertyConstraints constraints,
        String label,
        List<String> errors
    ) {
        if (constraints.unsatisfiable()) {
            errors.add(
                label + ": declarations contradict each other (disjoint enums or an explicitly "
                    + "unsatisfiable constraint); no value can satisfy them"
            );
            return;
        }
        if (constraints.enumValues() == null) {
            return;
        }
        for (String value : constraints.enumValues()) {
            if (property.type() == OntologyPropertyType.LIST) {
                continue;
            }
            try {
                AttributeValues.coerce(value, property.type());
            } catch (IllegalArgumentException exception) {
                errors.add(label + ": enum value '" + value + "' does not match type "
                    + property.type().name());
            }
        }
    }

    private static void validateRegexType(
        OntologyProperty property,
        PropertyConstraints constraints,
        String label,
        List<String> errors
    ) {
        if (!constraints.patterns().isEmpty()
            && property.type() != OntologyPropertyType.STRING
            && property.type() != OntologyPropertyType.LIST) {
            errors.add(label + ": regex constraints apply to STRING or LIST properties only");
        }
    }

    private static void validateRanges(
        OntologyProperty property,
        PropertyConstraints constraints,
        String label,
        List<String> errors
    ) {
        boolean numeric = property.type() == OntologyPropertyType.INTEGER
            || property.type() == OntologyPropertyType.FLOAT;
        boolean date = property.type() == OntologyPropertyType.DATE;
        if (!numeric && (constraints.minValue() != null || constraints.maxValue() != null)) {
            errors.add(label + ": numeric bounds apply to INTEGER or FLOAT properties only");
        }
        if (!date && (constraints.minDate() != null || constraints.maxDate() != null)) {
            errors.add(label + ": date bounds apply to DATE properties only");
        }
        if (constraints.minValue() != null
            && constraints.maxValue() != null
            && constraints.minValue().compareTo(constraints.maxValue()) > 0) {
            errors.add(label + ": minimum exceeds maximum");
        }
        if (constraints.minDate() != null
            && constraints.maxDate() != null
            && constraints.minDate().isAfter(constraints.maxDate())) {
            errors.add(label + ": minimum date exceeds maximum date");
        }
    }

    private static void validateDefault(
        OntologyProperty property,
        PropertyConstraints constraints,
        String label,
        List<String> errors
    ) {
        if (constraints.defaultValue() == null) {
            return;
        }
        Object coerced;
        try {
            coerced = AttributeValues.coerce(constraints.defaultValue(), property.type());
        } catch (IllegalArgumentException exception) {
            errors.add(label + ": default value does not match type " + property.type().name());
            return;
        }
        PropertyConstraintValidator.violation(property, coerced)
            .ifPresent(violation -> errors.add(label + ": default value violates constraints: " + violation));
    }

    private static void validatePatterns(
        String relationId,
        OntologyRelationType relation,
        List<String> errors
    ) {
        Set<String> seen = new HashSet<>();
        for (OntologyPattern pattern : relation.patterns()) {
            if (!seen.add(pattern.identityId())) {
                errors.add(
                    "Relation '" + relationId + "' contains duplicate pattern: "
                        + pattern.sourceLabel() + " -> " + pattern.targetLabel()
                );
            }
        }
    }

    private static void validateInheritance(
        Ontology ontology,
        Set<String> entityIds,
        List<String> errors
    ) {
        Map<String, List<String>> parentsByType = new LinkedHashMap<>();
        for (OntologyEntityType entity : ontology.entityTypes()) {
            String id = entity.identityId();
            Set<String> seenParents = new HashSet<>();
            List<String> declaredParents = new ArrayList<>();
            for (String parent : entity.parentTypes()) {
                String parentId = Identity.identityId(parent);
                if (parentId.equals(id)) {
                    errors.add("Entity type '" + id + "' cannot declare itself as a parent type");
                    continue;
                }
                if (!seenParents.add(parentId)) {
                    errors.add("Entity type '" + id + "' declares duplicate parent type: " + parentId);
                    continue;
                }
                if (!entityIds.contains(parentId)) {
                    errors.add("Entity type '" + id + "' declares unknown parent type: " + parentId);
                    continue;
                }
                declaredParents.add(parentId);
            }
            parentsByType.put(id, declaredParents);
        }

        Set<String> visiting = new LinkedHashSet<>();
        Set<String> visited = new HashSet<>();
        for (String id : parentsByType.keySet()) {
            detectInheritanceCycle(id, parentsByType, visiting, visited, errors);
        }
    }

    private static void detectInheritanceCycle(
        String id,
        Map<String, List<String>> parentsByType,
        Set<String> visiting,
        Set<String> visited,
        List<String> errors
    ) {
        if (visited.contains(id)) {
            return;
        }
        if (!visiting.add(id)) {
            errors.add("Inheritance cycle detected at entity type: " + id);
            return;
        }
        for (String parent : parentsByType.getOrDefault(id, List.of())) {
            detectInheritanceCycle(parent, parentsByType, visiting, visited, errors);
        }
        visiting.remove(id);
        visited.add(id);
    }

    private static void validateContract(
        String relationId,
        OntologyRelationContract contract,
        Set<String> entityIds,
        List<String> errors
    ) {
        if (contract == null) {
            return;
        }

        Set<String> roles = new LinkedHashSet<>();
        int subjects = 0;
        int objects = 0;
        for (OntologyRoleConstraint role : contract.roles()) {
            String name = role.role();
            if (!roles.add(name)) {
                errors.add("Relation '" + relationId + "' contains duplicate role: " + name);
            }
            if (name.equals("SUBJECT")) {
                subjects++;
            } else if (name.equals("OBJECT")) {
                objects++;
            }
            if (role.minCount() < 0) {
                errors.add("Relation '" + relationId + "' role '" + name + "' has negative minCount");
            }
            if (role.maxCount() < -1) {
                errors.add("Relation '" + relationId + "' role '" + name + "' has invalid maxCount: "
                    + role.maxCount());
            } else if (role.maxCount() != -1 && role.maxCount() < role.minCount()) {
                errors.add("Relation '" + relationId + "' role '" + name + "' has maxCount "
                    + role.maxCount() + " below minCount " + role.minCount());
            }
            if ((name.equals("SUBJECT") || name.equals("OBJECT")) && role.maxCount() != 1) {
                errors.add("Relation '" + relationId + "' role '" + name
                    + "' must declare maxCount=1 in the first release");
            }
            for (String entityType : role.entityTypes()) {
                warnUnknownContractType(relationId, "role '" + name + "'", entityType, entityIds, errors);
            }
        }
        if (subjects != 1) {
            errors.add("Relation '" + relationId + "' must declare exactly one SUBJECT role (found "
                + subjects + ")");
        }
        if (objects != 1) {
            errors.add("Relation '" + relationId + "' must declare exactly one OBJECT role (found "
                + objects + ")");
        }

        for (String domainType : contract.domainTypes()) {
            warnUnknownContractType(relationId, "domain", domainType, entityIds, errors);
        }
        for (String rangeType : contract.rangeTypes()) {
            warnUnknownContractType(relationId, "range", rangeType, entityIds, errors);
        }

        OntologyCardinality cardinality = contract.cardinality();
        if (cardinality != null) {
            if (cardinality.keyRoles().isEmpty()) {
                errors.add("Relation '" + relationId + "' cardinality requires at least one key role");
            }
            if (cardinality.maxCount() < 1) {
                errors.add("Relation '" + relationId + "' cardinality maxCount must be at least 1");
            }
            for (String keyRole : cardinality.keyRoles()) {
                if (!roles.contains(keyRole)) {
                    errors.add("Relation '" + relationId + "' cardinality key role '" + keyRole
                        + "' is not a declared role");
                }
            }
            if (cardinality.perTimePoint()
                && contract.temporalProfile() != null
                && contract.temporalProfile().kind() == TemporalProfileKind.TIMELESS) {
                errors.add("Relation '" + relationId
                    + "' cannot declare PER-TIME-POINT cardinality with a TIMELESS profile");
            }
        }

        validateTemporalProfile(relationId, contract, errors);
    }

    private static void warnUnknownContractType(
        String relationId,
        String section,
        String entityType,
        Set<String> entityIds,
        List<String> errors
    ) {
        if (!entityIds.contains(Identity.identityId(entityType))) {
            errors.add("Relation '" + relationId + "' " + section
                + " references undeclared entity type: " + entityType);
        }
    }

    private static void validateTemporalProfile(
        String relationId,
        OntologyRelationContract contract,
        List<String> errors
    ) {
        var profile = contract.temporalProfile();
        if (profile == null) {
            return;
        }
        if (!profile.validitySource().isSupportedInFirstRelease()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.UNSUPPORTED_VALIDITY_SOURCE,
                "relation '" + relationId + "' uses unsupported validity source "
                    + profile.validitySource()
            );
        }
        if (profile.kind() == TemporalProfileKind.TIMELESS) {
            if (profile.validitySource() != ValiditySource.ASSERTION_ONLY) {
                errors.add("Relation '" + relationId
                    + "' TIMELESS profile must use ASSERTION_ONLY validity");
            }
            if (profile.defaultPrecision() != TimePrecision.UNKNOWN) {
                errors.add("Relation '" + relationId
                    + "' TIMELESS profile must use UNKNOWN precision");
            }
            if (profile.openEndedAllowed()) {
                errors.add("Relation '" + relationId
                    + "' TIMELESS profile cannot allow open-ended validity");
            }
            if (profile.unknownAllowed()) {
                errors.add("Relation '" + relationId
                    + "' TIMELESS profile cannot allow unknown time");
            }
        } else if (profile.kind() == TemporalProfileKind.EVENT_BUCKET) {
            if (profile.defaultPrecision() == TimePrecision.UNKNOWN) {
                errors.add("Relation '" + relationId
                    + "' EVENT_BUCKET profile requires a default precision");
            }
            if (profile.openEndedAllowed()) {
                errors.add("Relation '" + relationId
                    + "' EVENT_BUCKET profile cannot allow open-ended validity");
            }
        }
    }

    private static void validateSourceSignatures(Ontology ontology, List<String> errors) {
        Map<String, String> ownersBySignature = new LinkedHashMap<>();

        for (OntologyEntityType entity : ontology.entityTypes()) {
            Signature signature = entityTableSignature(entity.sourceBinding());
            if (signature != null) {
                claimSignature(ownersBySignature, signature, "entity", entity.identityId(), errors);
            }
            for (OntologyProperty property : entity.properties()) {
                Signature propertySignature = propertySignature(property.sourceBinding());
                if (propertySignature != null) {
                    claimSignature(
                        ownersBySignature,
                        propertySignature,
                        "property",
                        "entity '" + entity.identityId() + "' property '" + property.identityId() + "'",
                        errors
                    );
                }
            }
        }

        for (OntologyRelationType relation : ontology.relationTypes()) {
            Signature signature = relationSignature(relation.sourceBinding());
            if (signature != null) {
                claimSignature(ownersBySignature, signature, "relation", relation.identityId(), errors);
            }
            for (OntologyProperty property : relation.properties()) {
                Signature propertySignature = propertySignature(property.sourceBinding());
                if (propertySignature != null) {
                    claimSignature(
                        ownersBySignature,
                        propertySignature,
                        "property",
                        "relation '" + relation.identityId() + "' property '" + property.identityId() + "'",
                        errors
                    );
                }
            }
        }
    }

    private static void claimSignature(
        Map<String, String> ownersBySignature,
        Signature signature,
        String kind,
        String owner,
        List<String> errors
    ) {
        String previous = ownersBySignature.putIfAbsent(signature.key(), kind + " '" + owner + "'");
        if (previous != null) {
            errors.add("Source signature '" + signature.display() + "' is bound by multiple ontology labels: "
                + previous + " and " + kind + " '" + owner + "'");
        }
    }

    private static void collectPatternDiagnostics(
        Ontology ontology,
        Set<String> entityIds,
        Options options,
        List<String> warnings,
        List<String> errors
    ) {
        Set<String> referencedEntityIds = new LinkedHashSet<>();
        for (OntologyRelationType relation : ontology.relationTypes()) {
            for (OntologyPattern pattern : relation.patterns()) {
                String sourceId = Identity.identityId(pattern.sourceLabel());
                String targetId = Identity.identityId(pattern.targetLabel());
                referencedEntityIds.add(sourceId);
                referencedEntityIds.add(targetId);
                warnUndeclared(relation, pattern, "source", pattern.sourceLabel(), sourceId, entityIds, warnings);
                warnUndeclared(relation, pattern, "target", pattern.targetLabel(), targetId, entityIds, warnings);
            }
        }

        for (OntologyEntityType entity : ontology.entityTypes()) {
            if (referencedEntityIds.contains(entity.identityId())
                || options.standaloneLabels().contains(entity.identityId())) {
                continue;
            }
            String message = "Entity type '" + entity.identityId() + "' is not referenced by any relation pattern";
            if (options.strictUnconnected()) {
                errors.add(message);
            } else {
                warnings.add(message);
            }
        }
    }

    private static void warnUndeclared(
        OntologyRelationType relation,
        OntologyPattern pattern,
        String endpoint,
        String displayLabel,
        String identityId,
        Set<String> entityIds,
        List<String> warnings
    ) {
        if (entityIds.contains(identityId)) {
            return;
        }
        warnings.add(
            "Relation '" + relation.identityId() + "' pattern " + pattern.sourceLabel() + " -> "
                + pattern.targetLabel() + " references undeclared entity type '" + displayLabel
                + "' as " + endpoint
        );
    }

    /** Source signature: the comparison key (component-boundary safe) plus its display form. */
    private record Signature(String key, String display) {}

    private static Signature entityTableSignature(SourceBinding binding) {
        if (binding == null || binding.tableName() == null) {
            return null;
        }
        List<String> table = normalizeIdentityComponents(binding.tableName());
        return new Signature("table:" + encodeComponents(table), "table:" + String.join(".", table));
    }

    private static Signature propertySignature(SourceBinding binding) {
        if (binding == null || binding.tableName() == null || binding.column() == null) {
            return null;
        }
        List<String> table = normalizeIdentityComponents(binding.tableName());
        List<String> column = normalizeIdentityComponents(binding.column());
        return new Signature(
            "column:" + encodeComponents(table) + "|" + encodeComponents(column),
            "column:" + String.join(".", table) + "." + String.join(".", column)
        );
    }

    private static Signature relationSignature(SourceBinding binding) {
        if (binding == null
            || binding.tableName() == null
            || binding.column() == null
            || binding.refTableName() == null
            || binding.refColumn() == null) {
            return null;
        }
        List<String> table = normalizeIdentityComponents(binding.tableName());
        List<String> column = normalizeIdentityComponents(binding.column());
        List<String> refTable = normalizeIdentityComponents(binding.refTableName());
        List<String> refColumn = normalizeIdentityComponents(binding.refColumn());
        return new Signature(
            "fk:" + encodeComponents(table) + "|" + encodeComponents(column)
                + ">" + encodeComponents(refTable) + "|" + encodeComponents(refColumn),
            "fk:" + String.join(".", table) + "." + String.join(".", column)
                + "->" + String.join(".", refTable) + "." + String.join(".", refColumn)
        );
    }

    /**
     * Encodes components so that boundaries survive serialization into a single
     * comparison key: each component is length-prefixed, making the encoding
     * injective. {@code ["a.b", "c"]} and {@code ["a", "b.c"]} therefore stay
     * distinct even though their dot-joined display forms coincide.
     */
    private static String encodeComponents(List<String> components) {
        StringBuilder builder = new StringBuilder();
        for (String component : components) {
            builder.append(component.length()).append(':').append(component);
        }
        return builder.toString();
    }

    /**
     * Normalizes a table or column identity: trims, strips wrapping quotes from
     * each dot-separated component (respecting quoted components that contain
     * dots), then lower-cases. {@code public.users} and {@code "PUBLIC"."USERS"}
     * normalize to the same identity.
     */
    static String normalizeIdentity(String value) {
        return String.join(".", normalizeIdentityComponents(value));
    }

    /**
     * Splits a table or column identity into its normalized components: quoted
     * spans (with {@code "}, {@code `} or {@code [...]} quotes) are kept as one
     * component even when they contain dots, and each component is stripped of
     * wrapping quotes and lower-cased.
     */
    static List<String> normalizeIdentityComponents(String value) {
        String stripped = value.strip();
        if (stripped.isEmpty()) {
            return List.of(stripped.toLowerCase(Locale.ROOT));
        }
        List<String> components = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char closingQuote = 0;
        for (int i = 0; i < stripped.length(); i++) {
            char c = stripped.charAt(i);
            if (closingQuote != 0) {
                current.append(c);
                if (c == closingQuote) {
                    closingQuote = 0;
                }
            } else if (c == '"' || c == '`') {
                closingQuote = c;
                current.append(c);
            } else if (c == '[') {
                closingQuote = ']';
                current.append(c);
            } else if (c == '.') {
                components.add(stripWrappingQuotes(current.toString()).toLowerCase(Locale.ROOT));
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        components.add(stripWrappingQuotes(current.toString()).toLowerCase(Locale.ROOT));
        return components;
    }

    private static String stripWrappingQuotes(String value) {
        String result = value.strip();
        boolean changed = true;
        while (changed && result.length() >= 2) {
            changed = false;
            char first = result.charAt(0);
            char last = result.charAt(result.length() - 1);
            if ((first == '"' && last == '"')
                || (first == '`' && last == '`')
                || (first == '[' && last == ']')) {
                result = result.substring(1, result.length() - 1).strip();
                changed = true;
            }
        }
        return result;
    }
}
