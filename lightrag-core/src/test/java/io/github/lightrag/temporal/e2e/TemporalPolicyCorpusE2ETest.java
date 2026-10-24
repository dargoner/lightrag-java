package io.github.lightrag.temporal.e2e;

import io.github.lightrag.temporal.AssertionEvidence;
import io.github.lightrag.temporal.AssertionParticipant;
import io.github.lightrag.temporal.AssertionStatus;
import io.github.lightrag.temporal.Direction;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.DocumentEventType;
import io.github.lightrag.temporal.DocumentLifecycleEvent;
import io.github.lightrag.temporal.DocumentScope;
import io.github.lightrag.temporal.DocumentSelection;
import io.github.lightrag.temporal.DocumentStatus;
import io.github.lightrag.temporal.DocumentStatusFilter;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.DocumentValidity;
import io.github.lightrag.temporal.DocumentValiditySnapshot;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.ProjectionEvent;
import io.github.lightrag.temporal.ProjectionState;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.TemporalGraphView;
import io.github.lightrag.temporal.TemporalQuerySpec;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.TimeUnknownPolicy;
import io.github.lightrag.temporal.ValiditySource;
import io.github.lightrag.temporal.assertion.InMemoryRelationAssertionStore;
import io.github.lightrag.temporal.document.InMemoryDocumentValidityStore;
import io.github.lightrag.temporal.projection.DefaultTemporalGraphView;
import io.github.lightrag.temporal.projection.EdgeProjector;
import io.github.lightrag.temporal.projection.InMemoryRelationProjectionOutbox;
import io.github.lightrag.temporal.projection.InMemoryRelationProjectionStore;
import io.github.lightrag.temporal.query.DocumentValidityView;
import io.github.lightrag.temporal.query.TemporalFactHit;
import io.github.lightrag.temporal.query.TemporalFactView;
import io.github.lightrag.temporal.query.TemporalQueryEngine;
import io.github.lightrag.temporal.query.TemporalQueryResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end corpus test over a realistic housing-fund withdrawal policy corpus.
 *
 * <p>The corpus models four annual policies (2023-2026), a mid-2025 suspension, a retroactive
 * extraction correction, a retraction, an assertion-only source statement, and an unknown-time
 * assertion. It exercises the document lifecycle store, assertion store, projection layer, graph
 * view, and temporal query engine together.
 */
class TemporalPolicyCorpusE2ETest {

    private static final String WS = "kb-hf-temporal-e2e";
    private static final String ISOLATED_WS = "kb-hf-temporal-e2e-isolated";
    private static final String FAMILY = "family.hf.withdrawal";
    private static final String TOPIC = "housing-fund.withdrawal";

    private static final String DOC_2023 = "doc-hf-2023";
    private static final String DOC_2024 = "doc-hf-2024";
    private static final String DOC_2025 = "doc-hf-2025";
    private static final String DOC_2026 = "doc-hf-2026";
    private static final String DOC_2026_CHANGZHOU = "doc-hf-2026-changzhou";
    private static final String DOC_2026_SHANGHAI = "doc-hf-2026-shanghai";

    private static final String REL_HOME = "may_withdraw_for_home_purchase";
    private static final String REL_RENT = "may_withdraw_for_rent";
    private static final String REL_MED = "may_withdraw_for_medical";
    private static final String REL_PUBLISH = "publishes";
    private static final String REL_UNKNOWN = "may_withdraw_for_overseas";

    private static final String EMPLOYEE = "person:employee-czgjj";
    private static final String PURPOSE_HOME = "purpose:home-purchase";
    private static final String PURPOSE_RENT = "purpose:rent";
    private static final String PURPOSE_MED = "purpose:medical";
    private static final String PURPOSE_OVERSEAS = "purpose:overseas";

    private static final Instant Y2023 = Instant.parse("2023-01-01T00:00:00Z");
    private static final Instant Y2024 = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant Y2025 = Instant.parse("2025-01-01T00:00:00Z");
    private static final Instant Y2026 = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant SUSPEND_2025 = Instant.parse("2025-07-01T00:00:00Z");
    private static final Instant RESUME_2025 = Instant.parse("2025-10-01T00:00:00Z");
    private static final Instant SUPPLEMENT_2026 = Instant.parse("2026-06-01T00:00:00Z");
    private static final Instant NOW = Instant.parse("2026-10-24T00:00:00Z");

    private InMemoryRelationAssertionStore assertions;
    private InMemoryDocumentValidityStore documents;
    private InMemoryRelationProjectionStore projections;
    private InMemoryRelationProjectionOutbox outbox;
    private TemporalQueryEngine engine;

    @BeforeEach
    void setUp() {
        assertions = new InMemoryRelationAssertionStore();
        documents = new InMemoryDocumentValidityStore();
        projections = new InMemoryRelationProjectionStore();
        outbox = new InMemoryRelationProjectionOutbox();
        engine = new TemporalQueryEngine(assertions, documents);
        seedDocuments();
        seedAssertions();
        projections.save(new EdgeProjector(WS, assertions, projections, outbox)
            .rebuild(homeEdgeId(WS), NOW)
            .orElseThrow());
        projections.save(new EdgeProjector(ISOLATED_WS, assertions, projections, outbox)
            .rebuild(homeEdgeId(ISOLATED_WS), NOW)
            .orElseThrow());
    }

    @Test
    void annualPolicyWindowsFollowTheDocumentLifecycle() {
        assertThat(yearDocuments(Instant.parse("2023-06-01T00:00:00Z")).documents())
            .extracting(DocumentValidityView::documentId)
            .containsExactly(DOC_2023);
        assertThat(yearDocuments(Instant.parse("2024-06-01T00:00:00Z")).documents())
            .extracting(DocumentValidityView::documentId)
            .containsExactly(DOC_2024);
        assertThat(yearDocuments(Instant.parse("2025-11-01T00:00:00Z")).documents())
            .extracting(DocumentValidityView::documentId)
            .containsExactly(DOC_2025);

        TemporalQueryResult policy2025 = execute(WS, TemporalQuerySpec.builder()
            .from(Y2025)
            .to(Y2026)
            .documentScope(DocumentScope.family(FAMILY))
            .build());
        DocumentValidityView view = policy2025.documents().get(0);
        assertThat(view.documentId()).isEqualTo(DOC_2025);
        assertThat(view.inForceInRange()).isTrue();
        assertThat(view.overlappingWindows()).containsExactly(
            new TimeInterval(Y2025, SUSPEND_2025, TimePrecision.DAY),
            new TimeInterval(RESUME_2025, Y2026, TimePrecision.DAY));

        assertThat(yearDocuments(NOW).documents())
            .extracting(DocumentValidityView::documentId)
            .containsExactly(DOC_2026, DOC_2026_CHANGZHOU, DOC_2026_SHANGHAI);
    }

    @Test
    void latestInForceHonoursSuspensionAndTiePreservation() {
        TemporalQueryResult suspended = latestAt(Instant.parse("2025-08-01T00:00:00Z"));
        assertThat(suspended.documents()).isEmpty();
        assertThat(suspended.echo().noInForceDocument()).isTrue();

        TemporalQueryResult resumed = latestAt(Instant.parse("2025-11-01T00:00:00Z"));
        assertThat(resumed.documents()).extracting(DocumentValidityView::documentId)
            .containsExactly(DOC_2025);
        assertThat(resumed.documents().get(0).effectiveFrom()).isEqualTo(RESUME_2025);
        assertThat(resumed.documents().get(0).inForceAtAsOf()).isTrue();
        assertThat(resumed.documents().get(0).status()).isEqualTo(DocumentStatus.REPEALED);

        assertThat(latestAt(Instant.parse("2026-02-01T00:00:00Z")).documents())
            .extracting(DocumentValidityView::documentId)
            .containsExactly(DOC_2026);

        TemporalQueryResult tied = latestAt(NOW);
        assertThat(tied.documents()).extracting(DocumentValidityView::documentId)
            .containsExactly(DOC_2026_CHANGZHOU, DOC_2026_SHANGHAI);
        assertThat(tied.echo().noInForceDocument()).isFalse();
        assertThat(tied.echo().relatedInForceDocumentIds()).containsExactly(DOC_2026);
    }

    @Test
    void asOfSelectsThePolicyVersionInForceThatYear() {
        assertThat(annualAmount(Instant.parse("2023-06-01T00:00:00Z"))).isEqualTo(600_000L);
        assertThat(annualAmount(Instant.parse("2024-06-01T00:00:00Z"))).isEqualTo(800_000L);
        assertThat(annualAmount(Instant.parse("2025-11-01T00:00:00Z"))).isEqualTo(1_000_000L);
        assertThat(annualAmount(Instant.parse("2026-02-01T00:00:00Z"))).isEqualTo(1_200_000L);

        TemporalFactView fact = factWithObject(
            point(WS, Instant.parse("2024-06-01T00:00:00Z")), REL_HOME, PURPOSE_HOME);
        assertThat(fact).isNotNull();
        assertThat(fact.ontologyVersion()).isEqualTo("hf-ontology-v2");
        assertThat(fact.edgeIds()).containsExactly(homeEdgeId(WS));
        assertThat(activeHits(fact)).hasSize(1);
        TemporalFactHit hit = activeHits(fact).get(0);
        assertThat(hit.assertionId()).isEqualTo("assert-hf-2024");
        assertThat(hit.edgeId()).isEqualTo(homeEdgeId(WS));
        assertThat(hit.validFrom()).isEqualTo(Y2024);
        assertThat(hit.validTo()).isEqualTo(Y2025);
        assertThat(hit.timeKind()).isEqualTo(TimeKind.STATE);
        assertThat(hit.timePrecision()).isEqualTo(TimePrecision.DAY);
        assertThat(hit.confidence()).isEqualTo(0.95d);
        assertThat(hit.sourceDocumentIds()).containsExactly(DOC_2024);
        assertThat(hit.documentScoped()).isTrue();
        assertThat(hit.documentValidity()).isNotNull();
        assertThat(hit.documentValidity().documentId()).isEqualTo(DOC_2024);
        assertThat(hit.documentValidity().inForceAtAsOf()).isTrue();
    }

    @Test
    void correctionsUseTransactionTimeWhileServingTheVersionValidAtAsOf() {
        assertThat(factWithObject(point(WS, Instant.parse("2024-09-01T00:00:00Z")), REL_RENT, PURPOSE_RENT))
            .isNull();

        TemporalQueryResult asKnownBeforeCorrection = execute(WS, TemporalQuerySpec.builder()
            .asOf(Instant.parse("2024-03-01T00:00:00Z"))
            .knownAsOf(Instant.parse("2025-12-31T00:00:00Z"))
            .build());
        TemporalFactView original = factWithObject(asKnownBeforeCorrection, REL_RENT, PURPOSE_RENT);
        assertThat(original).isNotNull();
        assertThat(activeHits(original)).hasSize(1);
        assertThat(activeHits(original).get(0).assertionId()).isEqualTo("assert-rent-2024");
        assertThat(amount(activeHits(original).get(0))).isEqualTo(12_000L);

        TemporalQueryResult corrected = point(WS, Instant.parse("2024-03-01T00:00:00Z"));
        TemporalFactView correctedFact = factWithObject(corrected, REL_RENT, PURPOSE_RENT);
        assertThat(correctedFact).isNotNull();
        TemporalFactHit correctedHit = activeHits(correctedFact).get(0);
        assertThat(correctedHit.assertionId()).isEqualTo("assert-rent-corrected");
        assertThat(amount(correctedHit)).isEqualTo(15_000L);
        assertThat(correctedHit.validTo()).isEqualTo(Instant.parse("2024-06-01T00:00:00Z"));

        TemporalQueryResult audit = execute(WS, TemporalQuerySpec.builder()
            .asOf(Instant.parse("2024-03-01T00:00:00Z"))
            .includeSuperseded(true)
            .build());
        assertThat(audit.facts()).flatExtracting(TemporalFactView::hits)
            .filteredOn(TemporalFactHit::auditOnly)
            .extracting(TemporalFactHit::assertionId)
            .contains("assert-rent-2024");
        TemporalFactHit supersededHit = audit.facts().stream()
            .flatMap(fact -> fact.hits().stream())
            .filter(hit -> "assert-rent-2024".equals(hit.assertionId()))
            .findFirst()
            .orElseThrow();
        assertThat(supersededHit.auditOnly()).isTrue();
        assertThat(supersededHit.supersededByAssertionIds()).containsExactly("assert-rent-corrected");
    }

    @Test
    void retractedAssertionsDisappearFromCurrentKnowledgeButStayHistoricallyVisible() {
        assertThat(factWithObject(point(WS, Instant.parse("2024-12-01T00:00:00Z")), REL_MED, PURPOSE_MED))
            .isNull();

        TemporalQueryResult asKnownBeforeRetraction = execute(WS, TemporalQuerySpec.builder()
            .asOf(Instant.parse("2024-12-01T00:00:00Z"))
            .knownAsOf(Instant.parse("2024-08-01T00:00:00Z"))
            .build());
        TemporalFactView medical = factWithObject(asKnownBeforeRetraction, REL_MED, PURPOSE_MED);
        assertThat(medical).isNotNull();
        TemporalFactHit hit = activeHits(medical).get(0);
        assertThat(hit.assertionId()).isEqualTo("assert-med-2024");
        assertThat(hit.auditOnly()).isFalse();
        assertThat(hit.status()).isEqualTo(AssertionStatus.RETRACTED);
    }

    @Test
    void suspensionGatesBothDocumentAndFactQueries() {
        TemporalQueryResult suspended = yearDocuments(Instant.parse("2025-08-01T00:00:00Z"));
        assertThat(suspended.documents()).isEmpty();
        assertThat(suspended.echo().noInForceDocument()).isTrue();
        assertThat(factWithObject(
            point(WS, Instant.parse("2025-08-01T00:00:00Z")), REL_HOME, PURPOSE_HOME))
            .isNull();

        TemporalQueryResult resumed = yearDocuments(Instant.parse("2025-11-01T00:00:00Z"));
        assertThat(resumed.documents()).extracting(DocumentValidityView::documentId)
            .containsExactly(DOC_2025);
        assertThat(annualAmount(Instant.parse("2025-11-01T00:00:00Z"))).isEqualTo(1_000_000L);
    }

    @Test
    void repealedDocumentsStayQueryableForAudit() {
        assertThat(yearDocuments(Instant.parse("2026-02-01T00:00:00Z")).documents())
            .extracting(DocumentValidityView::documentId)
            .containsExactly(DOC_2026);

        TemporalQueryResult repealed = execute(WS, TemporalQuerySpec.builder()
            .asOf(Instant.parse("2026-02-01T00:00:00Z"))
            .documentStatusFilter(DocumentStatusFilter.REPEALED)
            .documentScope(DocumentScope.family(FAMILY))
            .build());
        assertThat(repealed.documents()).extracting(DocumentValidityView::documentId)
            .containsExactly(DOC_2023, DOC_2024, DOC_2025);
        assertThat(repealed.documents()).extracting(DocumentValidityView::status)
            .containsOnly(DocumentStatus.REPEALED);
    }

    @Test
    void assertionOnlyFactsSurviveTheRepealOfTheirSourceDocument() {
        TemporalQueryResult result = point(WS, Instant.parse("2025-03-01T00:00:00Z"));
        TemporalFactView publishes = factWithObject(result, REL_PUBLISH, "policy:" + DOC_2024);
        assertThat(publishes).isNotNull();
        TemporalFactHit hit = activeHits(publishes).get(0);
        assertThat(hit.assertionId()).isEqualTo("assert-publishes-2024");
        assertThat(hit.validitySource()).isEqualTo(ValiditySource.ASSERTION_ONLY);
        assertThat(hit.documentScoped()).isFalse();
    }

    @Test
    void unknownTimePolicyFiltersAndCountsUnknownAssertions() {
        TemporalQueryResult excluded = execute(WS, TemporalQuerySpec.builder()
            .asOf(Instant.parse("2024-06-01T00:00:00Z"))
            .timeUnknownPolicy(TimeUnknownPolicy.EXCLUDE)
            .build());
        assertThat(factWithObject(excluded, REL_UNKNOWN, PURPOSE_OVERSEAS)).isNull();
        assertThat(excluded.echo().unknownExcluded()).isEqualTo(1);

        TemporalQueryResult required = execute(WS, TemporalQuerySpec.builder()
            .asOf(Instant.parse("2024-06-01T00:00:00Z"))
            .timeUnknownPolicy(TimeUnknownPolicy.REQUIRE)
            .build());
        assertThat(required.facts()).hasSize(1);
        TemporalFactView unknown = factWithObject(required, REL_UNKNOWN, PURPOSE_OVERSEAS);
        assertThat(unknown).isNotNull();
        assertThat(unknown.hits()).allMatch(TemporalFactHit::timeUnknown);
    }

    @Test
    void workspaceIsolationCoversDocumentsAssertionsAndProjections() {
        TemporalFactView mainFact = factWithObject(
            point(WS, Instant.parse("2023-06-01T00:00:00Z")), REL_HOME, PURPOSE_HOME);
        TemporalFactView isolatedFact = factWithObject(
            point(ISOLATED_WS, Instant.parse("2023-06-01T00:00:00Z")), REL_HOME, PURPOSE_HOME);
        assertThat(mainFact).isNotNull();
        assertThat(isolatedFact).isNotNull();

        TemporalFactHit mainHit = activeHits(mainFact).get(0);
        TemporalFactHit isolatedHit = activeHits(isolatedFact).get(0);
        assertThat(amount(mainHit)).isEqualTo(600_000L);
        assertThat(amount(isolatedHit)).isEqualTo(50_000L);
        assertThat(isolatedHit.edgeId()).isEqualTo(homeEdgeId(ISOLATED_WS));
        assertThat(isolatedHit.edgeId()).isNotEqualTo(mainHit.edgeId());

        assertThat(documents.find(WS, DOC_2023).orElseThrow().title())
            .isEqualTo("Changzhou housing fund withdrawal policy (2023)");
        assertThat(documents.find(ISOLATED_WS, DOC_2023).orElseThrow().title())
            .isEqualTo("isolated 2023 policy");

        assertThat(projections.find(WS, homeEdgeId(ISOLATED_WS))).isEmpty();
        assertThat(projections.find(ISOLATED_WS, homeEdgeId(ISOLATED_WS))).isPresent();
    }

    @Test
    void historicalTopologyRebuildsEdgesFromTransactionTime() {
        DefaultTemporalGraphView view = new DefaultTemporalGraphView(projections, assertions);
        assertThat(view.supportsHistoricalTopology()).isTrue();

        TemporalGraphView.NeighborPage current = view.neighbors(
            WS, EMPLOYEE, Direction.OUT, REL_HOME, TemporalQuerySpec.none(), 10, null);
        assertThat(current.edges()).hasSize(1);
        assertThat(current.edges().get(0).validityWindows())
            .containsExactly(new TimeInterval(Y2023, null, TimePrecision.DAY));
        assertThat(current.edges().get(0).assertionIds())
            .containsExactly("assert-hf-2023", "assert-hf-2024", "assert-hf-2025", "assert-hf-2026");
        assertThat(view.degree(WS, EMPLOYEE, Direction.OUT, TemporalQuerySpec.none())).isEqualTo(1);
        assertThat(view.expand(WS, List.of(EMPLOYEE), 1, TemporalQuerySpec.none(), 10).paths())
            .containsExactly(List.of(EMPLOYEE, PURPOSE_HOME));

        assertThat(view.edgeView(WS, homeEdgeId(WS), TemporalQuerySpec.builder()
            .asOf(Instant.parse("2021-06-01T00:00:00Z"))
            .build())).isEmpty();
        assertThat(view.edgeView(WS, homeEdgeId(WS), TemporalQuerySpec.none())).isPresent();

        TemporalQuerySpec historicalKnowledge = TemporalQuerySpec.builder()
            .knownAsOf(Instant.parse("2024-02-01T00:00:00Z"))
            .build();
        // knownAsOf only selects the transaction-visible versions; valid time still follows the
        // query time, at which the 2023/2024 policies have already expired.
        assertThat(view.neighbors(WS, EMPLOYEE, Direction.OUT, REL_HOME, historicalKnowledge, 10, null).edges())
            .isEmpty();

        TemporalQuerySpec historical = TemporalQuerySpec.builder()
            .knownAsOf(Instant.parse("2024-02-01T00:00:00Z"))
            .asOf(Instant.parse("2024-02-01T00:00:00Z"))
            .build();
        TemporalGraphView.NeighborPage past = view.neighbors(WS, EMPLOYEE, Direction.OUT, REL_HOME, historical, 10, null);
        assertThat(past.edges()).hasSize(1);
        assertThat(past.edges().get(0).validityWindows())
            .containsExactly(new TimeInterval(Y2024, Y2025, TimePrecision.DAY));
        assertThat(past.edges().get(0).assertionIds())
            .containsExactly("assert-hf-2024");
    }

    @Test
    void projectionRecoveryAppliesLeasesVersioningAndTombstones() {
        InMemoryRelationProjectionStore recoveryStore = new InMemoryRelationProjectionStore();
        AtomicReference<Instant> clock = new AtomicReference<>(NOW);
        InMemoryRelationProjectionOutbox recoveryOutbox = new InMemoryRelationProjectionOutbox(clock::get);
        EdgeProjector projector = new EdgeProjector(WS, assertions, recoveryStore, recoveryOutbox);
        String edgeId = homeEdgeId(WS);

        recoveryOutbox.enqueue(projectionEvent(edgeId, "event-1", 1, false));
        List<ProjectionEvent> claimed = recoveryOutbox.claim(WS, 10, "crashed-worker", NOW.plusSeconds(30));
        assertThat(claimed).hasSize(1);
        assertThat(claimed.get(0).leaseGeneration()).isEqualTo(1L);

        clock.set(NOW.plusSeconds(31));
        EdgeProjector.ProjectionRunResult recovered = projector.projectPending("worker-2", 10, clock.get());
        assertThat(recovered.processed()).isEqualTo(1);
        assertThat(recoveryStore.find(WS, edgeId).orElseThrow().projectionVersion()).isEqualTo(2L);

        recoveryOutbox.enqueue(projectionEvent(edgeId, "late-1", 1, false));
        assertThat(projector.projectPending("worker-2", 10, clock.get()).skipped()).isEqualTo(1);
        assertThat(recoveryStore.versions(WS)).containsEntry(edgeId, 2L);
        assertThat(recoveryStore.find(WS, edgeId)).isPresent();

        recoveryOutbox.enqueue(projectionEvent(edgeId, "delete-5", 5, true));
        assertThat(projector.projectPending("worker-2", 10, clock.get()).processed()).isEqualTo(1);
        assertThat(recoveryStore.find(WS, edgeId)).isEmpty();
        assertThat(recoveryStore.versions(WS)).containsEntry(edgeId, 6L);

        recoveryOutbox.enqueue(projectionEvent(edgeId, "late-2", 1, false));
        assertThat(projector.projectPending("worker-2", 10, clock.get()).skipped()).isEqualTo(1);
        assertThat(recoveryStore.find(WS, edgeId)).isEmpty();

        recoveryOutbox.enqueue(projectionEvent(edgeId, "revive-7", 7, false));
        assertThat(projector.projectPending("worker-2", 10, clock.get()).processed()).isEqualTo(1);
        assertThat(recoveryStore.find(WS, edgeId).orElseThrow().projectionVersion()).isEqualTo(8L);
    }

    private void seedDocuments() {
        metadata(WS, DOC_2023, "Changzhou housing fund withdrawal policy (2023)", "CZJJ-2023-1");
        append(WS, DOC_2023, "publish-" + DOC_2023, DocumentEventType.PUBLISH, Y2023,
            Instant.parse("2022-12-20T00:00:00Z"));
        append(WS, DOC_2023, "repeal-" + DOC_2023, DocumentEventType.REPEAL, Y2024,
            Instant.parse("2024-01-02T00:00:00Z"));

        metadata(WS, DOC_2024, "Changzhou housing fund withdrawal policy (2024)", "CZJJ-2024-1");
        append(WS, DOC_2024, "publish-" + DOC_2024, DocumentEventType.PUBLISH, Y2024,
            Instant.parse("2023-12-20T00:00:00Z"));
        append(WS, DOC_2024, "repeal-" + DOC_2024, DocumentEventType.REPEAL, Y2025,
            Instant.parse("2025-01-02T00:00:00Z"));

        metadata(WS, DOC_2025, "Changzhou housing fund withdrawal policy (2025)", "CZJJ-2025-1");
        append(WS, DOC_2025, "publish-" + DOC_2025, DocumentEventType.PUBLISH, Y2025,
            Instant.parse("2024-12-20T00:00:00Z"));
        append(WS, DOC_2025, "suspend-" + DOC_2025, DocumentEventType.SUSPEND, SUSPEND_2025,
            Instant.parse("2025-06-25T00:00:00Z"));
        append(WS, DOC_2025, "resume-" + DOC_2025, DocumentEventType.RESUME, RESUME_2025,
            Instant.parse("2025-09-25T00:00:00Z"));
        append(WS, DOC_2025, "repeal-" + DOC_2025, DocumentEventType.REPEAL, Y2026,
            Instant.parse("2026-01-02T00:00:00Z"));

        metadata(WS, DOC_2026, "Changzhou housing fund withdrawal policy (2026)", "CZJJ-2026-1");
        append(WS, DOC_2026, "publish-" + DOC_2026, DocumentEventType.PUBLISH, Y2026,
            Instant.parse("2025-12-20T00:00:00Z"));

        metadata(WS, DOC_2026_CHANGZHOU, "Changzhou local supplement (2026)", "CZJJ-2026-CZ");
        append(WS, DOC_2026_CHANGZHOU, "publish-" + DOC_2026_CHANGZHOU,
            DocumentEventType.PUBLISH, SUPPLEMENT_2026, Instant.parse("2026-05-20T00:00:00Z"));

        metadata(WS, DOC_2026_SHANGHAI, "Shanghai local supplement (2026)", "CZJJ-2026-SH");
        append(WS, DOC_2026_SHANGHAI, "publish-" + DOC_2026_SHANGHAI,
            DocumentEventType.PUBLISH, SUPPLEMENT_2026, Instant.parse("2026-05-22T00:00:00Z"));

        metadata(ISOLATED_WS, DOC_2023, "isolated 2023 policy", "ISOLATED-2023-1");
        append(ISOLATED_WS, DOC_2023, "publish-" + DOC_2023, DocumentEventType.PUBLISH, Y2023,
            Instant.parse("2022-12-20T00:00:00Z"));
    }

    private void seedAssertions() {
        assertions.append(policy("assert-hf-2023", DOC_2023, Y2023, Y2024,
            Instant.parse("2023-01-05T00:00:00Z"), 600_000L));
        assertions.append(policy("assert-hf-2024", DOC_2024, Y2024, Y2025,
            Instant.parse("2024-01-05T00:00:00Z"), 800_000L));
        assertions.append(policy("assert-hf-2025", DOC_2025, Y2025, Y2026,
            Instant.parse("2025-01-05T00:00:00Z"), 1_000_000L));
        assertions.append(policy("assert-hf-2026", DOC_2026, Y2026, null,
            Instant.parse("2026-01-05T00:00:00Z"), 1_200_000L));

        Instant rentRecordedAt = Instant.parse("2024-02-01T00:00:00Z");
        RelationAssertion rent = fact(
            WS, "assert-rent-2024", REL_RENT, EMPLOYEE, PURPOSE_RENT, Y2024, null, rentRecordedAt)
            .attributes(Map.of("amount", 12_000L))
            .sourceDocumentId(DOC_2024)
            .projectedEdgeId(edgeId(WS, REL_RENT, EMPLOYEE, PURPOSE_RENT))
            .projectionState(ProjectionState.PROJECTED)
            .build();
        assertions.append(rent);

        Instant correctionRecordedAt = Instant.parse("2026-03-01T00:00:00Z");
        RelationAssertion corrected = fact(
            WS, "assert-rent-corrected", REL_RENT, EMPLOYEE, PURPOSE_RENT, Y2024,
            Instant.parse("2024-06-01T00:00:00Z"), correctionRecordedAt)
            .attributes(Map.of("amount", 15_000L))
            .sourceDocumentId(DOC_2024)
            .supersedesAssertionIds(List.of("assert-rent-2024"))
            .projectedEdgeId(edgeId(WS, REL_RENT, EMPLOYEE, PURPOSE_RENT))
            .projectionState(ProjectionState.PROJECTED)
            .build();
        assertions.append(corrected);

        Instant medicalRecordedAt = Instant.parse("2024-03-01T00:00:00Z");
        assertions.append(attachDocument(
            fact(WS, "assert-med-2024", REL_MED, EMPLOYEE, PURPOSE_MED, Y2024, null, medicalRecordedAt)
                .attributes(Map.of("amount", 30_000L))
                .projectedEdgeId(edgeId(WS, REL_MED, EMPLOYEE, PURPOSE_MED))
                .projectionState(ProjectionState.PROJECTED),
            WS, DOC_2024, medicalRecordedAt)
            .build());
        assertions.markRetracted(WS, "assert-med-2024", Instant.parse("2024-09-01T00:00:00Z"),
            "extraction error");

        assertions.append(fact(WS, "assert-publishes-2024", REL_PUBLISH, EMPLOYEE,
            "policy:" + DOC_2024, Instant.parse("2023-12-20T00:00:00Z"),
            Instant.parse("2025-06-01T00:00:00Z"), Instant.parse("2024-01-02T00:00:00Z"))
            .sourceDocumentId(DOC_2024)
            .evidence(List.of(new AssertionEvidence(
                "chunk-assert-publishes-2024", DOC_2024,
                "The 2024 policy governs withdrawal purposes", 0, 12, 0.95d, "docs/hf-2024.txt")))
            .build());

        assertions.append(fact(WS, "assert-unknown-2024", REL_UNKNOWN, EMPLOYEE, PURPOSE_OVERSEAS,
            null, null, Instant.parse("2024-04-01T00:00:00Z"))
            .timeKind(TimeKind.UNKNOWN)
            .timeUnknown(true)
            .build());

        Instant isolatedRecordedAt = Instant.parse("2023-01-05T00:00:00Z");
        assertions.append(attachDocument(
            fact(ISOLATED_WS, "assert-hf-2023", REL_HOME, EMPLOYEE, PURPOSE_HOME, Y2023, Y2024,
                isolatedRecordedAt)
                .attributes(Map.of("amount", 50_000L))
                .ontologyVersion("hf-ontology-v2")
                .projectedEdgeId(homeEdgeId(ISOLATED_WS))
                .projectionState(ProjectionState.PROJECTED),
            ISOLATED_WS, DOC_2023, isolatedRecordedAt)
            .build());
    }

    private RelationAssertion policy(
        String assertionId,
        String documentId,
        Instant from,
        Instant to,
        Instant recordedAt,
        long amount
    ) {
        return attachDocument(
            fact(WS, assertionId, REL_HOME, EMPLOYEE, PURPOSE_HOME, from, to, recordedAt)
                .attributes(Map.of("amount", amount, "currency", "CNY"))
                .ontologyVersion("hf-ontology-v2")
                .projectedEdgeId(homeEdgeId(WS))
                .projectionState(ProjectionState.PROJECTED),
            WS, documentId, recordedAt)
            .build();
    }

    private RelationAssertion.Builder attachDocument(
        RelationAssertion.Builder builder,
        String workspace,
        String documentId,
        Instant recordedAt
    ) {
        DocumentValidity document = documents.findAsOf(workspace, documentId, recordedAt).orElseThrow();
        return builder
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .documentValiditySnapshot(DocumentValiditySnapshot.of(document, recordedAt))
            .documentLifecycleEventId("publish-" + documentId)
            .sourceDocumentId(documentId);
    }

    private static RelationAssertion.Builder fact(
        String workspace,
        String assertionId,
        String relationType,
        String subject,
        String object,
        Instant from,
        Instant to,
        Instant recordedAt
    ) {
        List<AssertionParticipant> participants = List.of(
            new AssertionParticipant(AssertionParticipant.SUBJECT, subject, 0, "Entity"),
            new AssertionParticipant(AssertionParticipant.OBJECT, object, 0, "Entity"));
        RelationAssertion.Builder builder = RelationAssertion.builder()
            .assertionId(assertionId)
            .factId(FactIdentity.factId(workspace, relationType, Directionality.DIRECTED, participants))
            .idempotencyKey("idem-" + workspace + "-" + assertionId)
            .workspaceId(workspace)
            .relationType(relationType)
            .directionality(Directionality.DIRECTED)
            .participants(participants)
            .timeKind(TimeKind.STATE)
            .timePrecision(TimePrecision.DAY)
            .recordedAt(recordedAt)
            .confidence(0.95d)
            .evidence(List.of(new AssertionEvidence(
                "chunk-" + assertionId, null, "quote", 0, 5, 0.95d, "docs/hf-corpus.txt")));
        if (from != null) {
            builder.validFrom(from);
        }
        if (to != null) {
            builder.validTo(to);
        }
        return builder;
    }

    private void metadata(String workspace, String documentId, String title, String number) {
        documents.upsert(new DocumentValidity(
            workspace, documentId, FAMILY, TOPIC, DocumentType.POLICY, title,
            "Changzhou Housing Fund Center", "Changzhou", number, null, Y2023,
            List.of(), TimePrecision.DAY, "Asia/Shanghai", false, DocumentStatus.DRAFT,
            0L, null, null, List.of(), "chunk-" + documentId));
    }

    private void append(
        String workspace,
        String documentId,
        String eventId,
        DocumentEventType type,
        Instant effectiveAt,
        Instant recordedAt
    ) {
        documents.appendEvent(new DocumentLifecycleEvent(
            eventId, workspace, documentId, 1L, "key-" + eventId, type, effectiveAt, null,
            recordedAt, TimePrecision.DAY, documentId, null, false, null, List.of(), false,
            null, "e2e-corpus"));
    }

    private static String homeEdgeId(String workspace) {
        return edgeId(workspace, REL_HOME, EMPLOYEE, PURPOSE_HOME);
    }

    private static String edgeId(String workspace, String relation, String subject, String object) {
        return FactIdentity.edgeId(workspace, relation, Directionality.DIRECTED, subject, object);
    }

    private TemporalQueryResult execute(String workspace, TemporalQuerySpec spec) {
        return engine.execute(workspace, spec, NOW, Map.of(), Function.identity());
    }

    private TemporalQueryResult point(String workspace, Instant asOf) {
        return execute(workspace, TemporalQuerySpec.builder().asOf(asOf).build());
    }

    private TemporalQueryResult yearDocuments(Instant asOf) {
        return execute(WS, TemporalQuerySpec.builder()
            .asOf(asOf)
            .documentStatusFilter(DocumentStatusFilter.IN_FORCE)
            .documentScope(DocumentScope.family(FAMILY))
            .build());
    }

    private TemporalQueryResult latestAt(Instant asOf) {
        return execute(WS, TemporalQuerySpec.builder()
            .asOf(asOf)
            .documentSelection(DocumentSelection.LATEST_IN_FORCE)
            .documentScope(DocumentScope.family(FAMILY))
            .build());
    }

    private long annualAmount(Instant asOf) {
        TemporalFactView fact = factWithObject(point(WS, asOf), REL_HOME, PURPOSE_HOME);
        assertThat(fact).isNotNull();
        assertThat(activeHits(fact)).hasSize(1);
        return amount(activeHits(fact).get(0));
    }

    private static TemporalFactView factWithObject(
        TemporalQueryResult result,
        String relationType,
        String objectId
    ) {
        for (TemporalFactView fact : result.facts()) {
            if (!relationType.equals(fact.relationType())) {
                continue;
            }
            for (TemporalFactHit hit : fact.hits()) {
                boolean matches = hit.participants().stream()
                    .anyMatch(participant -> objectId.equals(participant.entityId()));
                if (matches) {
                    return fact;
                }
            }
        }
        return null;
    }

    private static List<TemporalFactHit> activeHits(TemporalFactView fact) {
        return fact.hits().stream().filter(hit -> !hit.auditOnly()).toList();
    }

    private static long amount(TemporalFactHit hit) {
        return ((Number) hit.attributes().get("amount")).longValue();
    }

    private static ProjectionEvent projectionEvent(
        String edgeId,
        String eventId,
        long payloadVersion,
        boolean tombstone
    ) {
        return new ProjectionEvent(
            WS, eventId, edgeId, "assertion-" + eventId, "fact-" + eventId,
            tombstone ? ProjectionEvent.DELETE : ProjectionEvent.UPSERT, "key-" + eventId,
            payloadVersion, payloadVersion, 0, null, 0L, 0L, null, tombstone);
    }
}
