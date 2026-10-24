package io.github.lightrag.temporal.extraction;

import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.DocumentValidityPolicy;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.TemporalProfile;
import io.github.lightrag.temporal.TemporalProfileKind;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.ValidityRequirement;
import io.github.lightrag.temporal.ValiditySource;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Immutable extraction contract for the temporal assertion pipeline.
 *
 * <p>The contract hash is derived solely from the relation contracts and the document
 * validity policy, so an equivalent contract always produces the same hash.
 */
public record AssertionExtractionContract(
    String workspaceId,
    String ontologyVersion,
    Map<String, RelationContract> relations,
    DocumentValidityPolicy documentValidity,
    String contractHash
) {
    public static final TemporalProfile FALLBACK_PROFILE = new TemporalProfile(
        TemporalProfileKind.STATE_WINDOW,
        ValidityRequirement.OPTIONAL,
        TimePrecision.DAY,
        true,
        true,
        ValiditySource.ASSERTION_ONLY,
        Set.of()
    );

    public AssertionExtractionContract {
        workspaceId = requireText(workspaceId, "workspaceId");
        ontologyVersion = blankToNull(ontologyVersion);
        documentValidity = documentValidity == null ? DocumentValidityPolicy.defaults() : documentValidity;

        Map<String, RelationContract> normalized = new LinkedHashMap<>();
        if (relations != null) {
            for (Map.Entry<String, RelationContract> entry : relations.entrySet()) {
                RelationContract relation = Objects.requireNonNull(entry.getValue(), "relation contract");
                String key = normalizeKey(entry.getKey() == null ? relation.relationType() : entry.getKey());
                if (normalized.putIfAbsent(key, relation) != null) {
                    throw new IllegalArgumentException("duplicate relation contract: " + key);
                }
            }
        }
        relations = Map.copyOf(normalized);
        contractHash = FactIdentity.sha256(canonicalJson(ontologyVersion, relations, documentValidity));
    }

    public boolean isKnown(String relationType) {
        return relationType != null && relations.containsKey(normalizeKey(relationType));
    }

    public TemporalProfile profile(String relationType) {
        RelationContract relation = relationOrNull(relationType);
        return relation == null ? FALLBACK_PROFILE : relation.profile();
    }

    public Directionality directionality(String relationType) {
        RelationContract relation = relationOrNull(relationType);
        return relation == null ? Directionality.DIRECTED : relation.directionality();
    }

    public Set<String> requiredAttributes(String relationType) {
        RelationContract relation = relationOrNull(relationType);
        return relation == null ? Set.of() : relation.requiredAttributes();
    }

    public RelationContract relationOrNull(String relationType) {
        return relationType == null ? null : relations.get(normalizeKey(relationType));
    }

    public static AssertionExtractionContract of(
        String workspaceId,
        String ontologyVersion,
        Collection<RelationContract> relations,
        DocumentValidityPolicy documentValidity
    ) {
        return builder()
            .workspaceId(workspaceId)
            .ontologyVersion(ontologyVersion)
            .documentValidityPolicy(documentValidity)
            .relations(relations)
            .build();
    }

    public static Builder builder() {
        return new Builder();
    }

    private static String canonicalJson(
        String ontologyVersion,
        Map<String, RelationContract> relations,
        DocumentValidityPolicy policy
    ) {
        TreeMap<String, RelationContract> sorted = new TreeMap<>(relations);
        StringBuilder builder = new StringBuilder();
        builder.append("{\"documentValidity\":{\"allowedTypes\":[");
        new TreeSet<>(policy.allowedDocumentTypes().stream().map(Enum::name).toList())
            .forEach(type -> builder.append('"').append(type).append("\","));
        trimTrailingComma(builder);
        builder.append("],\"defaultSource\":\"").append(policy.defaultValiditySource().name())
            .append("\",\"missingBehavior\":\"").append(policy.missingBehavior().name())
            .append("\",\"requireMetadata\":").append(policy.requireDocumentMetadata())
            .append("},\"ontologyVersion\":\"").append(escape(ontologyVersion == null ? "" : ontologyVersion))
            .append("\",\"relations\":[");
        boolean first = true;
        for (RelationContract relation : sorted.values()) {
            if (!first) {
                builder.append(',');
            }
            first = false;
            builder.append("{\"attributes\":[");
            new TreeSet<>(relation.requiredAttributes()).forEach(attribute ->
                builder.append('"').append(escape(attribute)).append("\","));
            trimTrailingComma(builder);
            builder.append("],\"directionality\":\"").append(relation.directionality().name())
                .append("\",\"documentTypes\":[");
            new TreeSet<>(relation.profile().documentTypes().stream().map(Enum::name).toList())
                .forEach(type -> builder.append('"').append(type).append("\","));
            trimTrailingComma(builder);
            builder.append("],\"kind\":\"").append(relation.profile().kind().name())
                .append("\",\"openEndedAllowed\":").append(relation.profile().openEndedAllowed())
                .append(",\"defaultPrecision\":\"").append(relation.profile().defaultPrecision().name())
                .append("\",\"relationType\":\"").append(escape(relation.relationType()))
                .append("\",\"unknownAllowed\":").append(relation.profile().unknownAllowed())
                .append(",\"validity\":\"").append(relation.profile().validity().name())
                .append("\",\"validitySource\":\"").append(relation.profile().validitySource().name())
                .append("\"}");
        }
        builder.append("]}");
        return builder.toString();
    }

    private static void trimTrailingComma(StringBuilder builder) {
        if (builder.length() > 0 && builder.charAt(builder.length() - 1) == ',') {
            builder.setLength(builder.length() - 1);
        }
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String normalizeKey(String value) {
        return value.strip().toLowerCase(Locale.ROOT);
    }

    private static String requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        String stripped = value.strip();
        if (stripped.isEmpty()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return stripped;
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String stripped = value.strip();
        return stripped.isEmpty() ? null : stripped;
    }

    /**
     * Relation-level contract: direction, temporal profile and required attributes.
     */
    public record RelationContract(
        String relationType,
        Directionality directionality,
        TemporalProfile profile,
        Set<String> requiredAttributes
    ) {
        public RelationContract {
            relationType = requireText(relationType, "relationType");
            directionality = directionality == null ? Directionality.DIRECTED : directionality;
            profile = Objects.requireNonNull(profile, "profile");
            requiredAttributes = requiredAttributes == null
                ? Set.of()
                : Set.copyOf(new TreeSet<>(requiredAttributes));
        }

        public RelationContract(String relationType, Directionality directionality, TemporalProfile profile) {
            this(relationType, directionality, profile, Set.of());
        }

        public static RelationContract of(
            String relationType,
            Directionality directionality,
            TemporalProfile profile,
            String... requiredAttributes
        ) {
            return new RelationContract(
                relationType,
                directionality,
                profile,
                Set.of(requiredAttributes == null ? new String[0] : requiredAttributes)
            );
        }
    }

    public static final class Builder {
        private String workspaceId = "default";
        private String ontologyVersion;
        private final Map<String, RelationContract> relations = new LinkedHashMap<>();
        private DocumentValidityPolicy documentValidity = DocumentValidityPolicy.defaults();

        public Builder workspaceId(String value) { this.workspaceId = value; return this; }
        public Builder ontologyVersion(String value) { this.ontologyVersion = value; return this; }
        public Builder documentValidityPolicy(DocumentValidityPolicy value) { this.documentValidity = value; return this; }

        public Builder relation(RelationContract value) {
            this.relations.put(normalizeKey(value.relationType()), value);
            return this;
        }

        public Builder relation(String relationType, Directionality directionality, TemporalProfile profile) {
            return relation(new RelationContract(relationType, directionality, profile));
        }

        public Builder relation(
            String relationType,
            Directionality directionality,
            TemporalProfile profile,
            String... requiredAttributes
        ) {
            return relation(RelationContract.of(relationType, directionality, profile, requiredAttributes));
        }

        public Builder relations(Collection<RelationContract> value) {
            if (value != null) {
                new ArrayList<>(value).forEach(this::relation);
            }
            return this;
        }

        public AssertionExtractionContract build() {
            return new AssertionExtractionContract(
                workspaceId, ontologyVersion, relations, documentValidity, null
            );
        }
    }
}
