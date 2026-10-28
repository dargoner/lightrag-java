package io.github.lightrag.temporal.extraction;

import io.github.lightrag.ontology.ExtractionMode;
import io.github.lightrag.temporal.AssertionEvidence;
import io.github.lightrag.temporal.AssertionParticipant;
import io.github.lightrag.temporal.AssertionStatus;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.DocumentValiditySnapshot;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.ProjectionState;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.SourceTextProof;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalProfile;
import io.github.lightrag.temporal.ValidityRequirement;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Single validation entry point: relation resolution, evidence, time and contract binding.
 */
public final class AssertionExtractionValidator {

    public static final String EXTRACTION_CONFIDENCE_INVALID = "EXTRACTION_CONFIDENCE_INVALID";

    private final TimeNormalizer timeNormalizer;

    public AssertionExtractionValidator() {
        this(new TimeNormalizer());
    }

    public AssertionExtractionValidator(TimeNormalizer timeNormalizer) {
        this.timeNormalizer = Objects.requireNonNull(timeNormalizer, "timeNormalizer");
    }

    public ExtractionDecision validate(
        ExtractedAssertion extracted,
        AssertionExtractionContract contract,
        Optional<DocumentValiditySnapshot> documentValidity,
        Instant recordedAt,
        ExtractionMode mode
    ) {
        return validate(extracted, contract, documentValidity, recordedAt, mode, null);
    }

    /** Uses a previously evidence-validated normalization without parsing untrusted raw dates again. */
    public ExtractionDecision validate(
        ExtractedAssertion extracted,
        AssertionExtractionContract contract,
        Optional<DocumentValiditySnapshot> documentValidity,
        Instant recordedAt,
        ExtractionMode mode,
        NormalizedTime validatedTime
    ) {
        Objects.requireNonNull(extracted, "extracted");
        Objects.requireNonNull(contract, "contract");
        Objects.requireNonNull(recordedAt, "recordedAt");
        Objects.requireNonNull(mode, "mode");
        DocumentValiditySnapshot snapshot = documentValidity == null ? null : documentValidity.orElse(null);

        List<ExtractionDiagnostic> diagnostics = new ArrayList<>();
        boolean known = contract.isKnown(extracted.relationType());
        if (!known) {
            ExtractionDiagnostic unknown = ExtractionDiagnostic.of(
                TemporalDiagnostics.EXTRACTION_RELATION_UNKNOWN,
                "unknown relation type: " + extracted.relationType()
            );
            diagnostics.add(unknown);
            if (mode == ExtractionMode.STRICT) {
                return ExtractionDecision.reject(unknown.code(), diagnostics);
            }
            if (mode == ExtractionMode.PREFER && !extracted.textSupported()) {
                return ExtractionDecision.reject(unknown.code(), diagnostics);
            }
        }

        if (extracted.evidence().isEmpty()) {
            ExtractionDiagnostic missing = ExtractionDiagnostic.of(
                TemporalDiagnostics.EXTRACTION_EVIDENCE_REQUIRED,
                "at least one evidence span is required"
            );
            diagnostics.add(missing);
            return ExtractionDecision.reject(missing.code(), diagnostics);
        }

        if (extracted.confidence() < 0.0d || extracted.confidence() > 1.0d) {
            ExtractionDiagnostic invalid = ExtractionDiagnostic.of(
                EXTRACTION_CONFIDENCE_INVALID,
                "confidence must be within [0,1]: " + extracted.confidence()
            );
            diagnostics.add(invalid);
            return ExtractionDecision.reject(invalid.code(), diagnostics);
        }

        Optional<String> missingAttribute = firstMissingAttribute(extracted, contract);
        if (missingAttribute.isPresent()) {
            ExtractionDiagnostic required = ExtractionDiagnostic.of(
                ExtractionDiagnostic.EXTRACTION_ATTRIBUTE_REQUIRED,
                "required attribute is missing: " + missingAttribute.get()
            );
            diagnostics.add(required);
            return ExtractionDecision.reject(required.code(), diagnostics);
        }

        NormalizedTime normalized = validatedTime != null ? validatedTime : timeNormalizer.normalize(
            extracted, contract, snapshot, recordedAt
        );
        diagnostics.addAll(normalized.diagnostics());

        Optional<ExtractionDiagnostic> unsupported = diagnostics.stream()
            .filter(diagnostic -> TemporalDiagnostics.UNSUPPORTED_VALIDITY_SOURCE.equals(diagnostic.code()))
            .findFirst();
        if (unsupported.isPresent()) {
            return ExtractionDecision.reject(unsupported.get().code(), diagnostics);
        }

        TemporalProfile profile = contract.profile(extracted.relationType());
        if (mode == ExtractionMode.STRICT
            && normalized.timeUnknown()
            && (profile.validity() == ValidityRequirement.REQUIRED || !profile.unknownAllowed())) {
            boolean reported = diagnostics.stream()
                .anyMatch(diagnostic -> TemporalDiagnostics.EXTRACTION_TIME_REQUIRED.equals(diagnostic.code()));
            if (!reported) {
                diagnostics.add(ExtractionDiagnostic.of(
                    TemporalDiagnostics.EXTRACTION_TIME_REQUIRED,
                    "strict mode rejects an assertion without a resolvable valid time"
                ));
            }
            return ExtractionDecision.reject(TemporalDiagnostics.EXTRACTION_TIME_REQUIRED, diagnostics);
        }

        RelationAssertion assertion = buildAssertion(extracted, contract, normalized, recordedAt);
        return ExtractionDecision.accept(assertion, diagnostics);
    }

    private RelationAssertion buildAssertion(
        ExtractedAssertion extracted,
        AssertionExtractionContract contract,
        NormalizedTime normalized,
        Instant recordedAt
    ) {
        List<AssertionParticipant> participants = extracted.participants();
        String relationType = extracted.relationType();
        Directionality directionality = contract.directionality(relationType);
        String factId = FactIdentity.factId(
            contract.workspaceId(), relationType, directionality, participants
        );
        String idempotencyKey = FactIdentity.idempotencyKey(
            contract.workspaceId(), relationType, participants,
            extracted.sourceDocumentId(), extracted.sourceChunkId(), extracted.sourceRevisionId(),
            normalized.validFrom(), normalized.validTo(), extracted.description(),
            // The source-text proof is SDK evidence metadata, never part of the business identity.
            SourceTextProof.withoutReserved(extracted.attributes())
        );
        DocumentValiditySnapshot snapshot = normalized.snapshot();
        List<AssertionEvidence> evidence = extracted.evidence();

        RelationAssertion.Builder builder = RelationAssertion.builder()
            .factId(factId)
            .versionNo(1)
            .idempotencyKey(idempotencyKey)
            .workspaceId(contract.workspaceId())
            .ontologyVersion(contract.ontologyVersion())
            .contractHash(contract.contractHash())
            .relationType(relationType)
            .directionality(directionality)
            .participants(participants)
            .validFrom(normalized.validFrom())
            .validTo(normalized.validTo())
            .textValidFrom(normalized.textValidFrom())
            .textValidTo(normalized.textValidTo())
            .timeKind(normalized.timeKind())
            .timePrecision(normalized.precision())
            .timeZone(normalized.timeZone())
            .timeUnknown(normalized.timeUnknown())
            .validitySource(normalized.validitySource())
            .documentValiditySnapshot(snapshot)
            .documentLifecycleEventId(snapshot == null ? null : snapshot.documentLifecycleEventId())
            .sourceProvisionId(extracted.provisionId())
            .provisionUnresolved(false)
            .recordedAt(recordedAt)
            .status(AssertionStatus.ACTIVE)
            .projectionState(ProjectionState.PENDING)
            .confidence(extracted.confidence())
            .description(extracted.description())
            .attributes(new LinkedHashMap<>(extracted.attributes()))
            .evidence(evidence)
            .sourceDocumentId(extracted.sourceDocumentId())
            .sourceChunkId(extracted.sourceChunkId())
            .sourceRevisionId(extracted.sourceRevisionId());

        return builder.build();
    }

    private Optional<String> firstMissingAttribute(
        ExtractedAssertion extracted,
        AssertionExtractionContract contract
    ) {
        for (String attribute : contract.requiredAttributes(extracted.relationType())) {
            Object value = extracted.attributes().get(attribute);
            if (value == null || value instanceof String text && text.isBlank()) {
                return Optional.of(attribute);
            }
        }
        return Optional.empty();
    }
}
