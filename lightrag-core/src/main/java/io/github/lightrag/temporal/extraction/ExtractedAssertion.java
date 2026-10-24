package io.github.lightrag.temporal.extraction;

import io.github.lightrag.temporal.AssertionEvidence;
import io.github.lightrag.temporal.AssertionParticipant;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.ValiditySource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Raw LLM extraction of a relation assertion before contract binding.
 */
public record ExtractedAssertion(
    String relationType,
    Directionality directionality,
    String subjectEntityId,
    String subjectEntityType,
    String objectEntityId,
    String objectEntityType,
    List<AssertionParticipant> auxiliaryParticipants,
    String validFromText,
    String validToText,
    TimeKind timeKind,
    ValiditySource validitySource,
    Map<String, Object> attributes,
    String description,
    double confidence,
    List<AssertionEvidence> evidence,
    String sourceDocumentId,
    String sourceChunkId,
    String sourceRevisionId,
    Instant referenceTime,
    String timeZone,
    String provisionId,
    boolean textSupported
) {
    public ExtractedAssertion {
        relationType = requireText(relationType, "relationType");
        directionality = directionality == null ? Directionality.DIRECTED : directionality;
        subjectEntityId = requireText(subjectEntityId, "subjectEntityId");
        objectEntityId = requireText(objectEntityId, "objectEntityId");
        subjectEntityType = blankToNull(subjectEntityType);
        objectEntityType = blankToNull(objectEntityType);

        List<AssertionParticipant> auxiliaries = new ArrayList<>();
        int ordinal = 2;
        if (auxiliaryParticipants != null) {
            for (AssertionParticipant participant : auxiliaryParticipants) {
                Objects.requireNonNull(participant, "auxiliary participant");
                String role = participant.role().strip().toUpperCase(Locale.ROOT);
                if (AssertionParticipant.SUBJECT.equals(role) || AssertionParticipant.OBJECT.equals(role)) {
                    throw new TemporalValidationException(
                        TemporalDiagnostics.ASSERTION_PARTICIPANT_INVALID,
                        "auxiliary participants must not use identity roles"
                    );
                }
                auxiliaries.add(new AssertionParticipant(
                    role, participant.entityId(), ordinal++, participant.entityType()
                ));
            }
        }
        auxiliaryParticipants = List.copyOf(auxiliaries);

        validFromText = blankToNull(validFromText);
        validToText = blankToNull(validToText);
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
        description = blankToNull(description);
        evidence = evidence == null ? List.of() : List.copyOf(evidence);
        sourceDocumentId = blankToNull(sourceDocumentId);
        sourceChunkId = blankToNull(sourceChunkId);
        sourceRevisionId = blankToNull(sourceRevisionId);
        timeZone = blankToNull(timeZone);
        provisionId = blankToNull(provisionId);
    }

    /**
     * Participants in canonical ordinal order: SUBJECT (0), OBJECT (1), auxiliaries (2+).
     */
    public List<AssertionParticipant> participants() {
        List<AssertionParticipant> participants = new ArrayList<>(2 + auxiliaryParticipants.size());
        participants.add(new AssertionParticipant(
            AssertionParticipant.SUBJECT, subjectEntityId, 0, subjectEntityType
        ));
        participants.add(new AssertionParticipant(
            AssertionParticipant.OBJECT, objectEntityId, 1, objectEntityType
        ));
        participants.addAll(auxiliaryParticipants);
        return List.copyOf(participants);
    }

    public static Builder builder() {
        return new Builder();
    }

    private static String requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        String stripped = value.strip();
        if (stripped.isEmpty()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.ASSERTION_PARTICIPANT_INVALID,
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
        private String relationType;
        private Directionality directionality = Directionality.DIRECTED;
        private String subjectEntityId;
        private String subjectEntityType;
        private String objectEntityId;
        private String objectEntityType;
        private List<AssertionParticipant> auxiliaryParticipants = new ArrayList<>();
        private String validFromText;
        private String validToText;
        private TimeKind timeKind;
        private ValiditySource validitySource;
        private Map<String, Object> attributes = new LinkedHashMap<>();
        private String description;
        private double confidence = 1.0d;
        private List<AssertionEvidence> evidence = new ArrayList<>();
        private String sourceDocumentId;
        private String sourceChunkId;
        private String sourceRevisionId;
        private Instant referenceTime;
        private String timeZone;
        private String provisionId;
        private boolean textSupported;

        public Builder relationType(String value) { this.relationType = value; return this; }
        public Builder directionality(Directionality value) { this.directionality = value; return this; }
        public Builder subject(String entityId, String entityType) {
            this.subjectEntityId = entityId;
            this.subjectEntityType = entityType;
            return this;
        }
        public Builder object(String entityId, String entityType) {
            this.objectEntityId = entityId;
            this.objectEntityType = entityType;
            return this;
        }
        public Builder auxiliary(String role, String entityId, String entityType) {
            this.auxiliaryParticipants.add(new AssertionParticipant(role, entityId, 0, entityType));
            return this;
        }
        public Builder auxiliaryParticipants(List<AssertionParticipant> value) {
            this.auxiliaryParticipants = new ArrayList<>(value);
            return this;
        }
        public Builder validFromText(String value) { this.validFromText = value; return this; }
        public Builder validToText(String value) { this.validToText = value; return this; }
        public Builder timeKind(TimeKind value) { this.timeKind = value; return this; }
        public Builder validitySource(ValiditySource value) { this.validitySource = value; return this; }
        public Builder attributes(Map<String, Object> value) { this.attributes = new LinkedHashMap<>(value); return this; }
        public Builder attribute(String key, Object value) { this.attributes.put(key, value); return this; }
        public Builder description(String value) { this.description = value; return this; }
        public Builder confidence(double value) { this.confidence = value; return this; }
        public Builder evidence(List<AssertionEvidence> value) { this.evidence = new ArrayList<>(value); return this; }
        public Builder evidence(AssertionEvidence value) { this.evidence.add(value); return this; }
        public Builder sourceDocumentId(String value) { this.sourceDocumentId = value; return this; }
        public Builder sourceChunkId(String value) { this.sourceChunkId = value; return this; }
        public Builder sourceRevisionId(String value) { this.sourceRevisionId = value; return this; }
        public Builder referenceTime(Instant value) { this.referenceTime = value; return this; }
        public Builder timeZone(String value) { this.timeZone = value; return this; }
        public Builder provisionId(String value) { this.provisionId = value; return this; }
        public Builder textSupported(boolean value) { this.textSupported = value; return this; }

        public ExtractedAssertion build() {
            return new ExtractedAssertion(
                relationType, directionality, subjectEntityId, subjectEntityType,
                objectEntityId, objectEntityType, auxiliaryParticipants,
                validFromText, validToText, timeKind, validitySource, attributes,
                description, confidence, evidence, sourceDocumentId, sourceChunkId,
                sourceRevisionId, referenceTime, timeZone, provisionId, textSupported
            );
        }
    }
}
