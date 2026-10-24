package io.github.lightrag.temporal.query;

import io.github.lightrag.temporal.AssertionCursor;
import io.github.lightrag.temporal.AssertionEvidence;
import io.github.lightrag.temporal.AssertionPage;
import io.github.lightrag.temporal.AssertionParticipant;
import io.github.lightrag.temporal.AssertionQuery;
import io.github.lightrag.temporal.AssertionStatus;
import io.github.lightrag.temporal.Direction;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.DocumentEventType;
import io.github.lightrag.temporal.DocumentLifecycleEvent;
import io.github.lightrag.temporal.DocumentProvisionValidity;
import io.github.lightrag.temporal.DocumentScope;
import io.github.lightrag.temporal.DocumentSelection;
import io.github.lightrag.temporal.DocumentStatus;
import io.github.lightrag.temporal.DocumentStatusFilter;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.DocumentValidity;
import io.github.lightrag.temporal.DocumentValiditySnapshot;
import io.github.lightrag.temporal.DocumentValidityStore;
import io.github.lightrag.temporal.EventCorrection;
import io.github.lightrag.temporal.FactBinding;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.RecallGuarantee;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationAssertionStore;
import io.github.lightrag.temporal.TemporalQuerySpec;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.TimeUnknownPolicy;
import io.github.lightrag.temporal.ValiditySource;
import io.github.lightrag.temporal.assertion.InMemoryRelationAssertionStore;
import io.github.lightrag.temporal.document.InMemoryDocumentValidityStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TemporalQueryEngineTest {

    private static final String WS = "ws-1";
    private static final Instant NOW = Instant.parse("2026-10-24T00:00:00Z");
    private static final Instant Y2023 = Instant.parse("2023-01-01T00:00:00Z");
    private static final Instant Y2024 = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant Y2025 = Instant.parse("2025-01-01T00:00:00Z");
    private static final Instant Y2026 = Instant.parse("2026-01-01T00:00:00Z");

    private InMemoryRelationAssertionStore assertions;
    private FakeDocumentStore documents;
    private TemporalQueryEngine engine;

    @BeforeEach
    void setUp() {
        assertions = new InMemoryRelationAssertionStore();
        documents = new FakeDocumentStore();
        engine = new TemporalQueryEngine(assertions, documents);
    }

    @Test
    void asOfSelectsTheVersionValidAtThatInstant() {
        assertions.append(assertion("a1", WS, Y2023, Y2025, Y2023, ValiditySource.ASSERTION_ONLY, null));
        assertions.append(assertion("a2", WS, Y2025, null, Y2025, ValiditySource.ASSERTION_ONLY, null));

        TemporalQueryResult in2024 = run(TemporalQuerySpec.builder().asOf(Y2024).build());
        assertThat(activeAssertionIds(in2024)).containsExactly("a1");

        TemporalQueryResult in2026 = run(TemporalQuerySpec.builder().asOf(Y2026).build());
        assertThat(activeAssertionIds(in2026)).containsExactly("a2");
    }

    @Test
    void knownAsOfNeverExposesTheCorrectedOldVersion() {
        assertions.append(assertion("a1", WS, Y2023, Y2025, Y2023, ValiditySource.ASSERTION_ONLY, null));
        assertions.append(assertion("a2", WS, Y2025, null, Instant.parse("2024-06-01T00:00:00Z"),
            ValiditySource.ASSERTION_ONLY, null));
        assertions.linkSupersede(WS, "op-1", "a1", "a2", Instant.parse("2024-06-01T00:00:00Z"), "correction");

        TemporalQueryResult current = run(TemporalQuerySpec.builder().asOf(Y2024).build());
        assertThat(activeAssertionIds(current)).doesNotContain("a1");

        TemporalQueryResult asKnownIn2024 = run(TemporalQuerySpec.builder()
            .asOf(Y2024)
            .knownAsOf(Instant.parse("2024-01-01T00:00:00Z"))
            .build());
        assertThat(activeAssertionIds(asKnownIn2024)).containsExactly("a1");

        TemporalQueryResult audit = run(TemporalQuerySpec.builder()
            .asOf(Y2024)
            .includeSuperseded(true)
            .build());
        assertThat(audit.facts()).flatExtracting(TemporalFactView::hits)
            .filteredOn(TemporalFactHit::auditOnly)
            .extracting(TemporalFactHit::assertionId)
            .contains("a1");
        assertThat(audit.facts()).flatExtracting(TemporalFactView::hits)
            .filteredOn(hit -> !hit.auditOnly())
            .extracting(TemporalFactHit::assertionId)
            .doesNotContain("a1");
    }

    @Test
    void rangeQueryUsesWindowIntersection() {
        assertions.append(assertion("a1", WS, Y2023, Y2024, Y2023, ValiditySource.ASSERTION_ONLY, null));
        assertions.append(assertion("a2", WS, Y2024, Y2025, Y2024, ValiditySource.ASSERTION_ONLY, null));

        TemporalQueryResult result = run(TemporalQuerySpec.builder()
            .from(Instant.parse("2024-06-01T00:00:00Z"))
            .to(Instant.parse("2024-07-01T00:00:00Z"))
            .build());

        assertThat(activeAssertionIds(result)).containsExactly("a2");
        assertThat(result.echo().truncated()).isFalse();
    }

    @Test
    void unknownTimePolicyIsHonoured() {
        assertions.append(assertion("known", WS, Y2023, null, Y2023, ValiditySource.ASSERTION_ONLY, null));
        assertions.append(unknownAssertion("unknown", WS));
        assertions.append(timelessAssertion("timeless", WS));

        TemporalQueryResult exclude = run(TemporalQuerySpec.builder()
            .asOf(Y2024)
            .timeUnknownPolicy(TimeUnknownPolicy.EXCLUDE)
            .build());
        assertThat(activeAssertionIds(exclude)).containsExactlyInAnyOrder("known", "timeless");
        assertThat(exclude.echo().unknownExcluded()).isEqualTo(1);

        TemporalQueryResult require = run(TemporalQuerySpec.builder()
            .asOf(Y2024)
            .timeUnknownPolicy(TimeUnknownPolicy.REQUIRE)
            .build());
        assertThat(activeAssertionIds(require)).containsExactly("unknown");
    }

    @Test
    void requireUnknownTimePolicyStillAppliesTheDocumentStatusFilter() {
        documents.upsert(document("doc-1", "family-1", null, Y2023, Y2024, false));
        DocumentValidity validity = documents.find(WS, "doc-1").orElseThrow();
        assertions.append(base("unknown-doc", WS, participants(WS, WS), Y2023, ValiditySource.DOCUMENT_ONLY)
            .timeUnknown(true)
            .documentValiditySnapshot(DocumentValiditySnapshot.of(validity, Y2023))
            .sourceDocumentId("doc-1")
            .build());

        TemporalQueryResult outOfForce = run(TemporalQuerySpec.builder()
            .asOf(Y2026)
            .timeUnknownPolicy(TimeUnknownPolicy.REQUIRE)
            .build());
        assertThat(outOfForce.facts()).isEmpty();

        TemporalQueryResult inForce = run(TemporalQuerySpec.builder()
            .asOf(Y2023)
            .timeUnknownPolicy(TimeUnknownPolicy.REQUIRE)
            .build());
        assertThat(activeAssertionIds(inForce)).containsExactly("unknown-doc");
    }

    @Test
    void documentStatusFilterKeepsAssertionOnlyFacts() {
        documents.upsert(document("doc-1", "family-1", null, Y2023, Y2025, false));
        assertions.append(assertion("doc-fact", WS, Y2023, Y2025, Y2023, ValiditySource.DOCUMENT_ONLY, "doc-1"));
        assertions.append(assertion("plain-fact", WS, Y2023, null, Y2023, ValiditySource.ASSERTION_ONLY, null));

        TemporalQueryResult asOf2024 = run(TemporalQuerySpec.builder().asOf(Y2024).build());
        assertThat(activeAssertionIds(asOf2024)).contains("doc-fact", "plain-fact");

        TemporalQueryResult asOf2026 = run(TemporalQuerySpec.builder().asOf(Y2026).build());
        assertThat(activeAssertionIds(asOf2026)).containsExactly("plain-fact");
    }

    @Test
    void annualQueryReturnsTheDocumentThatWasInForceThatYear() {
        documents.upsert(document("doc-2023", "family-1", "公积金提取", Y2023, Y2025, false));
        documents.upsert(document("doc-2025", "family-1", "公积金提取", Y2025, null, false));

        TemporalQueryResult year2024 = run(TemporalQuerySpec.builder()
            .from(Y2024)
            .to(Y2025)
            .documentStatusFilter(DocumentStatusFilter.IN_FORCE)
            .documentScope(DocumentScope.topic("公积金提取"))
            .build());
        assertThat(year2024.documents()).extracting(DocumentValidityView::documentId)
            .containsExactly("doc-2023");

        TemporalQueryResult year2025 = run(TemporalQuerySpec.builder()
            .from(Y2025)
            .to(Y2026)
            .documentStatusFilter(DocumentStatusFilter.IN_FORCE)
            .documentScope(DocumentScope.topic("公积金提取"))
            .build());
        assertThat(year2025.documents()).extracting(DocumentValidityView::documentId)
            .containsExactly("doc-2025");
    }

    @Test
    void latestInForceChoosesTheNewestWindowStartPerScopeGroup() {
        documents.upsert(document("old", "family-1", "公积金提取", Y2023, Y2025, false));
        documents.upsert(document("new", "family-1", "公积金提取", Y2025, null, false));
        documents.upsert(document("other", "family-2", "公积金贷款", Y2024, null, false));

        TemporalQueryResult result = run(TemporalQuerySpec.builder()
            .asOf(NOW)
            .documentScope(DocumentScope.topic("公积金提取"))
            .documentStatusFilter(DocumentStatusFilter.IN_FORCE)
            .documentSelection(io.github.lightrag.temporal.DocumentSelection.LATEST_IN_FORCE)
            .build());

        assertThat(result.documents()).extracting(DocumentValidityView::documentId).containsExactly("new");
        assertThat(result.echo().noInForceDocument()).isFalse();
        assertThat(result.echo().relatedInForceDocumentIds()).isEmpty();
    }

    @Test
    void latestInForceWithoutScopeIsRejected() {
        assertThatThrownBy(() -> TemporalQuerySpec.builder()
            .asOf(NOW)
            .documentStatusFilter(DocumentStatusFilter.IN_FORCE)
            .documentSelection(io.github.lightrag.temporal.DocumentSelection.LATEST_IN_FORCE)
            .build())
            .isInstanceOf(TemporalValidationException.class)
            .hasMessageContaining("documentScope");
    }

    @Test
    void asOfAndRangeAreMutuallyExclusive() {
        assertThatThrownBy(() -> TemporalQuerySpec.builder()
            .asOf(NOW)
            .from(Y2023)
            .to(Y2024)
            .build())
            .isInstanceOf(TemporalValidationException.class)
            .hasMessageContaining("mutually exclusive");
    }

    @Test
    void truncatedTopKNeverRelaxesTheTimeFilter() {
        assertions.append(assertionWithObject("old", WS, "old", Y2023, Y2024, Y2023));
        assertions.append(assertionWithObject("new-1", WS, "new-1", Y2024, null, Y2024));
        assertions.append(assertionWithObject("new-2", WS, "new-2", Y2024, null, Y2024));

        TemporalQueryResult result = run(TemporalQuerySpec.builder()
            .asOf(Y2024)
            .factTopK(1)
            .build());

        assertThat(result.facts()).hasSize(1);
        assertThat(activeAssertionIds(result)).doesNotContain("old");
        assertThat(result.echo().truncated()).isTrue();
        assertThat(result.echo().truncationReasons()).contains("TOP_K");
    }

    @Test
    void documentTopKTruncationBreaksTheCompletenessClaim() {
        documents.upsert(document("doc-1", "family-1", "公积金提取", Y2023, null, false));
        documents.upsert(document("doc-2", "family-1", "公积金提取", Y2024, null, false));

        TemporalQueryResult result = run(TemporalQuerySpec.builder()
            .asOf(NOW)
            .documentScope(DocumentScope.topic("公积金提取"))
            .documentTopK(1)
            .build());

        assertThat(result.documents()).hasSize(1);
        assertThat(result.echo().truncated()).isTrue();
        assertThat(result.echo().truncationReasons()).contains("TOP_K");
        assertThat(result.echo().documentCandidatesComplete()).isFalse();
        assertThat(result.echo().recallGuarantee()).isEqualTo(RecallGuarantee.NONE);
    }

    @Test
    void auditHitsKeepReverseSupersedeLinksOutsideTheSuccessorWindow() {
        assertions.append(assertion("a1", WS, Y2023, Y2025, Y2023, ValiditySource.ASSERTION_ONLY, null));
        RelationAssertion successor = assertion(
            "a2", WS, Y2024, Y2025, Instant.parse("2024-06-01T00:00:00Z"), ValiditySource.ASSERTION_ONLY, null
        );
        assertions.append(successor.toBuilder().supersedesAssertionIds(List.of("a1")).build());

        TemporalQueryResult audit = run(TemporalQuerySpec.builder()
            .asOf(Y2023)
            .includeSuperseded(true)
            .build());

        TemporalFactHit predecessor = audit.facts().stream()
            .flatMap(fact -> fact.hits().stream())
            .filter(hit -> "a1".equals(hit.assertionId()))
            .findFirst()
            .orElseThrow();
        assertThat(predecessor.auditOnly()).isTrue();
        assertThat(predecessor.supersededByAssertionIds()).containsExactly("a2");
    }

    @Test
    void workspacesAreIsolated() {
        assertions.append(assertion("a1", WS, Y2023, null, Y2023, ValiditySource.ASSERTION_ONLY, null));
        assertions.append(assertion("a1", "ws-2", Y2023, null, Y2023, ValiditySource.ASSERTION_ONLY, null));

        TemporalQueryResult result = run(TemporalQuerySpec.builder().asOf(Y2024).build());
        assertThat(result.facts()).hasSize(1);
    }

    @Test
    void scopeUnknownCountFollowsTheUnifiedFormula() {
        // Case (1): unknown start, SUSPEND 2024 / RESUME 2025, querying 2023 must count 1.
        documents.upsert(unknownDocument("unknown-1", Y2025));
        documents.appendEvent(event("s-1", "unknown-1", DocumentEventType.SUSPEND, Y2024, 1, Y2024));
        documents.appendEvent(event("r-1", "unknown-1", DocumentEventType.RESUME, Y2025, 2, Y2025));
        assertThat(scopeUnknownFrom(Y2023, Y2024)).isEqualTo(1);
        // Case (4): querying 2021, before the known pause, must also count 1.
        assertThat(scopeUnknownFrom(Instant.parse("2021-01-01T00:00:00Z"), Instant.parse("2022-01-01T00:00:00Z")))
            .isEqualTo(1);

        // Case (2)/(3): determinate pause from 2022 to an open resume must not be counted for 2023.
        documents = new FakeDocumentStore();
        engine = new TemporalQueryEngine(assertions, documents);
        documents.upsert(unknownDocument("unknown-2", Y2025));
        documents.appendEvent(event("s-2", "unknown-2", DocumentEventType.SUSPEND,
            Instant.parse("2022-01-01T00:00:00Z"), 1, Instant.parse("2022-01-01T00:00:00Z")));
        documents.appendEvent(event("r-2", "unknown-2", DocumentEventType.RESUME, Y2025, 2, Y2025));
        assertThat(scopeUnknownFrom(Y2023, Y2024)).isZero();
        assertThat(scopeUnknownFrom(Instant.parse("2021-01-01T00:00:00Z"), Instant.parse("2022-01-01T00:00:00Z")))
            .isEqualTo(1);

        // Case (5): a range starting after T0 that intersects the known resume window must count 0.
        assertThat(scopeUnknownFrom(Instant.parse("2025-06-01T00:00:00Z"), Y2026)).isZero();
    }

    @Test
    void documentExtensionBeyondTheCapturedAssertionWindowIsHonoured() {
        documents.upsert(document("doc-1", "family-1", null, Y2023, Y2025, false));
        assertions.append(assertion("a1", WS, Y2023, Y2025, Y2023, ValiditySource.DOCUMENT_ONLY, "doc-1"));
        documents.upsert(document("doc-1", "family-1", null, Y2023,
            Instant.parse("2029-01-01T00:00:00Z"), false));

        TemporalQueryResult extended = run(TemporalQuerySpec.builder().asOf(Y2026).build());
        assertThat(activeAssertionIds(extended)).containsExactly("a1");

        TemporalQueryResult afterExtension = run(TemporalQuerySpec.builder()
            .asOf(Instant.parse("2029-06-01T00:00:00Z"))
            .build());
        assertThat(activeAssertionIds(afterExtension)).isEmpty();
    }

    @Test
    void provisionEndingsFilterFactsWithoutEndingTheDocument() {
        InMemoryDocumentValidityStore store = new InMemoryDocumentValidityStore();
        TemporalQueryEngine real = new TemporalQueryEngine(assertions, store);
        store.upsert(document("doc-1", "family-1", "公积金提取",
            Instant.parse("2020-01-01T00:00:00Z"), null, false));
        store.appendEvent(lifecycle("p", "doc-1", DocumentEventType.PUBLISH, "2020-01-01", null, "2020-01-01", null));
        store.appendEvent(lifecycle("pr", "doc-1", DocumentEventType.REPEAL, "2022-01-01", null, "2022-01-02", "p1"));
        assertions.append(documentOnly("a1", "doc-1", "p1"));

        TemporalQueryResult before = real.execute(WS, TemporalQuerySpec.builder()
            .asOf(Instant.parse("2021-06-01T00:00:00Z"))
            .build(), NOW, Map.of(), Function.identity());
        assertThat(activeAssertionIds(before)).containsExactly("a1");

        TemporalQueryResult after = real.execute(WS, TemporalQuerySpec.builder()
            .asOf(Instant.parse("2023-06-01T00:00:00Z"))
            .build(), NOW, Map.of(), Function.identity());
        assertThat(activeAssertionIds(after)).isEmpty();
        assertThat(after.documents()).extracting(DocumentValidityView::documentId).containsExactly("doc-1");
    }

    @Test
    void knownAsOfOnlyQueriesAgreeOnKnowledgeThenState() {
        InMemoryDocumentValidityStore store = new InMemoryDocumentValidityStore();
        TemporalQueryEngine real = new TemporalQueryEngine(assertions, store);
        store.upsert(document("doc-1", "family-1", null, Instant.parse("2020-01-01T00:00:00Z"), null, false));
        store.appendEvent(lifecycle("p", "doc-1", DocumentEventType.PUBLISH, "2020-01-01", null, "2019-12-01", null));
        store.appendEvent(lifecycle("r", "doc-1", DocumentEventType.REPEAL, "2021-01-01", null, "2021-01-02", null));
        assertions.append(documentOnly("a1", "doc-1", null));

        TemporalQueryResult beforeKnowledge = real.execute(WS, TemporalQuerySpec.builder()
            .knownAsOf(Instant.parse("2020-06-01T00:00:00Z"))
            .build(), NOW, Map.of(), Function.identity());
        assertThat(activeAssertionIds(beforeKnowledge)).containsExactly("a1");

        TemporalQueryResult afterKnowledge = real.execute(WS, TemporalQuerySpec.builder()
            .knownAsOf(Instant.parse("2021-06-01T00:00:00Z"))
            .build(), NOW, Map.of(), Function.identity());
        assertThat(activeAssertionIds(afterKnowledge)).isEmpty();
    }

    @Test
    void documentLifecycleEventsDriveRepealStatusAndHalfOpenBoundaries() {
        InMemoryDocumentValidityStore store = new InMemoryDocumentValidityStore();
        TemporalQueryEngine real = new TemporalQueryEngine(assertions, store);
        store.upsert(document("doc-provision", "family-1", "公积金提取",
            Instant.parse("2020-01-01T00:00:00Z"), null, false));
        store.appendEvent(lifecycle("p", "doc-provision", DocumentEventType.PUBLISH,
            "2020-01-01", null, "2020-01-01", null));
        store.appendEvent(lifecycle("pr", "doc-provision", DocumentEventType.REPEAL,
            "2021-01-01", null, "2021-01-01", "p1"));

        TemporalQueryResult provisionRepeal = real.execute(WS, TemporalQuerySpec.builder()
            .asOf(Instant.parse("2022-01-01T00:00:00Z"))
            .documentStatusFilter(DocumentStatusFilter.REPEALED)
            .build(), NOW, Map.of(), Function.identity());
        assertThat(provisionRepeal.documents()).isEmpty();
        TemporalQueryResult stillInForce = real.execute(WS, TemporalQuerySpec.builder()
            .asOf(Instant.parse("2022-01-01T00:00:00Z"))
            .build(), NOW, Map.of(), Function.identity());
        assertThat(stillInForce.documents()).extracting(DocumentValidityView::documentId)
            .containsExactly("doc-provision");

        store.upsert(document("doc-corrected", "family-1", "公积金提取",
            Instant.parse("2020-01-01T00:00:00Z"), null, false));
        store.appendEvent(lifecycle("p2", "doc-corrected", DocumentEventType.PUBLISH,
            "2020-01-01", null, "2020-01-01", null));
        store.appendEvent(lifecycle("r2", "doc-corrected", DocumentEventType.REPEAL,
            "2022-01-01", null, "2022-01-01", null));
        store.appendEvent(correctedRepeal("c2", "doc-corrected", "r2", "2025-01-01", "2023-01-01"));

        TemporalQueryResult lastMomentInForce = real.execute(WS, TemporalQuerySpec.builder()
            .knownAsOf(Instant.parse("2024-01-01T00:00:00Z"))
            .asOf(Instant.parse("2024-12-31T23:59:59Z"))
            .build(), NOW, Map.of(), Function.identity());
        assertThat(lastMomentInForce.documents()).extracting(DocumentValidityView::documentId)
            .contains("doc-corrected");

        TemporalQueryResult firstMomentRepealed = real.execute(WS, TemporalQuerySpec.builder()
            .knownAsOf(Instant.parse("2024-01-01T00:00:00Z"))
            .asOf(Instant.parse("2025-01-01T00:00:00Z"))
            .documentStatusFilter(DocumentStatusFilter.REPEALED)
            .build(), NOW, Map.of(), Function.identity());
        assertThat(firstMomentRepealed.documents()).extracting(DocumentValidityView::documentId)
            .contains("doc-corrected");

        TemporalQueryResult inForceAtBoundary = real.execute(WS, TemporalQuerySpec.builder()
            .knownAsOf(Instant.parse("2024-01-01T00:00:00Z"))
            .asOf(Instant.parse("2025-01-01T00:00:00Z"))
            .build(), NOW, Map.of(), Function.identity());
        assertThat(inForceAtBoundary.documents()).extracting(DocumentValidityView::documentId)
            .doesNotContain("doc-corrected");
    }

    @Test
    void overridingProvisionsExtendFactsAndDocumentResultsOutsideTheDocumentWindow() {
        InMemoryDocumentValidityStore store = new InMemoryDocumentValidityStore();
        TemporalQueryEngine real = new TemporalQueryEngine(assertions, store);
        store.upsert(document("doc-1", "family-1", "公积金提取",
            Instant.parse("2020-01-01T00:00:00Z"), Instant.parse("2021-01-01T00:00:00Z"), false));
        store.appendEvent(lifecycle("p", "doc-1", DocumentEventType.PUBLISH,
            "2020-01-01", "2021-01-01", "2020-01-01", null));
        store.appendEvent(overriding("a", "doc-1", DocumentEventType.AMEND,
            "2022-01-01", "2023-01-01", "2022-01-01", "art-1"));
        assertions.append(documentOnly("a1", "doc-1", "art-1"));

        Instant at = Instant.parse("2022-06-01T00:00:00Z");
        TemporalQueryResult point = real.execute(WS, TemporalQuerySpec.builder()
            .asOf(at)
            .build(), NOW, Map.of(), Function.identity());
        assertThat(activeAssertionIds(point)).containsExactly("a1");
        assertThat(point.documents()).extracting(DocumentValidityView::documentId).containsExactly("doc-1");

        TemporalQueryResult range = real.execute(WS, TemporalQuerySpec.builder()
            .from(Instant.parse("2022-06-01T00:00:00Z"))
            .to(Instant.parse("2022-07-01T00:00:00Z"))
            .build(), NOW, Map.of(), Function.identity());
        assertThat(activeAssertionIds(range)).containsExactly("a1");
        assertThat(range.documents()).extracting(DocumentValidityView::documentId).containsExactly("doc-1");

        TemporalQueryResult latest = real.execute(WS, TemporalQuerySpec.builder()
            .asOf(at)
            .documentScope(DocumentScope.topic("公积金提取"))
            .documentStatusFilter(DocumentStatusFilter.IN_FORCE)
            .documentSelection(io.github.lightrag.temporal.DocumentSelection.LATEST_IN_FORCE)
            .build(), NOW, Map.of(), Function.identity());
        assertThat(latest.documents()).extracting(DocumentValidityView::documentId).containsExactly("doc-1");
    }

    @Test
    void historicalDocumentMetadataDoesNotLeakLaterRepeals() {
        InMemoryDocumentValidityStore store = new InMemoryDocumentValidityStore();
        TemporalQueryEngine real = new TemporalQueryEngine(assertions, store);
        store.upsert(document("doc-1", "family-1", "公积金提取",
            Instant.parse("2020-01-01T00:00:00Z"), null, false));
        store.appendEvent(lifecycle("p", "doc-1", DocumentEventType.PUBLISH, "2020-01-01", null, "2020-01-01", null));
        store.appendEvent(lifecycle("r", "doc-1", DocumentEventType.REPEAL, "2021-01-01", null, "2021-06-01", null));

        TemporalQueryResult historical = real.execute(WS, TemporalQuerySpec.builder()
            .knownAsOf(Instant.parse("2020-06-01T00:00:00Z"))
            .asOf(Instant.parse("2020-06-01T00:00:00Z"))
            .documentScope(DocumentScope.topic("公积金提取"))
            .documentStatusFilter(DocumentStatusFilter.ANY)
            .build(), NOW, Map.of(), Function.identity());
        DocumentValidityView view = historical.documents().get(0);
        assertThat(view.status()).isNotEqualTo(DocumentStatus.REPEALED);
        assertThat(view.inForceAtAsOf()).isTrue();
        assertThat(view.effectiveTo()).isNull();

        TemporalQueryResult current = real.execute(WS, TemporalQuerySpec.builder()
            .asOf(Instant.parse("2021-06-01T00:00:00Z"))
            .documentScope(DocumentScope.topic("公积金提取"))
            .documentStatusFilter(DocumentStatusFilter.ANY)
            .build(), NOW, Map.of(), Function.identity());
        assertThat(current.documents().get(0).status()).isEqualTo(DocumentStatus.REPEALED);
    }

    @Test
    void nonDocumentAwareHistoricalViewsUseTheKnownAsOfDocumentState() {
        InMemoryDocumentValidityStore store = new InMemoryDocumentValidityStore();
        TemporalQueryEngine real = new TemporalQueryEngine(assertions, store);
        store.upsert(document("doc-1", "family-1", "公积金提取",
            Instant.parse("2020-01-01T00:00:00Z"), null, false));
        store.appendEvent(lifecycle("p", "doc-1", DocumentEventType.PUBLISH, "2020-01-01", null, "2020-01-01", null));
        store.appendEvent(lifecycle("r", "doc-1", DocumentEventType.REPEAL, "2021-01-01", null, "2021-06-01", null));
        assertions.append(documentOnly("a1", "doc-1", null).toBuilder()
            .documentValiditySnapshot(DocumentValiditySnapshot.of(
                store.find(WS, "doc-1").orElseThrow(), Instant.parse("2020-01-01T00:00:00Z")))
            .build());

        TemporalQueryResult historical = real.execute(WS, TemporalQuerySpec.builder()
            .knownAsOf(Instant.parse("2020-06-01T00:00:00Z"))
            .asOf(Instant.parse("2020-06-01T00:00:00Z"))
            .documentStatusFilter(DocumentStatusFilter.ANY)
            .build(), NOW, Map.of(), Function.identity());
        assertThat(historical.documents()).extracting(DocumentValidityView::documentId).containsExactly("doc-1");
        assertThat(historical.documents().get(0).status()).isNotEqualTo(DocumentStatus.REPEALED);

        TemporalQueryResult current = real.execute(WS, TemporalQuerySpec.builder()
            .asOf(Instant.parse("2021-06-01T00:00:00Z"))
            .documentStatusFilter(DocumentStatusFilter.ANY)
            .build(), NOW, Map.of(), Function.identity());
        assertThat(current.documents().get(0).status()).isEqualTo(DocumentStatus.REPEALED);
    }

    @Test
    void cappedDocumentScansBreakCompletenessClaims() {
        documents.upsert(document("doc-1", "family-1", "公积金提取", Y2023, null, false));
        documents.complete = false;

        TemporalQueryResult result = run(TemporalQuerySpec.builder()
            .asOf(Y2024)
            .documentScope(DocumentScope.topic("公积金提取"))
            .documentStatusFilter(DocumentStatusFilter.ANY)
            .build());

        assertThat(result.echo().truncated()).isTrue();
        assertThat(result.echo().truncationReasons()).contains("DOCUMENT_SCAN_LIMIT");
        assertThat(result.echo().documentCandidatesComplete()).isFalse();
        assertThat(result.echo().recallGuarantee()).isEqualTo(RecallGuarantee.NONE);
    }

    @Test
    void assertionScanLimitIsReportedAndBreaksCompleteness() {
        assertions.append(assertion("a1", WS, Y2023, null, Y2023, ValiditySource.ASSERTION_ONLY, null));
        TemporalQueryEngine endless = new TemporalQueryEngine(
            new EndlessAssertionStore(assertions, assertions.find(WS, "a1").orElseThrow()), documents);

        TemporalQueryResult result = endless.execute(WS, TemporalQuerySpec.builder()
            .asOf(Y2024)
            .timeKinds(Set.of(TimeKind.PLAN))
            .build(), NOW, Map.of(), Function.identity());

        assertThat(result.echo().truncated()).isTrue();
        assertThat(result.echo().truncationReasons()).contains("ASSERTION_SCAN_LIMIT");
        assertThat(result.echo().documentCandidatesComplete()).isFalse();
        assertThat(result.echo().recallGuarantee()).isEqualTo(RecallGuarantee.NONE);
    }

    @Test
    void unusableAssertionContinuationBreaksCompleteness() {
        assertions.append(assertion("a1", WS, Y2023, null, Y2023, ValiditySource.ASSERTION_ONLY, null));
        RelationAssertion item = assertions.find(WS, "a1").orElseThrow();

        for (ScanContinuation continuation : ScanContinuation.values()) {
            TemporalQueryEngine stuck = new TemporalQueryEngine(
                new EndlessAssertionStore(assertions, item, continuation), documents);

            TemporalQueryResult result = stuck.execute(WS, TemporalQuerySpec.builder()
                .asOf(Y2024)
                .timeKinds(Set.of(TimeKind.PLAN))
                .build(), NOW, Map.of(), Function.identity());

            assertThat(result.echo().truncated())
                .as("continuation %s must not be reported as exhausted", continuation)
                .isTrue();
            assertThat(result.echo().truncationReasons()).contains("ASSERTION_SCAN_LIMIT");
            assertThat(result.echo().recallGuarantee()).isEqualTo(RecallGuarantee.NONE);
        }
    }

    @Test
    void rangeRepealedKeepsFactsEffectiveEarlierInTheRange() {
        InMemoryDocumentValidityStore store = new InMemoryDocumentValidityStore();
        TemporalQueryEngine real = new TemporalQueryEngine(assertions, store);
        store.upsert(document("doc-1", "family-1", null,
            Instant.parse("2020-01-01T00:00:00Z"), null, false));
        store.appendEvent(lifecycle("p", "doc-1", DocumentEventType.PUBLISH,
            "2020-01-01", null, "2020-01-01", null));
        store.appendEvent(lifecycle("r", "doc-1", DocumentEventType.REPEAL,
            "2024-07-01", null, "2024-06-01", null));
        assertions.append(documentOnly("a1", "doc-1", null));

        TemporalQueryResult range = real.execute(WS, TemporalQuerySpec.builder()
            .from(Instant.parse("2024-01-01T00:00:00Z"))
            .to(Instant.parse("2025-01-01T00:00:00Z"))
            .documentStatusFilter(DocumentStatusFilter.REPEALED)
            .build(), NOW, Map.of(), Function.identity());
        assertThat(activeAssertionIds(range)).containsExactly("a1");
        assertThat(range.documents()).extracting(DocumentValidityView::documentId).containsExactly("doc-1");

        TemporalQueryResult beforeEnding = real.execute(WS, TemporalQuerySpec.builder()
            .asOf(Instant.parse("2024-06-01T00:00:00Z"))
            .documentStatusFilter(DocumentStatusFilter.REPEALED)
            .build(), NOW, Map.of(), Function.identity());
        assertThat(activeAssertionIds(beforeEnding)).isEmpty();
        assertThat(beforeEnding.documents()).isEmpty();
    }

    @Test
    void implicitCurrentRepealedRequiresAnEndingByTheRequestTime() {
        InMemoryDocumentValidityStore store = new InMemoryDocumentValidityStore();
        TemporalQueryEngine real = new TemporalQueryEngine(assertions, store);

        store.upsert(document("doc-past", "family-1", null,
            Instant.parse("2020-01-01T00:00:00Z"), null, false));
        store.appendEvent(lifecycle("p1", "doc-past", DocumentEventType.PUBLISH,
            "2020-01-01", null, "2020-01-01", null));
        store.appendEvent(lifecycle("r1", "doc-past", DocumentEventType.REPEAL,
            "2026-05-01", null, "2026-05-01", null));

        // Never repealed, only out of force today.
        store.upsert(document("doc-expired", "family-1", null,
            Instant.parse("2020-01-01T00:00:00Z"), Instant.parse("2025-01-01T00:00:00Z"), false));

        // Out of force today because its window ended, but the repeal is only effective later.
        store.upsert(document("doc-future-repeal", "family-1", null,
            Instant.parse("2020-01-01T00:00:00Z"), Instant.parse("2026-06-01T00:00:00Z"), false));
        store.appendEvent(lifecycle("p2", "doc-future-repeal", DocumentEventType.PUBLISH,
            "2020-01-01", "2026-06-01", "2020-01-01", null));
        store.appendEvent(lifecycle("r2", "doc-future-repeal", DocumentEventType.REPEAL,
            "2026-12-01", null, "2026-10-01", null));

        // Not yet effective.
        store.upsert(document("doc-future", "family-1", null,
            Instant.parse("2027-01-01T00:00:00Z"), Instant.parse("2028-01-01T00:00:00Z"), false));

        TemporalQueryResult result = real.execute(WS, TemporalQuerySpec.builder()
            .documentStatusFilter(DocumentStatusFilter.REPEALED)
            .build(), NOW, Map.of(), Function.identity());

        assertThat(result.documents()).extracting(DocumentValidityView::documentId)
            .containsExactly("doc-past");
    }

    @Test
    void lifecycleEventScansPagePastTheFirstBatch() {
        SyntheticEventStore store = new SyntheticEventStore(901, Instant.parse("2024-06-01T00:00:00Z"));
        store.upsert(document("doc-1", "family-1", null,
            Instant.parse("2020-01-01T00:00:00Z"), null, false));
        TemporalQueryEngine real = new TemporalQueryEngine(new InMemoryRelationAssertionStore(), store);

        TemporalQueryResult result = real.execute(WS, TemporalQuerySpec.builder()
            .from(Instant.parse("2024-01-01T00:00:00Z"))
            .to(Instant.parse("2025-01-01T00:00:00Z"))
            .documentStatusFilter(DocumentStatusFilter.REPEALED)
            .build(), NOW, Map.of(), Function.identity());

        assertThat(result.documents()).extracting(DocumentValidityView::documentId).containsExactly("doc-1");
        assertThat(result.echo().truncated()).isFalse();
    }

    @Test
    void lifecycleEventCapIsReportedInsteadOfSilentlyDroppingTheEnding() {
        SyntheticEventStore store = new SyntheticEventStore(10_001, Instant.parse("2024-06-01T00:00:00Z"));
        store.upsert(document("doc-1", "family-1", null,
            Instant.parse("2020-01-01T00:00:00Z"), null, false));
        TemporalQueryEngine real = new TemporalQueryEngine(new InMemoryRelationAssertionStore(), store);

        TemporalQueryResult result = real.execute(WS, TemporalQuerySpec.builder()
            .from(Instant.parse("2024-01-01T00:00:00Z"))
            .to(Instant.parse("2025-01-01T00:00:00Z"))
            .documentStatusFilter(DocumentStatusFilter.REPEALED)
            .build(), NOW, Map.of(), Function.identity());

        assertThat(result.documents()).isEmpty();
        assertThat(result.echo().truncated()).isTrue();
        assertThat(result.echo().truncationReasons()).contains("DOCUMENT_SCAN_LIMIT");
    }

    @Test
    void latestScopePageTruncationBreaksCompleteness() {
        documents.upsert(document("doc-1", "family-1", "公积金提取", Y2023, null, false));
        documents.inForceTruncated = true;

        TemporalQueryResult result = run(TemporalQuerySpec.builder()
            .asOf(Y2024)
            .documentScope(DocumentScope.topic("公积金提取"))
            .documentStatusFilter(DocumentStatusFilter.IN_FORCE)
            .documentSelection(DocumentSelection.LATEST_IN_FORCE)
            .build());

        assertThat(result.echo().truncated()).isTrue();
        assertThat(result.echo().truncationReasons()).contains("DOCUMENT_SCAN_LIMIT");
    }

    @Test
    void lifecycleOutputIncludesTheBaselineEventAtSequenceZero() {
        InMemoryDocumentValidityStore store = new InMemoryDocumentValidityStore();
        TemporalQueryEngine real = new TemporalQueryEngine(assertions, store);
        store.upsert(document("doc-1", "family-1", null,
            Instant.parse("2020-01-01T00:00:00Z"), null, false));
        store.appendEvent(lifecycle("p", "doc-1", DocumentEventType.PUBLISH,
            "2020-01-01", null, "2019-12-01", null));
        assertions.append(documentOnly("a1", "doc-1", null));

        TemporalQueryResult result = real.execute(WS, TemporalQuerySpec.builder()
            .asOf(Instant.parse("2021-06-01T00:00:00Z"))
            .includeDocumentLifecycle(true)
            .build(), NOW, Map.of(), Function.identity());

        assertThat(result.documents()).hasSize(1);
        assertThat(result.documents().get(0).lifecycleEvents())
            .extracting(DocumentLifecycleEventView::eventId)
            .containsExactly("p");
    }

    private long scopeUnknownFrom(Instant from, Instant to) {
        TemporalQueryResult result = run(TemporalQuerySpec.builder()
            .from(from)
            .to(to)
            .documentScope(DocumentScope.topic("公积金提取"))
            .documentStatusFilter(DocumentStatusFilter.IN_FORCE)
            .build());
        return result.echo().scopeUnknownValidityDocumentCount();
    }

    private TemporalQueryResult run(TemporalQuerySpec spec) {
        return engine.execute(WS, spec, NOW, Map.of(), Function.identity());
    }

    private static List<String> activeAssertionIds(TemporalQueryResult result) {
        return result.facts().stream()
            .flatMap(fact -> fact.hits().stream())
            .filter(hit -> !hit.auditOnly())
            .map(TemporalFactHit::assertionId)
            .toList();
    }

    private RelationAssertion assertionWithObject(
        String assertionId,
        String workspaceId,
        String objectSuffix,
        Instant from,
        Instant to,
        Instant recordedAt
    ) {
        List<AssertionParticipant> participants = participants(objectSuffix, workspaceId);
        return base(assertionId, workspaceId, participants, recordedAt, ValiditySource.ASSERTION_ONLY)
            .validFrom(from)
            .validTo(to)
            .build();
    }

    private RelationAssertion assertion(
        String assertionId,
        String workspaceId,
        Instant from,
        Instant to,
        Instant recordedAt,
        ValiditySource source,
        String documentId
    ) {
        List<AssertionParticipant> participants = participants(workspaceId, workspaceId);
        DocumentValidity validity = documentId == null ? null : documents.find(workspaceId, documentId).orElse(null);
        RelationAssertion.Builder builder = base(assertionId, workspaceId, participants, recordedAt, source)
            .validFrom(from)
            .validTo(to)
            .timePrecision(TimePrecision.DAY);
        if (validity != null) {
            builder.documentValiditySnapshot(DocumentValiditySnapshot.of(validity, recordedAt))
                .documentLifecycleEventId("event-" + documentId)
                .sourceDocumentId(documentId);
        }
        return builder.build();
    }

    private RelationAssertion unknownAssertion(String assertionId, String workspaceId) {
        List<AssertionParticipant> participants = participants(workspaceId, workspaceId);
        return base(assertionId, workspaceId, participants, Y2023, ValiditySource.ASSERTION_ONLY)
            .timeUnknown(true)
            .build();
    }

    private RelationAssertion timelessAssertion(String assertionId, String workspaceId) {
        List<AssertionParticipant> participants = participants(workspaceId, workspaceId);
        return base(assertionId, workspaceId, participants, Y2023, ValiditySource.ASSERTION_ONLY)
            .timeKind(TimeKind.TIMELESS)
            .build();
    }

    private RelationAssertion.Builder base(
        String assertionId,
        String workspaceId,
        List<AssertionParticipant> participants,
        Instant recordedAt,
        ValiditySource source
    ) {
        String factId = FactIdentity.factId(workspaceId, "works_at", Directionality.DIRECTED, participants);
        return RelationAssertion.builder()
            .assertionId(assertionId)
            .factId(factId)
            .idempotencyKey("idem-" + workspaceId + "-" + assertionId)
            .workspaceId(workspaceId)
            .relationType("works_at")
            .directionality(Directionality.DIRECTED)
            .participants(participants)
            .timeKind(TimeKind.STATE)
            .timePrecision(TimePrecision.DAY)
            .validitySource(source)
            .recordedAt(recordedAt)
            .status(AssertionStatus.ACTIVE)
            .confidence(0.9d)
            .evidence(List.of(new AssertionEvidence("chunk-" + assertionId, null, "quote", 0, 5, 0.9d, null)));
    }

    private static List<AssertionParticipant> participants(String objectSuffix, String workspaceId) {
        return List.of(
            new AssertionParticipant(AssertionParticipant.SUBJECT, "person:" + workspaceId, 0, "Person"),
            new AssertionParticipant(AssertionParticipant.OBJECT, "org:" + objectSuffix, 0, "Organization")
        );
    }

    private RelationAssertion documentOnly(String assertionId, String documentId, String provisionId) {
        List<AssertionParticipant> participants = participants(WS, WS);
        RelationAssertion.Builder builder = base(assertionId, WS, participants,
            Instant.parse("2020-01-01T00:00:00Z"), ValiditySource.DOCUMENT_ONLY)
            .validFrom(Instant.parse("2020-01-01T00:00:00Z"))
            .validTo(Instant.parse("2030-01-01T00:00:00Z"))
            .sourceDocumentId(documentId);
        if (provisionId != null) {
            builder.sourceProvisionId(provisionId);
        }
        return builder.build();
    }

    private static DocumentLifecycleEvent lifecycle(
        String eventId,
        String documentId,
        DocumentEventType type,
        String effectiveAt,
        String effectiveTo,
        String recordedAt,
        String provisionId
    ) {
        return new DocumentLifecycleEvent(
            eventId,
            WS,
            documentId,
            0L,
            "key-" + eventId,
            type,
            effectiveAt == null ? null : Instant.parse(effectiveAt + "T00:00:00Z"),
            effectiveTo == null ? null : Instant.parse(effectiveTo + "T00:00:00Z"),
            Instant.parse(recordedAt + "T00:00:00Z"),
            TimePrecision.DAY,
            null,
            provisionId,
            false,
            null,
            List.of(),
            false,
            null,
            "tester"
        );
    }

    private static DocumentLifecycleEvent overriding(
        String eventId,
        String documentId,
        DocumentEventType type,
        String effectiveAt,
        String effectiveTo,
        String recordedAt,
        String provisionId
    ) {
        return new DocumentLifecycleEvent(
            eventId,
            WS,
            documentId,
            0L,
            "key-" + eventId,
            type,
            Instant.parse(effectiveAt + "T00:00:00Z"),
            Instant.parse(effectiveTo + "T00:00:00Z"),
            Instant.parse(recordedAt + "T00:00:00Z"),
            TimePrecision.DAY,
            null,
            provisionId,
            true,
            null,
            List.of(),
            false,
            null,
            "tester"
        );
    }

    private static DocumentLifecycleEvent correctedRepeal(
        String eventId,
        String documentId,
        String correctsEventId,
        String correctedEffectiveAt,
        String recordedAt
    ) {
        return new DocumentLifecycleEvent(
            eventId,
            WS,
            documentId,
            0L,
            "key-" + eventId,
            DocumentEventType.CORRECT,
            Instant.parse(correctedEffectiveAt + "T00:00:00Z"),
            null,
            Instant.parse(recordedAt + "T00:00:00Z"),
            TimePrecision.DAY,
            null,
            null,
            false,
            correctsEventId,
            List.of(new EventCorrection(EventCorrection.FIELD_EFFECTIVE_AT, null,
                "\"" + correctedEffectiveAt + "T00:00:00Z\"")),
            false,
            null,
            "tester"
        );
    }

    private enum ScanContinuation {
        NULL_CURSOR,
        REPEATED_CURSOR,
        CYCLING_CURSOR
    }

    private static final class EndlessAssertionStore implements RelationAssertionStore {

        private final RelationAssertionStore delegate;
        private final RelationAssertion item;
        private final ScanContinuation continuation;

        private EndlessAssertionStore(RelationAssertionStore delegate, RelationAssertion item) {
            this(delegate, item, null);
        }

        /** When {@code continuation} is set, every page claims more rows with an unusable cursor. */
        private EndlessAssertionStore(
            RelationAssertionStore delegate,
            RelationAssertion item,
            ScanContinuation continuation
        ) {
            this.delegate = delegate;
            this.item = item;
            this.continuation = continuation;
        }

        @Override
        public AssertionPage findAll(
            String workspaceId,
            AssertionQuery query,
            AssertionCursor cursor,
            int limit
        ) {
            int size = limit > 0 ? limit : 500;
            if (continuation == ScanContinuation.NULL_CURSOR) {
                return new AssertionPage(Collections.nCopies(size, item), null, true, -1);
            }
            if (continuation == ScanContinuation.REPEATED_CURSOR) {
                return new AssertionPage(Collections.nCopies(size, item), "stuck", true, -1);
            }
            if (continuation == ScanContinuation.CYCLING_CURSOR) {
                String current = cursor == null ? null : cursor.value();
                return new AssertionPage(
                    Collections.nCopies(size, item), "A".equals(current) ? "B" : "A", true, -1
                );
            }
            int page = cursor == null || cursor.value() == null || cursor.value().isBlank()
                ? 0
                : Integer.parseInt(cursor.value());
            return new AssertionPage(
                Collections.nCopies(size, item), String.valueOf(page + 1), true, -1
            );
        }

        @Override
        public RelationAssertion append(RelationAssertion assertion) {
            return delegate.append(assertion);
        }

        @Override
        public Optional<RelationAssertion> find(String workspaceId, String assertionId) {
            return delegate.find(workspaceId, assertionId);
        }

        @Override
        public AssertionPage findByFact(
            String workspaceId,
            String factId,
            AssertionQuery query,
            AssertionCursor cursor,
            int limit
        ) {
            return delegate.findByFact(workspaceId, factId, query, cursor, limit);
        }

        @Override
        public AssertionPage findByEdge(
            String workspaceId,
            String edgeId,
            AssertionQuery query,
            AssertionCursor cursor,
            int limit
        ) {
            return delegate.findByEdge(workspaceId, edgeId, query, cursor, limit);
        }

        @Override
        public AssertionPage findAdjacent(
            String workspaceId,
            String entityId,
            Direction direction,
            String relationType,
            AssertionQuery query,
            AssertionCursor cursor,
            int limit
        ) {
            return delegate.findAdjacent(workspaceId, entityId, direction, relationType, query, cursor, limit);
        }

        @Override
        public List<FactBinding> findActiveFacts(
            String workspaceId,
            String relationType,
            Map<String, String> keyRoles,
            TimeInterval overlap,
            Instant knownAsOf
        ) {
            return delegate.findActiveFacts(workspaceId, relationType, keyRoles, overlap, knownAsOf);
        }

        @Override
        public void linkSupersede(
            String workspaceId,
            String supersedeOpId,
            String previousAssertionId,
            String nextAssertionId,
            Instant at,
            String reason
        ) {
            delegate.linkSupersede(workspaceId, supersedeOpId, previousAssertionId, nextAssertionId, at, reason);
        }

        @Override
        public void markRetracted(String workspaceId, String assertionId, Instant at, String reason) {
            delegate.markRetracted(workspaceId, assertionId, at, reason);
        }
    }

    private static DocumentValidity document(
        String documentId,
        String family,
        String topic,
        Instant from,
        Instant to,
        boolean unknown
    ) {
        return new DocumentValidity(
            WS,
            documentId,
            family,
            topic,
            DocumentType.POLICY,
            "title-" + documentId,
            "issuer",
            "常州",
            null,
            null,
            Instant.parse("2019-01-01T00:00:00Z"),
            List.of(new TimeInterval(from, to, TimePrecision.DAY)),
            TimePrecision.DAY,
            "Asia/Shanghai",
            unknown,
            DocumentStatus.EFFECTIVE,
            1,
            null,
            null,
            List.of(),
            "chunk-" + documentId
        );
    }

    private static DocumentValidity unknownDocument(String documentId, Instant resume) {
        return new DocumentValidity(
            WS,
            documentId,
            "family-1",
            "公积金提取",
            DocumentType.POLICY,
            "title-" + documentId,
            "issuer",
            "常州",
            null,
            null,
            Instant.parse("2019-01-01T00:00:00Z"),
            List.of(new TimeInterval(resume, null, TimePrecision.DAY)),
            TimePrecision.DAY,
            "Asia/Shanghai",
            true,
            DocumentStatus.EFFECTIVE,
            5,
            null,
            null,
            List.of(),
            "chunk-" + documentId
        );
    }

    private static DocumentLifecycleEvent event(
        String eventId,
        String documentId,
        DocumentEventType type,
        Instant effectiveAt,
        long sequence,
        Instant recordedAt
    ) {
        return new DocumentLifecycleEvent(
            eventId,
            WS,
            documentId,
            sequence,
            "event-key-" + sequence,
            type,
            effectiveAt,
            null,
            recordedAt,
            TimePrecision.DAY,
            "doc-1",
            null,
            false,
            null,
            List.of(),
            true,
            null,
            "tester"
        );
    }

    /**
     * Emits a synthetic lifecycle stream of {@code repealSequence - 1} non-ending events followed by
     * one REPEAL at {@code repealSequence}, honouring the requested page limit. This exercises event
     * pagination without materialising ten thousand objects in the test.
     */
    private static final class SyntheticEventStore implements DocumentValidityStore {

        private final InMemoryDocumentValidityStore delegate = new InMemoryDocumentValidityStore();
        private final long repealSequence;
        private final Instant repealEffectiveAt;

        private SyntheticEventStore(long repealSequence, Instant repealEffectiveAt) {
            this.repealSequence = repealSequence;
            this.repealEffectiveAt = repealEffectiveAt;
        }

        @Override
        public DocumentValidity upsert(DocumentValidity validity) {
            return delegate.upsert(validity);
        }

        @Override
        public Optional<DocumentValidity> find(String workspaceId, String documentId) {
            return delegate.find(workspaceId, documentId);
        }

        @Override
        public Optional<DocumentValidity> findAsOf(String workspaceId, String documentId, Instant knownAsOf) {
            return delegate.findAsOf(workspaceId, documentId, knownAsOf);
        }

        @Override
        public DocumentPage findByWorkspace(
            String workspaceId,
            DocumentStatusFilter filter,
            Instant knownAsOf,
            String cursor,
            int limit
        ) {
            return delegate.findByWorkspace(workspaceId, filter, knownAsOf, cursor, limit);
        }

        @Override
        public DocumentPage findInForceAt(
            String workspaceId,
            Set<DocumentType> types,
            Instant asOf,
            Instant knownAsOf,
            DocumentScope scope,
            String cursor,
            int limit
        ) {
            return delegate.findInForceAt(workspaceId, types, asOf, knownAsOf, scope, cursor, limit);
        }

        @Override
        public DocumentPage findOverlapping(
            String workspaceId,
            Set<DocumentType> types,
            TimeInterval overlap,
            Instant knownAsOf,
            DocumentScope scope,
            String cursor,
            int limit
        ) {
            return delegate.findOverlapping(workspaceId, types, overlap, knownAsOf, scope, cursor, limit);
        }

        @Override
        public DocumentPage findLatestInForce(
            String workspaceId,
            Set<DocumentType> types,
            Instant asOf,
            Instant knownAsOf,
            DocumentScope scope,
            int limit
        ) {
            return delegate.findLatestInForce(workspaceId, types, asOf, knownAsOf, scope, limit);
        }

        @Override
        public List<DocumentProvisionValidity> provisions(String workspaceId, String documentId) {
            return delegate.provisions(workspaceId, documentId);
        }

        @Override
        public List<DocumentProvisionValidity> provisionsAsOf(
            String workspaceId,
            String documentId,
            Instant knownAsOf
        ) {
            return delegate.provisionsAsOf(workspaceId, documentId, knownAsOf);
        }

        @Override
        public DocumentLifecycleEvent appendEvent(DocumentLifecycleEvent event) {
            return delegate.appendEvent(event);
        }

        @Override
        public List<DocumentLifecycleEvent> events(
            String workspaceId,
            String documentId,
            Instant knownAsOf,
            long cursorSequence,
            int limit
        ) {
            List<DocumentLifecycleEvent> page = new ArrayList<>();
            long sequence = cursorSequence + 1;
            while (sequence <= repealSequence && page.size() < limit) {
                page.add(sequence == repealSequence
                    ? syntheticEvent(sequence, DocumentEventType.REPEAL, repealEffectiveAt)
                    : syntheticEvent(sequence, DocumentEventType.AMEND, Instant.parse("2020-01-01T00:00:00Z")));
                sequence++;
            }
            return page;
        }

        private static DocumentLifecycleEvent syntheticEvent(
            long sequence,
            DocumentEventType type,
            Instant effectiveAt
        ) {
            return new DocumentLifecycleEvent(
                "event-" + sequence,
                WS,
                "doc-1",
                sequence,
                "key-" + sequence,
                type,
                effectiveAt,
                null,
                Instant.parse("2020-01-01T00:00:00Z"),
                TimePrecision.DAY,
                null,
                null,
                false,
                null,
                List.of(),
                false,
                null,
                "tester"
            );
        }
    }

    private static final class FakeDocumentStore implements DocumentValidityStore {

        private final List<DocumentValidity> documents = new ArrayList<>();
        private final List<DocumentLifecycleEvent> events = new ArrayList<>();
        private boolean complete = true;
        private boolean inForceTruncated;

        @Override
        public DocumentValidity upsert(DocumentValidity validity) {
            documents.removeIf(existing -> existing.workspaceId().equals(validity.workspaceId())
                && existing.documentId().equals(validity.documentId()));
            documents.add(validity);
            return validity;
        }

        @Override
        public Optional<DocumentValidity> find(String workspaceId, String documentId) {
            return documents.stream()
                .filter(document -> document.workspaceId().equals(workspaceId) && document.documentId().equals(documentId))
                .findFirst();
        }

        @Override
        public DocumentPage findByWorkspace(
            String workspaceId,
            DocumentStatusFilter filter,
            Instant knownAsOf,
            String cursor,
            int limit
        ) {
            List<DocumentValidity> hits = documents.stream()
                .filter(document -> document.workspaceId().equals(workspaceId))
                .toList();
            return page(hits, cursor, limit);
        }

        @Override
        public DocumentPage findInForceAt(
            String workspaceId,
            Set<DocumentType> types,
            Instant asOf,
            Instant knownAsOf,
            DocumentScope scope,
            String cursor,
            int limit
        ) {
            List<DocumentValidity> hits = documents.stream()
                .filter(document -> document.workspaceId().equals(workspaceId))
                .filter(document -> matches(document, types, scope))
                .filter(document -> document.inForceAt(asOf))
                .toList();
            DocumentPage page = page(hits, cursor, limit);
            if (!inForceTruncated) {
                return page;
            }
            return new DocumentPage(page.items(), page.nextCursor(), true, page.totalIfKnown(), page.complete());
        }

        @Override
        public DocumentPage findOverlapping(
            String workspaceId,
            Set<DocumentType> types,
            TimeInterval overlap,
            Instant knownAsOf,
            DocumentScope scope,
            String cursor,
            int limit
        ) {
            List<DocumentValidity> hits = documents.stream()
                .filter(document -> document.workspaceId().equals(workspaceId))
                .filter(document -> matches(document, types, scope))
                .filter(document -> document.inForceOverlapping(overlap.from(), overlap.to()))
                .toList();
            return page(hits, cursor, limit);
        }

        @Override
        public DocumentPage findLatestInForce(
            String workspaceId,
            Set<DocumentType> types,
            Instant asOf,
            Instant knownAsOf,
            DocumentScope scope,
            int limit
        ) {
            Map<String, List<DocumentValidity>> grouped = new java.util.LinkedHashMap<>();
            for (DocumentValidity document : documents) {
                if (!document.workspaceId().equals(workspaceId) || !matches(document, types, scope)
                    || !document.inForceAt(asOf)) {
                    continue;
                }
                String key = document.documentFamilyId() != null ? document.documentFamilyId() : document.topicKey();
                grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(document);
            }
            List<DocumentValidity> latest = new ArrayList<>();
            for (List<DocumentValidity> group : grouped.values()) {
                Instant newest = group.stream()
                    .map(document -> windowStartAt(document, asOf))
                    .filter(java.util.Objects::nonNull)
                    .max(Comparator.naturalOrder())
                    .orElse(null);
                for (DocumentValidity document : group) {
                    Instant start = windowStartAt(document, asOf);
                    if (newest == null || newest.equals(start)) {
                        latest.add(document);
                    }
                }
            }
            return new DocumentPage(latest, null, false, latest.size(), true);
        }

        @Override
        public List<DocumentProvisionValidity> provisions(String workspaceId, String documentId) {
            return List.of();
        }

        @Override
        public DocumentLifecycleEvent appendEvent(DocumentLifecycleEvent event) {
            events.add(event);
            return event;
        }

        @Override
        public List<DocumentLifecycleEvent> events(
            String workspaceId,
            String documentId,
            Instant knownAsOf,
            long cursorSequence,
            int limit
        ) {
            return events.stream()
                .filter(event -> event.workspaceId().equals(workspaceId) && event.documentId().equals(documentId))
                .filter(event -> knownAsOf == null || !event.recordedAt().isAfter(knownAsOf))
                .filter(event -> event.sequence() > cursorSequence)
                .sorted(Comparator.comparingLong(DocumentLifecycleEvent::sequence))
                .limit(limit)
                .toList();
        }

        private static boolean matches(DocumentValidity document, Set<DocumentType> types, DocumentScope scope) {
            if (!types.isEmpty() && !types.contains(document.documentType())) {
                return false;
            }
            return scope == null || scope.matches(document);
        }

        private static Instant windowStartAt(DocumentValidity document, Instant asOf) {
            Instant result = null;
            for (TimeInterval window : document.inForceWindows()) {
                if (window.contains(asOf) && (result == null || window.from().isAfter(result))) {
                    result = window.from();
                }
            }
            return result;
        }

        private DocumentPage page(List<DocumentValidity> hits, String cursor, int limit) {
            List<DocumentValidity> ordered = hits.stream()
                .filter(document -> cursor == null || !document.documentId().equals(cursor))
                .sorted(Comparator.comparing(DocumentValidity::documentId))
                .limit(limit)
                .toList();
            return new DocumentPage(ordered, null, false, hits.size(), complete);
        }
    }
}
