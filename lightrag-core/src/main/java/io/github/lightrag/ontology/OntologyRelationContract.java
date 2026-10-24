package io.github.lightrag.ontology;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalProfile;
import io.github.lightrag.temporal.TemporalValidationException;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Declarative contract for a relation type: roles, endpoints, cardinality,
 * temporal profile, and conflict handling.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record OntologyRelationContract(
    Directionality directionality,
    List<OntologyRoleConstraint> roles,
    List<String> domainTypes,
    List<String> rangeTypes,
    OntologyCardinality cardinality,
    TemporalProfile temporalProfile,
    OntologyConflictPolicy conflictPolicy
) {
    private static final List<OntologyRoleConstraint> DEFAULT_ROLES = List.of(
        new OntologyRoleConstraint("SUBJECT", List.of(), 1, 1),
        new OntologyRoleConstraint("OBJECT", List.of(), 1, 1)
    );

    public OntologyRelationContract {
        directionality = directionality == null ? Directionality.UNDIRECTED : directionality;
        roles = roles == null
            ? DEFAULT_ROLES
            : List.copyOf(roles.stream()
                .map(role -> Objects.requireNonNull(role, "role"))
                .toList());
        domainTypes = normalizeTypes(domainTypes);
        rangeTypes = normalizeTypes(rangeTypes);
        conflictPolicy = conflictPolicy == null ? OntologyConflictPolicy.NONE : conflictPolicy;
        if (temporalProfile != null && !temporalProfile.validitySource().isSupportedInFirstRelease()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.UNSUPPORTED_VALIDITY_SOURCE,
                "validity source " + temporalProfile.validitySource() + " is not supported in the first release"
            );
        }
    }

    public OntologyRelationContract(
        Directionality directionality,
        List<OntologyRoleConstraint> roles,
        List<String> domainTypes,
        List<String> rangeTypes
    ) {
        this(directionality, roles, domainTypes, rangeTypes, null, null, OntologyConflictPolicy.NONE);
    }

    public OntologyRelationContract toCanonical() {
        return new OntologyRelationContract(
            directionality,
            roles.stream()
                .map(OntologyRoleConstraint::toCanonical)
                .sorted(Comparator.comparing(OntologyRoleConstraint::role))
                .toList(),
            canonicalTypes(domainTypes),
            canonicalTypes(rangeTypes),
            cardinality == null ? null : cardinality.toCanonical(),
            canonicalProfile(temporalProfile),
            conflictPolicy
        );
    }

    private static List<String> normalizeTypes(List<String> types) {
        return types == null
            ? List.of()
            : List.copyOf(types.stream()
                .map(type -> Objects.requireNonNull(type, "type").strip())
                .filter(type -> !type.isEmpty())
                .toList());
    }

    private static List<String> canonicalTypes(List<String> types) {
        return types.stream()
            .map(Identity::identityId)
            .distinct()
            .sorted()
            .toList();
    }

    private static TemporalProfile canonicalProfile(TemporalProfile profile) {
        if (profile == null) {
            return null;
        }
        Set<io.github.lightrag.temporal.DocumentType> documentTypes =
            new TreeSet<>(profile.documentTypes());
        return new TemporalProfile(
            profile.kind(),
            profile.validity(),
            profile.defaultPrecision(),
            profile.openEndedAllowed(),
            profile.unknownAllowed(),
            profile.validitySource(),
            documentTypes
        );
    }
}
