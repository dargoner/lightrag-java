package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable version of a logical fact. Multiple versions of one fact share {@code factId}.
 */
public record RelationAssertion(
    String assertionId,
    String factId,
    int versionNo,
    String idempotencyKey,
    String workspaceId,
    String ontologyVersion,
    String contractHash,
    String relationType,
    Directionality directionality,
    List<AssertionParticipant> participants,
    Instant validFrom,
    Instant validTo,
    Instant textValidFrom,
    Instant textValidTo,
    TimeKind timeKind,
    TimePrecision timePrecision,
    String timeZone,
    boolean timeUnknown,
    ValiditySource validitySource,
    DocumentValiditySnapshot documentValiditySnapshot,
    String documentLifecycleEventId,
    String sourceProvisionId,
    boolean provisionUnresolved,
    Instant recordedAt,
    Instant supersededAt,
    Instant retractedAt,
    AssertionStatus status,
    EndReason endReason,
    List<String> supersedesAssertionIds,
    double confidence,
    String description,
    Map<String, Object> attributes,
    List<AssertionEvidence> evidence,
    String sourceDocumentId,
    String sourceRevisionId,
    String sourceChunkId,
    ProjectionState projectionState,
    String projectedEdgeId,
    Instant projectedAt
) {
    public RelationAssertion {
        assertionId = requireText(assertionId, "assertionId");
        factId = requireText(factId, "factId");
        idempotencyKey = requireText(idempotencyKey, "idempotencyKey");
        workspaceId = requireText(workspaceId, "workspaceId");
        relationType = requireText(relationType, "relationType");
        directionality = Objects.requireNonNull(directionality, "directionality");
        participants = participants == null ? List.of() : List.copyOf(participants);
        requireIdentityRoles(participants);
        if (versionNo < 1) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_MISSING_TIME,
                "versionNo must be positive"
            );
        }
        timeKind = timeKind == null ? TimeKind.STATE : timeKind;
        timePrecision = timePrecision == null ? TimePrecision.UNKNOWN : timePrecision;
        timeZone = timeZone == null ? "UTC" : timeZone.strip();
        validitySource = validitySource == null ? ValiditySource.ASSERTION_ONLY : validitySource;
        status = status == null ? AssertionStatus.ACTIVE : status;
        projectionState = projectionState == null ? ProjectionState.PENDING : projectionState;
        recordedAt = Objects.requireNonNull(recordedAt, "recordedAt");
        supersedesAssertionIds = supersedesAssertionIds == null ? List.of() : List.copyOf(supersedesAssertionIds);
        description = blankToNull(description);
        attributes = immutableAttributes(attributes);
        evidence = evidence == null ? List.of() : List.copyOf(evidence);
        ontologyVersion = blankToNull(ontologyVersion);
        contractHash = blankToNull(contractHash);
        documentLifecycleEventId = blankToNull(documentLifecycleEventId);
        sourceProvisionId = blankToNull(sourceProvisionId);
        sourceDocumentId = blankToNull(sourceDocumentId);
        sourceRevisionId = blankToNull(sourceRevisionId);
        sourceChunkId = blankToNull(sourceChunkId);
        projectedEdgeId = blankToNull(projectedEdgeId);
        if (confidence < 0.0d || confidence > 1.0d) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_MISSING_TIME,
                "confidence must be within [0,1]"
            );
        }
        validateTemporalShape(validFrom, validTo, timeUnknown, timeKind, validitySource);
        if (status == AssertionStatus.SUPERSEDED && supersededAt == null) {
            throw new TemporalValidationException(
                TemporalDiagnostics.ASSERTION_SUPERSEDED_WITHOUT_LINK,
                "SUPERSEDED assertion requires supersededAt"
            );
        }
        if (status == AssertionStatus.RETRACTED && retractedAt == null) {
            throw new TemporalValidationException(
                TemporalDiagnostics.ASSERTION_RETRACTED_WITHOUT_TIMESTAMP,
                "RETRACTED assertion requires retractedAt"
            );
        }
    }

    private static Map<String, Object> immutableAttributes(Map<String, Object> attributes) {
        if (attributes == null || attributes.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        attributes.forEach((key, value) -> copy.put(key, immutableValue(value)));
        return Collections.unmodifiableMap(copy);
    }

    private static Object immutableValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            map.forEach((key, nested) -> copy.put(key, immutableValue(nested)));
            return Collections.unmodifiableMap(copy);
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(immutableValue(item));
            }
            return Collections.unmodifiableList(copy);
        }
        if (value instanceof Set<?> set) {
            Set<Object> copy = new LinkedHashSet<>();
            for (Object item : set) {
                copy.add(immutableValue(item));
            }
            return Collections.unmodifiableSet(copy);
        }
        return value;
    }

    private static void validateTemporalShape(        Instant validFrom,
        Instant validTo,
        boolean timeUnknown,
        TimeKind timeKind,
        ValiditySource validitySource
    ) {
        if (timeUnknown) {
            if (validFrom != null || validTo != null) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.TEMPORAL_UNKNOWN_WITH_INTERVAL,
                    "timeUnknown assertions must not carry validity bounds"
                );
            }
            return;
        }
        if (timeKind == TimeKind.TIMELESS) {
            if (validFrom != null || validTo != null) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.TEMPORAL_TIMELESS_WITH_INTERVAL,
                    "TIMELESS assertions must not carry validity bounds"
                );
            }
            if (validitySource != ValiditySource.ASSERTION_ONLY) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.UNSUPPORTED_VALIDITY_SOURCE,
                    "TIMELESS assertions must use ASSERTION_ONLY validity"
                );
            }
            return;
        }
        if (validFrom == null) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_MISSING_TIME,
                "known-time assertions require validFrom"
            );
        }
        if (validTo != null && !validFrom.isBefore(validTo)) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_INVALID_INTERVAL,
                "validFrom must be strictly before validTo"
            );
        }
    }

    private static void requireIdentityRoles(List<AssertionParticipant> participants) {
        int subjects = 0;
        int objects = 0;
        for (AssertionParticipant participant : participants) {
            if (participant.isSubject()) {
                subjects++;
            } else if (participant.isObject()) {
                objects++;
            }
        }
        if (subjects != 1 || objects != 1) {
            throw new TemporalValidationException(
                TemporalDiagnostics.ASSERTION_PARTICIPANT_INVALID,
                "exactly one SUBJECT and one OBJECT participant are required"
            );
        }
    }

    public AssertionParticipant subject() {
        return participants.stream().filter(AssertionParticipant::isSubject).findFirst().orElseThrow();
    }

    public AssertionParticipant object() {
        return participants.stream().filter(AssertionParticipant::isObject).findFirst().orElseThrow();
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isAuditOnly() {
        return status != AssertionStatus.ACTIVE;
    }

    public boolean containsValidInstant(Instant instant) {
        if (timeUnknown || timeKind == TimeKind.TIMELESS) {
            return false;
        }
        return !instant.isBefore(validFrom) && (validTo == null || instant.isBefore(validTo));
    }

    public boolean overlapsValidRange(Instant from, Instant to) {
        if (timeUnknown || timeKind == TimeKind.TIMELESS) {
            return false;
        }
        return validFrom.isBefore(to) && (validTo == null || from.isBefore(validTo));
    }

    public RelationAssertion withProjection(ProjectionState state, String edgeId, Instant at) {
        return toBuilder()
            .projectionState(state)
            .projectedEdgeId(edgeId)
            .projectedAt(at)
            .build();
    }

    public Builder toBuilder() {
        return new Builder(this);
    }

    public static Builder builder() {
        return new Builder(null);
    }

    private static String requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        String stripped = value.strip();
        if (stripped.isEmpty()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_MISSING_TIME,
                name + " must not be blank"
            );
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

    public static final class Builder {
        private String assertionId;
        private String factId;
        private int versionNo = 1;
        private String idempotencyKey;
        private String workspaceId;
        private String ontologyVersion;
        private String contractHash;
        private String relationType;
        private Directionality directionality = Directionality.DIRECTED;
        private List<AssertionParticipant> participants = new ArrayList<>();
        private Instant validFrom;
        private Instant validTo;
        private Instant textValidFrom;
        private Instant textValidTo;
        private TimeKind timeKind = TimeKind.STATE;
        private TimePrecision timePrecision = TimePrecision.UNKNOWN;
        private String timeZone = "UTC";
        private boolean timeUnknown;
        private ValiditySource validitySource = ValiditySource.ASSERTION_ONLY;
        private DocumentValiditySnapshot documentValiditySnapshot;
        private String documentLifecycleEventId;
        private String sourceProvisionId;
        private boolean provisionUnresolved;
        private Instant recordedAt = Instant.now();
        private Instant supersededAt;
        private Instant retractedAt;
        private AssertionStatus status = AssertionStatus.ACTIVE;
        private EndReason endReason;
        private List<String> supersedesAssertionIds = new ArrayList<>();
        private double confidence = 1.0d;
        private String description;
        private Map<String, Object> attributes = new LinkedHashMap<>();
        private List<AssertionEvidence> evidence = new ArrayList<>();
        private String sourceDocumentId;
        private String sourceRevisionId;
        private String sourceChunkId;
        private ProjectionState projectionState = ProjectionState.PENDING;
        private String projectedEdgeId;
        private Instant projectedAt;

        private Builder(RelationAssertion source) {
            if (source == null) {
                return;
            }
            this.assertionId = source.assertionId();
            this.factId = source.factId();
            this.versionNo = source.versionNo();
            this.idempotencyKey = source.idempotencyKey();
            this.workspaceId = source.workspaceId();
            this.ontologyVersion = source.ontologyVersion();
            this.contractHash = source.contractHash();
            this.relationType = source.relationType();
            this.directionality = source.directionality();
            this.participants = new ArrayList<>(source.participants());
            this.validFrom = source.validFrom();
            this.validTo = source.validTo();
            this.textValidFrom = source.textValidFrom();
            this.textValidTo = source.textValidTo();
            this.timeKind = source.timeKind();
            this.timePrecision = source.timePrecision();
            this.timeZone = source.timeZone();
            this.timeUnknown = source.timeUnknown();
            this.validitySource = source.validitySource();
            this.documentValiditySnapshot = source.documentValiditySnapshot();
            this.documentLifecycleEventId = source.documentLifecycleEventId();
            this.sourceProvisionId = source.sourceProvisionId();
            this.provisionUnresolved = source.provisionUnresolved();
            this.recordedAt = source.recordedAt();
            this.supersededAt = source.supersededAt();
            this.retractedAt = source.retractedAt();
            this.status = source.status();
            this.endReason = source.endReason();
            this.supersedesAssertionIds = new ArrayList<>(source.supersedesAssertionIds());
            this.confidence = source.confidence();
            this.description = source.description();
            this.attributes = new LinkedHashMap<>(source.attributes());
            this.evidence = new ArrayList<>(source.evidence());
            this.sourceDocumentId = source.sourceDocumentId();
            this.sourceRevisionId = source.sourceRevisionId();
            this.sourceChunkId = source.sourceChunkId();
            this.projectionState = source.projectionState();
            this.projectedEdgeId = source.projectedEdgeId();
            this.projectedAt = source.projectedAt();
        }

        public Builder assertionId(String value) { this.assertionId = value; return this; }
        public Builder factId(String value) { this.factId = value; return this; }
        public Builder versionNo(int value) { this.versionNo = value; return this; }
        public Builder idempotencyKey(String value) { this.idempotencyKey = value; return this; }
        public Builder workspaceId(String value) { this.workspaceId = value; return this; }
        public Builder ontologyVersion(String value) { this.ontologyVersion = value; return this; }
        public Builder contractHash(String value) { this.contractHash = value; return this; }
        public Builder relationType(String value) { this.relationType = value; return this; }
        public Builder directionality(Directionality value) { this.directionality = value; return this; }
        public Builder participants(List<AssertionParticipant> value) { this.participants = new ArrayList<>(value); return this; }
        public Builder addParticipant(AssertionParticipant value) { this.participants.add(value); return this; }
        public Builder validFrom(Instant value) { this.validFrom = value; return this; }
        public Builder validTo(Instant value) { this.validTo = value; return this; }
        public Builder textValidFrom(Instant value) { this.textValidFrom = value; return this; }
        public Builder textValidTo(Instant value) { this.textValidTo = value; return this; }
        public Builder timeKind(TimeKind value) { this.timeKind = value; return this; }
        public Builder timePrecision(TimePrecision value) { this.timePrecision = value; return this; }
        public Builder timeZone(String value) { this.timeZone = value; return this; }
        public Builder timeUnknown(boolean value) { this.timeUnknown = value; return this; }
        public Builder validitySource(ValiditySource value) { this.validitySource = value; return this; }
        public Builder documentValiditySnapshot(DocumentValiditySnapshot value) { this.documentValiditySnapshot = value; return this; }
        public Builder documentLifecycleEventId(String value) { this.documentLifecycleEventId = value; return this; }
        public Builder sourceProvisionId(String value) { this.sourceProvisionId = value; return this; }
        public Builder provisionUnresolved(boolean value) { this.provisionUnresolved = value; return this; }
        public Builder recordedAt(Instant value) { this.recordedAt = value; return this; }
        public Builder supersededAt(Instant value) { this.supersededAt = value; return this; }
        public Builder retractedAt(Instant value) { this.retractedAt = value; return this; }
        public Builder status(AssertionStatus value) { this.status = value; return this; }
        public Builder endReason(EndReason value) { this.endReason = value; return this; }
        public Builder supersedesAssertionIds(List<String> value) { this.supersedesAssertionIds = new ArrayList<>(value); return this; }
        public Builder confidence(double value) { this.confidence = value; return this; }
        public Builder description(String value) { this.description = value; return this; }
        public Builder attributes(Map<String, Object> value) { this.attributes = new LinkedHashMap<>(value); return this; }
        public Builder evidence(List<AssertionEvidence> value) { this.evidence = new ArrayList<>(value); return this; }
        public Builder sourceDocumentId(String value) { this.sourceDocumentId = value; return this; }
        public Builder sourceRevisionId(String value) { this.sourceRevisionId = value; return this; }
        public Builder sourceChunkId(String value) { this.sourceChunkId = value; return this; }
        public Builder projectionState(ProjectionState value) { this.projectionState = value; return this; }
        public Builder projectedEdgeId(String value) { this.projectedEdgeId = value; return this; }
        public Builder projectedAt(Instant value) { this.projectedAt = value; return this; }

        public RelationAssertion build() {
            return new RelationAssertion(
                assertionId == null ? TimeOrderedIds.nextString() : assertionId,
                factId, versionNo, idempotencyKey, workspaceId, ontologyVersion, contractHash,
                relationType, directionality, participants, validFrom, validTo,
                textValidFrom, textValidTo, timeKind, timePrecision, timeZone, timeUnknown,
                validitySource, documentValiditySnapshot, documentLifecycleEventId,
                sourceProvisionId, provisionUnresolved, recordedAt, supersededAt, retractedAt,
                status, endReason, supersedesAssertionIds, confidence, description, attributes,
                evidence, sourceDocumentId, sourceRevisionId, sourceChunkId, projectionState,
                projectedEdgeId, projectedAt
            );
        }
    }
}
