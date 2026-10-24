package io.github.lightrag.temporal.query;

import io.github.lightrag.temporal.AssertionStatus;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.ValiditySource;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public record TemporalFactHit(
    String assertionId,
    String factId,
    String edgeId,
    int versionNo,
    List<ParticipantView> participants,
    Map<String, Object> attributes,
    Instant validFrom,
    Instant validTo,
    TimeKind timeKind,
    TimePrecision timePrecision,
    boolean timeUnknown,
    AssertionStatus status,
    boolean auditOnly,
    List<String> supersededByAssertionIds,
    ValiditySource validitySource,
    boolean documentScoped,
    List<String> sourceDocumentIds,
    String sourceProvisionId,
    DocumentValidityView documentValidity,
    double confidence,
    List<String> evidenceChunkIds
) {
    public TemporalFactHit {
        participants = participants == null ? List.of() : List.copyOf(participants);
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
        supersededByAssertionIds = supersededByAssertionIds == null ? List.of() : List.copyOf(supersededByAssertionIds);
        sourceDocumentIds = sourceDocumentIds == null ? List.of() : List.copyOf(sourceDocumentIds);
        evidenceChunkIds = evidenceChunkIds == null ? List.of() : List.copyOf(evidenceChunkIds);
    }
}
