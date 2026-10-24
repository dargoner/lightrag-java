package io.github.lightrag.temporal.extraction;

import io.github.lightrag.ontology.ExtractionMode;
import io.github.lightrag.temporal.AssertionEvidence;
import io.github.lightrag.temporal.AssertionParticipant;
import io.github.lightrag.temporal.AssertionStatus;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.DocumentValidityPolicy;
import io.github.lightrag.temporal.DocumentValiditySnapshot;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.MissingValidityBehavior;
import io.github.lightrag.temporal.ProjectionState;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalProfile;
import io.github.lightrag.temporal.TemporalProfileKind;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.ValidityRequirement;
import io.github.lightrag.temporal.ValiditySource;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class AssertionExtractionValidatorTest {

    private static final Instant RECORDED_AT = Instant.parse("2024-06-01T00:00:00Z");
    private static final TemporalProfile STATE_REQUIRED = new TemporalProfile(
        TemporalProfileKind.STATE_WINDOW,
        ValidityRequirement.REQUIRED,
        TimePrecision.DAY,
        true,
        false,
        ValiditySource.ASSERTION_ONLY,
        Set.of()
    );
    private static final TemporalProfile DOCUMENT_REQUIRED = new TemporalProfile(
        TemporalProfileKind.STATE_WINDOW,
        ValidityRequirement.REQUIRED,
        TimePrecision.DAY,
        true,
        true,
        ValiditySource.DOCUMENT_ONLY,
        Set.of(DocumentType.LAW)
    );

    private final AssertionExtractionValidator validator = new AssertionExtractionValidator();

    @Test
    void strictAcceptsKnownRelationAndBuildsAssertion() {
        AssertionExtractionContract contract = contract();
        ExtractedAssertion extracted = worksFor("2024-01-01")
            .auxiliary("instrument", "e-3", "Tool")
            .build();

        ExtractionDecision decision = validator.validate(
            extracted, contract, Optional.empty(), RECORDED_AT, ExtractionMode.STRICT
        );

        assertThat(decision.accepted()).isTrue();
        RelationAssertion assertion = decision.assertion();
        assertThat(assertion).isNotNull();
        assertThat(assertion.versionNo()).isEqualTo(1);
        assertThat(assertion.status()).isEqualTo(AssertionStatus.ACTIVE);
        assertThat(assertion.projectionState()).isEqualTo(ProjectionState.PENDING);
        assertThat(assertion.ontologyVersion()).isEqualTo("v1");
        assertThat(assertion.contractHash()).isEqualTo(contract.contractHash());
        assertThat(assertion.relationType()).isEqualTo("works_for");
        assertThat(assertion.directionality()).isEqualTo(Directionality.DIRECTED);
        assertThat(assertion.workspaceId()).isEqualTo("ws-1");
        assertThat(assertion.validFrom()).isEqualTo(Instant.parse("2023-12-31T16:00:00Z"));
        assertThat(assertion.validTo()).isNull();
        assertThat(assertion.timeKind()).isEqualTo(io.github.lightrag.temporal.TimeKind.STATE);
        assertThat(assertion.timeZone()).isEqualTo("Asia/Shanghai");
        assertThat(assertion.recordedAt()).isEqualTo(RECORDED_AT);
        assertThat(assertion.factId()).isEqualTo(FactIdentity.factId(
            "ws-1", "works_for", Directionality.DIRECTED, extracted.participants()
        ));
        assertThat(assertion.participants())
            .extracting(AssertionParticipant::role, AssertionParticipant::ordinal)
            .containsExactly(
                org.assertj.core.groups.Tuple.tuple("SUBJECT", 0),
                org.assertj.core.groups.Tuple.tuple("OBJECT", 1),
                org.assertj.core.groups.Tuple.tuple("INSTRUMENT", 2)
            );
    }

    @Test
    void strictRejectsUnknownRelation() {
        ExtractedAssertion extracted = worksFor("2024-01-01")
            .relationType("invented")
            .textSupported(true)
            .build();

        ExtractionDecision decision = validator.validate(
            extracted, contract(), Optional.empty(), RECORDED_AT, ExtractionMode.STRICT
        );

        assertThat(decision.accepted()).isFalse();
        assertThat(decision.assertion()).isNull();
        assertThat(decision.reason()).isEqualTo(TemporalDiagnostics.EXTRACTION_RELATION_UNKNOWN);
        assertThat(decision.diagnostics()).extracting(ExtractionDiagnostic::code)
            .contains(TemporalDiagnostics.EXTRACTION_RELATION_UNKNOWN);
    }

    @Test
    void preferAcceptsUnknownRelationOnlyWhenTextSupported() {
        AssertionExtractionContract contract = contract();
        ExtractedAssertion unsupported = worksFor("2024-01-01")
            .relationType("invented")
            .textSupported(false)
            .build();
        ExtractedAssertion supported = worksFor("2024-01-01")
            .relationType("invented")
            .textSupported(true)
            .build();

        ExtractionDecision rejected = validator.validate(
            unsupported, contract, Optional.empty(), RECORDED_AT, ExtractionMode.PREFER
        );
        ExtractionDecision accepted = validator.validate(
            supported, contract, Optional.empty(), RECORDED_AT, ExtractionMode.PREFER
        );

        assertThat(rejected.accepted()).isFalse();
        assertThat(rejected.reason()).isEqualTo(TemporalDiagnostics.EXTRACTION_RELATION_UNKNOWN);
        assertThat(accepted.accepted()).isTrue();
        assertThat(accepted.assertion().relationType()).isEqualTo("invented");
        assertThat(accepted.diagnostics()).extracting(ExtractionDiagnostic::code)
            .contains(TemporalDiagnostics.EXTRACTION_RELATION_UNKNOWN);
    }

    @Test
    void openAcceptsUnknownRelationWithFallbackProfile() {
        ExtractedAssertion extracted = worksFor(null)
            .relationType("invented")
            .textSupported(false)
            .build();

        ExtractionDecision decision = validator.validate(
            extracted, contract(), Optional.empty(), RECORDED_AT, ExtractionMode.OPEN
        );

        assertThat(decision.accepted()).isTrue();
        RelationAssertion assertion = decision.assertion();
        assertThat(assertion.timeUnknown()).isTrue();
        assertThat(assertion.validFrom()).isNull();
        assertThat(assertion.directionality()).isEqualTo(Directionality.DIRECTED);
        assertThat(decision.diagnostics()).extracting(ExtractionDiagnostic::code)
            .contains(TemporalDiagnostics.EXTRACTION_RELATION_UNKNOWN);
    }

    @Test
    void rejectsMissingEvidenceInEveryMode() {
        ExtractedAssertion extracted = ExtractedAssertion.builder()
            .relationType("works_for")
            .subject("e-1", "Person")
            .object("e-2", "Organization")
            .validFromText("2024-01-01")
            .timeZone("Asia/Shanghai")
            .attribute("position", "engineer")
            .build();

        for (ExtractionMode mode : ExtractionMode.values()) {
            ExtractionDecision decision = validator.validate(
                extracted, contract(), Optional.empty(), RECORDED_AT, mode
            );
            assertThat(decision.accepted()).isFalse();
            assertThat(decision.reason()).isEqualTo(TemporalDiagnostics.EXTRACTION_EVIDENCE_REQUIRED);
        }
    }

    @Test
    void rejectsMissingRequiredAttribute() {
        ExtractedAssertion extracted = ExtractedAssertion.builder()
            .relationType("works_for")
            .subject("e-1", "Person")
            .object("e-2", "Organization")
            .validFromText("2024-01-01")
            .timeZone("Asia/Shanghai")
            .evidence(evidence())
            .build();

        ExtractionDecision decision = validator.validate(
            extracted, contract(), Optional.empty(), RECORDED_AT, ExtractionMode.STRICT
        );

        assertThat(decision.accepted()).isFalse();
        assertThat(decision.reason()).isEqualTo(ExtractionDiagnostic.EXTRACTION_ATTRIBUTE_REQUIRED);
    }

    @Test
    void strictRejectsRequiredTimeMissingButPreferKeepsItUnknown() {
        AssertionExtractionContract contract = contract();
        ExtractedAssertion extracted = worksFor(null).build();

        ExtractionDecision strict = validator.validate(
            extracted, contract, Optional.empty(), RECORDED_AT, ExtractionMode.STRICT
        );
        ExtractionDecision prefer = validator.validate(
            extracted, contract, Optional.empty(), RECORDED_AT, ExtractionMode.PREFER
        );

        assertThat(strict.accepted()).isFalse();
        assertThat(strict.reason()).isEqualTo(TemporalDiagnostics.EXTRACTION_TIME_REQUIRED);
        assertThat(prefer.accepted()).isTrue();
        assertThat(prefer.assertion().timeUnknown()).isTrue();
        assertThat(prefer.assertion().validFrom()).isNull();
        assertThat(prefer.diagnostics()).extracting(ExtractionDiagnostic::code)
            .contains(TemporalDiagnostics.EXTRACTION_TIME_REQUIRED);
    }

    @Test
    void rejectsUnsupportedValiditySource() {
        TemporalProfile clipped = new TemporalProfile(
            TemporalProfileKind.STATE_WINDOW,
            ValidityRequirement.REQUIRED,
            TimePrecision.DAY,
            true,
            false,
            ValiditySource.DOCUMENT_CLIPPED,
            Set.of(DocumentType.LAW)
        );
        AssertionExtractionContract contract = AssertionExtractionContract.builder()
            .workspaceId("ws-1")
            .ontologyVersion("v1")
            .relation(AssertionExtractionContract.RelationContract.of(
                "works_for", Directionality.DIRECTED, clipped, "position"
            ))
            .build();
        ExtractedAssertion extracted = worksFor("2024-01-01").build();

        ExtractionDecision decision = validator.validate(
            extracted, contract, Optional.empty(), RECORDED_AT, ExtractionMode.PREFER
        );

        assertThat(decision.accepted()).isFalse();
        assertThat(decision.reason()).isEqualTo(TemporalDiagnostics.UNSUPPORTED_VALIDITY_SOURCE);
    }

    @Test
    void extractedValiditySourceCannotOverrideTheContract() {
        ExtractedAssertion extracted = worksFor("2024-01-01")
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .build();

        ExtractionDecision decision = validator.validate(
            extracted, contract(), Optional.empty(), RECORDED_AT, ExtractionMode.PREFER
        );

        assertThat(decision.accepted()).isTrue();
        assertThat(decision.assertion().validitySource()).isEqualTo(ValiditySource.ASSERTION_ONLY);
        assertThat(decision.diagnostics()).extracting(ExtractionDiagnostic::code)
            .contains(TemporalDiagnostics.EXTRACTION_VALIDITY_SOURCE_IGNORED);
    }

    @Test
    void documentOnlyAssertionCarriesWindowAndSnapshot() {
        AssertionExtractionContract contract = AssertionExtractionContract.builder()
            .workspaceId("ws-1")
            .ontologyVersion("v1")
            .documentValidityPolicy(new DocumentValidityPolicy(
                true,
                ValiditySource.DOCUMENT_ONLY,
                Set.of(DocumentType.LAW),
                MissingValidityBehavior.REVIEW
            ))
            .relation("policy_applies_to", Directionality.DIRECTED, DOCUMENT_REQUIRED)
            .build();
        DocumentValiditySnapshot snapshot = new DocumentValiditySnapshot(
            "doc-1",
            List.of(new TimeInterval(
                Instant.parse("2020-01-01T00:00:00Z"),
                Instant.parse("2025-01-01T00:00:00Z"),
                TimePrecision.YEAR
            )),
            TimePrecision.YEAR,
            "Asia/Shanghai",
            false,
            "evt-1",
            RECORDED_AT
        );
        ExtractedAssertion extracted = worksFor("2024-01-01")
            .relationType("policy_applies_to")
            .build();

        ExtractionDecision decision = validator.validate(
            extracted, contract, Optional.of(snapshot), RECORDED_AT, ExtractionMode.STRICT
        );

        assertThat(decision.accepted()).isTrue();
        RelationAssertion assertion = decision.assertion();
        assertThat(assertion.validitySource()).isEqualTo(ValiditySource.DOCUMENT_ONLY);
        assertThat(assertion.validFrom()).isEqualTo(Instant.parse("2020-01-01T00:00:00Z"));
        assertThat(assertion.validTo()).isEqualTo(Instant.parse("2025-01-01T00:00:00Z"));
        assertThat(assertion.textValidFrom()).isEqualTo(Instant.parse("2023-12-31T16:00:00Z"));
        assertThat(assertion.documentValiditySnapshot()).isSameAs(snapshot);
        assertThat(assertion.documentLifecycleEventId()).isEqualTo("evt-1");
        assertThat(decision.diagnostics()).extracting(ExtractionDiagnostic::code)
            .contains(TemporalDiagnostics.TEXT_TIME_IGNORED_BY_DOCUMENT_SCOPE);
    }

    @Test
    void factIdentityIsSymmetricForSymmetricRelations() {
        AssertionExtractionContract symmetric = AssertionExtractionContract.builder()
            .workspaceId("ws-1")
            .ontologyVersion("v1")
            .relation("related_to", Directionality.SYMMETRIC, TemporalProfile.stateWindow(TimePrecision.DAY))
            .build();
        ExtractedAssertion forward = relatedTo("related_to", "e-1", "e-2");
        ExtractedAssertion reversed = relatedTo("related_to", "e-2", "e-1");

        RelationAssertion first = validator.validate(
            forward, symmetric, Optional.empty(), RECORDED_AT, ExtractionMode.STRICT
        ).assertion();
        RelationAssertion second = validator.validate(
            reversed, symmetric, Optional.empty(), RECORDED_AT, ExtractionMode.STRICT
        ).assertion();

        assertThat(first.factId()).isEqualTo(second.factId());
    }

    @Test
    void factIdentityIsDirectedForDirectedRelations() {
        AssertionExtractionContract directed = AssertionExtractionContract.builder()
            .workspaceId("ws-1")
            .ontologyVersion("v1")
            .relation("knows", Directionality.DIRECTED, TemporalProfile.stateWindow(TimePrecision.DAY))
            .build();
        ExtractedAssertion forward = relatedTo("knows", "e-1", "e-2");
        ExtractedAssertion reversed = relatedTo("knows", "e-2", "e-1");

        RelationAssertion first = validator.validate(
            forward, directed, Optional.empty(), RECORDED_AT, ExtractionMode.STRICT
        ).assertion();
        RelationAssertion second = validator.validate(
            reversed, directed, Optional.empty(), RECORDED_AT, ExtractionMode.STRICT
        ).assertion();

        assertThat(first.factId()).isNotEqualTo(second.factId());
    }

    @Test
    void contractHashIsStableAcrossInsertionOrder() {
        AssertionExtractionContract first = AssertionExtractionContract.builder()
            .workspaceId("ws-1")
            .ontologyVersion("v1")
            .relation(AssertionExtractionContract.RelationContract.of(
                "alpha", Directionality.DIRECTED, STATE_REQUIRED, "code", "position"
            ))
            .relation("beta", Directionality.SYMMETRIC, TemporalProfile.stateWindow(TimePrecision.DAY))
            .build();
        AssertionExtractionContract second = AssertionExtractionContract.builder()
            .workspaceId("ws-1")
            .ontologyVersion("v1")
            .relation("beta", Directionality.SYMMETRIC, TemporalProfile.stateWindow(TimePrecision.DAY))
            .relation(AssertionExtractionContract.RelationContract.of(
                "alpha", Directionality.DIRECTED, STATE_REQUIRED, "position", "code"
            ))
            .build();
        AssertionExtractionContract changedPolicy = AssertionExtractionContract.builder()
            .workspaceId("ws-1")
            .ontologyVersion("v1")
            .documentValidityPolicy(new DocumentValidityPolicy(
                true, ValiditySource.ASSERTION_ONLY, Set.of(DocumentType.LAW), MissingValidityBehavior.REJECT
            ))
            .relation(AssertionExtractionContract.RelationContract.of(
                "alpha", Directionality.DIRECTED, STATE_REQUIRED, "code", "position"
            ))
            .relation("beta", Directionality.SYMMETRIC, TemporalProfile.stateWindow(TimePrecision.DAY))
            .build();

        assertThat(first.contractHash()).isEqualTo(second.contractHash());
        assertThat(changedPolicy.contractHash()).isNotEqualTo(first.contractHash());
        assertThat(first.isKnown("ALPHA")).isTrue();
        assertThat(first.requiredAttributes("Alpha")).containsExactlyInAnyOrder("code", "position");
    }

    @Test
    void contractHashChangesForEveryBehaviorFieldInIsolation() {
        java.util.Set<String> hashes = new java.util.HashSet<>();
        hashes.add(hash(STATE_REQUIRED, Directionality.DIRECTED, Set.of("position"), "v1",
            DocumentValidityPolicy.defaults()));

        TemporalProfile optional = new TemporalProfile(
            TemporalProfileKind.STATE_WINDOW, ValidityRequirement.OPTIONAL, TimePrecision.DAY,
            true, false, ValiditySource.ASSERTION_ONLY, Set.of());
        TemporalProfile monthPrecision = new TemporalProfile(
            TemporalProfileKind.STATE_WINDOW, ValidityRequirement.REQUIRED, TimePrecision.MONTH,
            true, false, ValiditySource.ASSERTION_ONLY, Set.of());
        TemporalProfile closed = new TemporalProfile(
            TemporalProfileKind.STATE_WINDOW, ValidityRequirement.REQUIRED, TimePrecision.DAY,
            false, false, ValiditySource.ASSERTION_ONLY, Set.of());
        TemporalProfile unknownAllowed = new TemporalProfile(
            TemporalProfileKind.STATE_WINDOW, ValidityRequirement.REQUIRED, TimePrecision.DAY,
            true, true, ValiditySource.ASSERTION_ONLY, Set.of());
        TemporalProfile documentSource = new TemporalProfile(
            TemporalProfileKind.STATE_WINDOW, ValidityRequirement.REQUIRED, TimePrecision.DAY,
            true, false, ValiditySource.DOCUMENT_ONLY, Set.of(DocumentType.POLICY));
        TemporalProfile typedDocuments = new TemporalProfile(
            TemporalProfileKind.STATE_WINDOW, ValidityRequirement.REQUIRED, TimePrecision.DAY,
            true, false, ValiditySource.ASSERTION_ONLY, Set.of(DocumentType.POLICY));
        TemporalProfile planProfile = new TemporalProfile(
            TemporalProfileKind.PLAN_WINDOW, ValidityRequirement.REQUIRED, TimePrecision.DAY,
            true, false, ValiditySource.ASSERTION_ONLY, Set.of());

        List<String> variants = List.of(
            hash(optional, Directionality.DIRECTED, Set.of("position"), "v1", DocumentValidityPolicy.defaults()),
            hash(STATE_REQUIRED, Directionality.SYMMETRIC, Set.of("position"), "v1", DocumentValidityPolicy.defaults()),
            hash(STATE_REQUIRED, Directionality.DIRECTED, Set.of("level"), "v1", DocumentValidityPolicy.defaults()),
            hash(monthPrecision, Directionality.DIRECTED, Set.of("position"), "v1", DocumentValidityPolicy.defaults()),
            hash(closed, Directionality.DIRECTED, Set.of("position"), "v1", DocumentValidityPolicy.defaults()),
            hash(unknownAllowed, Directionality.DIRECTED, Set.of("position"), "v1", DocumentValidityPolicy.defaults()),
            hash(documentSource, Directionality.DIRECTED, Set.of("position"), "v1", DocumentValidityPolicy.defaults()),
            hash(typedDocuments, Directionality.DIRECTED, Set.of("position"), "v1", DocumentValidityPolicy.defaults()),
            hash(planProfile, Directionality.DIRECTED, Set.of("position"), "v1", DocumentValidityPolicy.defaults()),
            hash(STATE_REQUIRED, Directionality.DIRECTED, Set.of("position"), "v2", DocumentValidityPolicy.defaults()),
            hash(STATE_REQUIRED, Directionality.DIRECTED, Set.of("position"), "v1",
                new DocumentValidityPolicy(false, ValiditySource.ASSERTION_ONLY,
                    Set.of(DocumentType.LAW), MissingValidityBehavior.UNKNOWN)),
            hash(STATE_REQUIRED, Directionality.DIRECTED, Set.of("position"), "v1",
                new DocumentValidityPolicy(false, ValiditySource.DOCUMENT_ONLY,
                    Set.of(DocumentType.LAW), MissingValidityBehavior.UNKNOWN)),
            hash(STATE_REQUIRED, Directionality.DIRECTED, Set.of("position"), "v1",
                new DocumentValidityPolicy(false, ValiditySource.ASSERTION_ONLY,
                    Set.of(DocumentType.LAW), MissingValidityBehavior.REJECT)),
            hash(STATE_REQUIRED, Directionality.DIRECTED, Set.of("position"), "v1",
                new DocumentValidityPolicy(true, ValiditySource.ASSERTION_ONLY,
                    Set.of(DocumentType.LAW), MissingValidityBehavior.UNKNOWN))
        );

        for (String variant : variants) {
            assertThat(hashes).doesNotContain(variant);
            hashes.add(variant);
        }
    }

    private static String hash(
        TemporalProfile profile,
        Directionality directionality,
        Set<String> attributes,
        String ontologyVersion,
        DocumentValidityPolicy policy
    ) {
        return AssertionExtractionContract.builder()
            .workspaceId("ws-1")
            .ontologyVersion(ontologyVersion)
            .documentValidityPolicy(policy)
            .relation(AssertionExtractionContract.RelationContract.of(
                "alpha", directionality, profile, attributes.toArray(String[]::new)
            ))
            .build()
            .contractHash();
    }

    private static AssertionExtractionContract contract() {
        return AssertionExtractionContract.builder()
            .workspaceId("ws-1")
            .ontologyVersion("v1")
            .relation(AssertionExtractionContract.RelationContract.of(
                "works_for", Directionality.DIRECTED, STATE_REQUIRED, "position"
            ))
            .build();
    }

    private static ExtractedAssertion.Builder worksFor(String fromText) {
        return ExtractedAssertion.builder()
            .relationType("works_for")
            .subject("e-1", "Person")
            .object("e-2", "Organization")
            .validFromText(fromText)
            .timeZone("Asia/Shanghai")
            .attribute("position", "engineer")
            .evidence(evidence())
            .sourceDocumentId("doc-1")
            .sourceChunkId("chunk-1")
            .confidence(0.92d);
    }

    private static ExtractedAssertion relatedTo(String relationType, String subject, String object) {
        return ExtractedAssertion.builder()
            .relationType(relationType)
            .subject(subject, "Person")
            .object(object, "Person")
            .validFromText("2024-01-01")
            .timeZone("Asia/Shanghai")
            .evidence(evidence())
            .build();
    }

    private static AssertionEvidence evidence() {
        return new AssertionEvidence("chunk-1", "doc-1", "quote", 0, 5, 0.9, null);
    }
}
