package io.github.lightrag.temporal.projection;

import io.github.lightrag.temporal.AssertionCursor;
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
import io.github.lightrag.temporal.DocumentStatus;
import io.github.lightrag.temporal.DocumentStatusFilter;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.DocumentValidity;
import io.github.lightrag.temporal.DocumentValidityStore;
import io.github.lightrag.temporal.EdgeStatus;
import io.github.lightrag.temporal.EndReason;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.ProjectionCapability;
import io.github.lightrag.temporal.ProjectionEvent;
import io.github.lightrag.temporal.ProjectionIncident;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.RelationProjectionStore;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalGraphView;
import io.github.lightrag.temporal.TemporalQuerySpec;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeAxis;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.TimeUnknownPolicy;
import io.github.lightrag.temporal.ValiditySource;
import io.github.lightrag.temporal.document.InMemoryDocumentValidityStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DefaultTemporalGraphViewTest {

    private static final String WS = "workspace-a";
    private static final String WS2 = "workspace-b";
    private static final Instant RECORDED = Instant.parse("2020-01-01T00:00:00Z");
    private static final Instant UPDATED = Instant.parse("2024-01-01T00:00:00Z");

    private InMemoryAssertionStore assertions;
    private InMemoryRelationProjectionStore projections;
    private DefaultTemporalGraphView view;

    @BeforeEach
    void setUp() {
        assertions = new InMemoryAssertionStore();
        projections = new InMemoryRelationProjectionStore();
        view = new DefaultTemporalGraphView(projections, assertions);
    }

    @Test
    void neighborsAndDegreeCountDistinctNeighborNodes() {
        save(WS, "e1", "rel_one", "A", "B", List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 1);
        save(WS, "e2", "rel_two", "A", "B", List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 2);
        save(WS, "e3", "rel_one", "A", "C", List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 3);
        save(WS2, "e9", "rel_one", "A", "D", List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 1);

        TemporalGraphView.NeighborPage out = view.neighbors(
            WS, "A", Direction.OUT, null, TemporalQuerySpec.none(), 10, null
        );
        assertThat(out.edges()).hasSize(3);
        assertThat(view.degree(WS, "A", Direction.OUT, TemporalQuerySpec.none())).isEqualTo(2);
        assertThat(view.degree(WS, "A", Direction.OUT,
            TemporalQuerySpec.builder().timeUnknownPolicy(TimeUnknownPolicy.INCLUDE).build())).isEqualTo(2);
        assertThat(view.degree(WS2, "A", Direction.OUT, TemporalQuerySpec.none())).isEqualTo(1);

        assertThat(view.neighbors(WS, "B", Direction.IN, null, TemporalQuerySpec.none(), 10, null).edges())
            .extracting(TemporalGraphView.EdgeTemporalView::edgeId)
            .containsExactlyInAnyOrder("e1", "e2");
        assertThat(view.neighbors(WS, "A", Direction.OUT, "rel_one", TemporalQuerySpec.none(), 10, null).edges())
            .extracting(TemporalGraphView.EdgeTemporalView::edgeId)
            .containsExactlyInAnyOrder("e1", "e3");
    }

    @Test
    void pairScanServesProjectionOnlyEdgesWithoutFabricatingSources() {
        projections.save(projection(
            WS, "e-only", "rel", "A", "B", List.of(window("2020-01-01", "2030-01-01")),
            false, TimeKind.STATE, 1, EdgeStatus.ACTIVE
        ));

        TemporalGraphView.PairEdgePage page = view.edgesBetween(
            WS, "B", "A", TemporalQuerySpec.none(), 10, null
        );

        assertThat(page.edges())
            .extracting(TemporalGraphView.EdgeTemporalView::edgeId)
            .containsExactly("e-only");
        assertThat(page.hasMore()).isFalse();
        assertThat(page.complete()).isTrue();
        assertThat(page.scannedEdges()).isEqualTo(1);
        assertThat(page.edges().get(0).sources()).isEmpty();
    }

    @Test
    void reconstructsHistoricalPathsThatNoLongerExistCurrently() {
        append("a1", "reports_to", "A", "B", "2020-01-01", "2030-01-01");
        append("a2", "reports_to", "B", "C", "2020-01-01", "2030-01-01");

        TemporalQuerySpec historical = TemporalQuerySpec.builder()
            .knownAsOf(Instant.parse("2021-01-01T00:00:00Z"))
            .asOf(Instant.parse("2024-06-01T00:00:00Z"))
            .build();

        assertThat(view.neighbors(WS, "A", Direction.OUT, null, historical, 10, null).edges()).hasSize(1);
        TemporalGraphView.PathPage page = view.expand(WS, List.of("A"), 2, historical, 10);

        assertThat(page.paths()).contains(List.of("A", "B", "C"));
        assertThat(view.edgeView(WS, edgeIdOf("reports_to", "A", "B"),
            TemporalQuerySpec.builder().knownAsOf(Instant.parse("2021-01-01T00:00:00Z")).build()))
            .isPresent();
        assertThat(view.edgeView(WS, edgeIdOf("reports_to", "A", "B"), TemporalQuerySpec.none())).isEmpty();
        assertThat(view.supportsHistoricalTopology()).isTrue();
    }

    @Test
    void doesNotTraversePathsThroughAnExpiredMiddleEdge() {
        save(WS, "e1", "rel", "A", "B", List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 1);
        save(WS, "e2", "rel", "B", "C", List.of(window("2018-01-01", "2019-01-01")), false, TimeKind.STATE, 2);
        TemporalQuerySpec asOf = TemporalQuerySpec.builder()
            .asOf(Instant.parse("2024-06-01T00:00:00Z"))
            .build();

        TemporalGraphView.PathPage page = view.expand(WS, List.of("A"), 3, asOf, 10);

        assertThat(page.paths()).contains(List.of("A", "B"));
        assertThat(page.paths()).noneMatch(path -> path.contains("C"));
    }

    @Test
    void appliesUnknownTimePolicyWithoutWideningLimits() {
        save(WS, "e1", "rel", "A", "B", List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 1);
        save(WS, "e2", "rel", "A", "C", List.of(), true, TimeKind.UNKNOWN, 2);

        TemporalGraphView.NeighborPage exclude = view.neighbors(
            WS, "A", Direction.OUT, null,
            TemporalQuerySpec.builder().timeUnknownPolicy(TimeUnknownPolicy.EXCLUDE).build(), 10, null
        );
        assertThat(exclude.edges()).extracting(TemporalGraphView.EdgeTemporalView::edgeId).containsExactly("e1");
        assertThat(exclude.unknownExcluded()).isEqualTo(1);
        assertThat(exclude.filteredOut()).isEqualTo(1);

        TemporalGraphView.NeighborPage require = view.neighbors(
            WS, "A", Direction.OUT, null,
            TemporalQuerySpec.builder().timeUnknownPolicy(TimeUnknownPolicy.REQUIRE).build(), 10, null
        );
        assertThat(require.edges()).extracting(TemporalGraphView.EdgeTemporalView::edgeId).containsExactly("e2");
        assertThat(require.unknownExcluded()).isZero();

        assertThat(view.neighbors(WS, "A", Direction.OUT, null, TemporalQuerySpec.none(), 10, null).edges())
            .hasSize(2);
    }

    @Test
    void paginatesByEdgeIdKeyset() {
        for (int index = 1; index <= 5; index++) {
            save(WS, "e" + index, "rel", "A", "B" + index,
                List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, index);
        }
        Set<String> ids = new LinkedHashSet<>();
        String cursor = null;
        int pages = 0;
        while (true) {
            TemporalGraphView.NeighborPage page = view.neighbors(
                WS, "A", Direction.OUT, null, TemporalQuerySpec.none(), 2, cursor
            );
            assertThat(page.edges().size()).isLessThanOrEqualTo(2);
            page.edges().forEach(edge -> ids.add(edge.edgeId()));
            pages++;
            if (!page.hasMore()) {
                break;
            }
            cursor = page.nextCursor();
            assertThat(cursor).isNotNull();
        }

        assertThat(ids).containsExactly("e1", "e2", "e3", "e4", "e5");
        assertThat(pages).isEqualTo(3);
    }

    @Test
    void reconstructsTransactionVisibilityAtKnownAsOf() {
        assertions.append(assertion("a1", "works_for", "A", "B", "2020-01-01", "2030-01-01", RECORDED,
            Instant.parse("2022-01-01T00:00:00Z")));
        assertions.append(assertion("a2", "works_for", "A", "B", "2022-01-01", "2030-01-01",
            Instant.parse("2022-01-01T00:00:00Z"), null));
        String edgeId = edgeIdOf("works_for", "A", "B");

        TemporalGraphView.EdgeTemporalView before = view.edgeView(
            WS, edgeId, TemporalQuerySpec.builder().knownAsOf(Instant.parse("2021-01-01T00:00:00Z")).build()
        ).orElseThrow();
        assertThat(before.assertionIds()).containsExactly("a1");
        assertThat(before.validityWindows().get(0).from()).isEqualTo(Instant.parse("2020-01-01T00:00:00Z"));

        TemporalGraphView.EdgeTemporalView after = view.edgeView(
            WS, edgeId, TemporalQuerySpec.builder().knownAsOf(Instant.parse("2023-01-01T00:00:00Z")).build()
        ).orElseThrow();
        assertThat(after.assertionIds()).containsExactly("a2");
        assertThat(after.validityWindows().get(0).from()).isEqualTo(Instant.parse("2022-01-01T00:00:00Z"));
    }

    @Test
    void filtersPlansAndConflictsUnlessRequested() {
        save(WS, "e1", "plan", "A", "B", List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.PLAN, 1);
        RelationEdgeProjection conflict = projection(
            WS, "e2", "rel", "A", "C", List.of(window("2020-01-01", "2030-01-01")),
            false, TimeKind.STATE, 2, EdgeStatus.CONFLICT
        );
        projections.save(conflict);

        assertThat(view.neighbors(WS, "A", Direction.OUT, null, TemporalQuerySpec.current(), 10, null).edges())
            .isEmpty();
        assertThat(view.neighbors(WS, "A", Direction.OUT, null,
            TemporalQuerySpec.builder().includePlans(true).includeConflicts(true).build(), 10, null).edges())
            .hasSize(2);
    }

    @Test
    void defaultReadsHideExpiredAndNotYetEffectiveProjections() {
        save(WS, "expired", "rel", "A", "B", List.of(window("2018-01-01", "2019-01-01")), false, TimeKind.STATE, 1);
        save(WS, "future", "rel", "A", "C", List.of(window("2035-01-01", "2036-01-01")), false, TimeKind.STATE, 2);

        assertThat(view.neighbors(WS, "A", Direction.OUT, null, TemporalQuerySpec.current(), 10, null).edges())
            .isEmpty();
        assertThat(view.neighbors(WS, "A", Direction.OUT, null, TemporalQuerySpec.none(), 10, null).edges())
            .extracting(TemporalGraphView.EdgeTemporalView::edgeId)
            .containsExactly("expired", "future");
    }

    @Test
    void symmetricEdgesMatchEitherEndpointForBothDirections() {
        assertions.append(baseAssertion("s1", "knows", Directionality.SYMMETRIC, "zoe", "adam",
            "2020-01-01", "2030-01-01", RECORDED).build());
        TemporalQuerySpec historical = TemporalQuerySpec.builder()
            .knownAsOf(Instant.parse("2021-01-01T00:00:00Z"))
            .build();

        assertThat(view.neighbors(WS, "zoe", Direction.OUT, null, historical, 10, null).edges()).hasSize(1);
        assertThat(view.neighbors(WS, "zoe", Direction.IN, null, historical, 10, null).edges()).hasSize(1);
        assertThat(view.neighbors(WS, "adam", Direction.IN, null, historical, 10, null).edges()).hasSize(1);
    }

    @Test
    void unknownTimePoliciesFilterContributingAssertionsNotTheWholeEdge() {
        save(WS, edgeIdOf("rel", "A", "B"), "rel", "A", "B",
            List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 1);
        assertions.append(baseAssertion("known", "rel", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2030-01-01", RECORDED).build());
        assertions.append(baseAssertion("unknown", "rel", Directionality.DIRECTED, "A", "B",
            null, null, RECORDED).timeUnknown(true).timeKind(TimeKind.UNKNOWN).build());

        TemporalGraphView.NeighborPage exclude = view.neighbors(WS, "A", Direction.OUT, null,
            TemporalQuerySpec.builder().timeUnknownPolicy(TimeUnknownPolicy.EXCLUDE).build(), 10, null);
        assertThat(exclude.edges()).hasSize(1);
        assertThat(exclude.edges().get(0).assertionIds()).containsExactly("known");
        assertThat(exclude.edges().get(0).timeUnknown()).isFalse();

        TemporalGraphView.NeighborPage require = view.neighbors(WS, "A", Direction.OUT, null,
            TemporalQuerySpec.builder().timeUnknownPolicy(TimeUnknownPolicy.REQUIRE).build(), 10, null);
        assertThat(require.edges()).hasSize(1);
        assertThat(require.edges().get(0).assertionIds()).containsExactly("unknown");
        assertThat(require.edges().get(0).timeUnknown()).isTrue();
    }

    @Test
    void traversalRespectsInheritedDocumentValidity() {
        InMemoryDocumentValidityStore documents = new InMemoryDocumentValidityStore();
        documents.appendEvent(documentEvent(WS, "doc-1", "p1", DocumentEventType.PUBLISH,
            "2020-01-01", "2021-01-01", "2019-12-01"));
        DefaultTemporalGraphView documentAware = new DefaultTemporalGraphView(projections, assertions, documents);
        String edgeId = edgeIdOf("rel", "A", "B");
        save(WS, edgeId, "rel", "A", "B", List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 1);
        assertions.append(baseAssertion("d1", "rel", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2030-01-01", RECORDED)
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .sourceDocumentId("doc-1")
            .build());

        TemporalQuerySpec inForce = TemporalQuerySpec.builder()
            .asOf(Instant.parse("2020-06-01T00:00:00Z"))
            .build();
        assertThat(documentAware.neighbors(WS, "A", Direction.OUT, null, inForce, 10, null).edges()).hasSize(1);

        TemporalQuerySpec afterRepeal = TemporalQuerySpec.builder()
            .asOf(Instant.parse("2024-01-01T00:00:00Z"))
            .build();
        assertThat(documentAware.neighbors(WS, "A", Direction.OUT, null, afterRepeal, 10, null).edges()).isEmpty();
        assertThat(documentAware.expand(WS, List.of("A"), 1, afterRepeal, 10).paths()).isEmpty();
    }

    @Test
    void pendingRetractionHidesTheStaleCurrentProjection() {
        String edgeId = edgeIdOf("works_for", "A", "B");
        save(WS, edgeId, "works_for", "A", "B", List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 1);
        assertions.append(baseAssertion("a1", "works_for", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2030-01-01", RECORDED).build());

        assertThat(view.neighbors(WS, "A", Direction.OUT, null, TemporalQuerySpec.current(), 10, null).edges())
            .hasSize(1);

        assertions.markRetracted(WS, "a1", Instant.parse("2025-01-01T00:00:00Z"), "operator");

        assertThat(view.neighbors(WS, "A", Direction.OUT, null, TemporalQuerySpec.current(), 10, null).edges())
            .isEmpty();
        assertThat(view.edgeView(WS, edgeId, TemporalQuerySpec.current())).isEmpty();
    }

    @Test
    void historicalEdgeViewDoesNotResurrectProjectionsFromBeforeIngestion() {
        String edgeId = edgeIdOf("works_for", "A", "B");
        save(WS, edgeId, "works_for", "A", "B", List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 1);
        assertions.append(baseAssertion("a1", "works_for", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2030-01-01", RECORDED).build());

        TemporalQuerySpec beforeIngestion = TemporalQuerySpec.builder()
            .knownAsOf(Instant.parse("2019-06-01T00:00:00Z"))
            .build();

        assertThat(view.edgeView(WS, edgeId, beforeIngestion)).isEmpty();
        assertThat(view.neighbors(WS, "A", Direction.OUT, null, beforeIngestion, 10, null).edges()).isEmpty();
    }

    @Test
    void unknownEdgeHistoryProbeUsesAMillisecondRepresentableCutoff() {
        InMemoryAssertionStore millisStore = new InMemoryAssertionStore() {
            @Override
            public synchronized AssertionPage findByEdge(
                String workspaceId,
                String edgeId,
                AssertionQuery query,
                AssertionCursor cursor,
                int limit
            ) {
                if (query.knownAsOf() != null) {
                    // Relational stores bind every instant as epoch millis; Instant.MAX overflows.
                    query.knownAsOf().toEpochMilli();
                }
                return super.findByEdge(workspaceId, edgeId, query, cursor, limit);
            }
        };
        DefaultTemporalGraphView millisView = new DefaultTemporalGraphView(projections, millisStore);
        TemporalQuerySpec currentValidity = TemporalQuerySpec.builder()
            .timeAxis(TimeAxis.VALID)
            .includeSuperseded(true)
            .build();

        assertThat(millisView.edgeView(WS, "rel-0123456789abcdef0123456789abcdef", currentValidity))
            .isEmpty();
    }

    @Test
    void provisionOnlyRepealEndsOnlyTheLinkedAssertion() {
        InMemoryDocumentValidityStore documents = new InMemoryDocumentValidityStore();
        documents.appendEvent(documentEvent(WS, "doc-1", "doc-publish", DocumentEventType.PUBLISH,
            "2020-01-01", null, "2019-12-01"));
        documents.appendEvent(provisionEvent(WS, "doc-1", "provision-repeal", DocumentEventType.REPEAL,
            "p1", "2022-01-01", "2022-01-02"));
        DefaultTemporalGraphView documentAware = new DefaultTemporalGraphView(projections, assertions, documents);

        assertions.append(baseAssertion("provision-assert", "covers", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2030-01-01", RECORDED)
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .sourceDocumentId("doc-1")
            .sourceProvisionId("p1")
            .build());
        assertions.append(baseAssertion("document-assert", "covers", Directionality.DIRECTED, "A", "C",
            "2020-01-01", "2030-01-01", RECORDED)
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .sourceDocumentId("doc-1")
            .build());

        TemporalQuerySpec before = TemporalQuerySpec.builder()
            .knownAsOf(Instant.parse("2021-06-01T00:00:00Z"))
            .asOf(Instant.parse("2021-06-01T00:00:00Z"))
            .build();
        assertThat(documentAware.neighbors(WS, "A", Direction.OUT, null, before, 10, null).edges()).hasSize(2);

        TemporalQuerySpec after = TemporalQuerySpec.builder()
            .knownAsOf(Instant.parse("2023-06-01T00:00:00Z"))
            .asOf(Instant.parse("2023-06-01T00:00:00Z"))
            .build();
        assertThat(documentAware.neighbors(WS, "A", Direction.OUT, null, after, 10, null).edges())
            .extracting(TemporalGraphView.EdgeTemporalView::assertionIds)
            .containsExactly(List.of("document-assert"));
        assertThat(documentAware.expand(WS, List.of("A"), 1, after, 10).paths())
            .containsExactly(List.of("A", "C"));
    }

    @Test
    void scopeAndTypeFiltersApplyToGraphQueriesWithAnyStatus() {
        InMemoryDocumentValidityStore documents = new InMemoryDocumentValidityStore();
        documents.upsert(documentMetadata("doc-policy", DocumentType.POLICY, "family-hf", "公积金提取"));
        documents.upsert(documentMetadata("doc-law", DocumentType.LAW, "family-labor", "劳动合同"));
        DefaultTemporalGraphView documentAware = new DefaultTemporalGraphView(projections, assertions, documents);

        assertions.append(baseAssertion("policy-assert", "applies_in", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2030-01-01", RECORDED)
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .sourceDocumentId("doc-policy")
            .build());
        assertions.append(baseAssertion("law-assert", "applies_in", Directionality.DIRECTED, "A", "C",
            "2020-01-01", "2030-01-01", RECORDED)
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .sourceDocumentId("doc-law")
            .build());

        TemporalQuerySpec byType = TemporalQuerySpec.builder()
            .knownAsOf(Instant.parse("2021-01-01T00:00:00Z"))
            .documentTypes(Set.of(DocumentType.POLICY))
            .documentStatusFilter(DocumentStatusFilter.ANY)
            .build();
        assertThat(documentAware.neighbors(WS, "A", Direction.OUT, null, byType, 10, null).edges())
            .extracting(TemporalGraphView.EdgeTemporalView::assertionIds)
            .containsExactly(List.of("policy-assert"));

        TemporalQuerySpec byScope = TemporalQuerySpec.builder()
            .knownAsOf(Instant.parse("2021-01-01T00:00:00Z"))
            .documentScope(DocumentScope.topic("公积金提取"))
            .documentStatusFilter(DocumentStatusFilter.ANY)
            .build();
        assertThat(documentAware.neighbors(WS, "A", Direction.OUT, null, byScope, 10, null).edges())
            .extracting(TemporalGraphView.EdgeTemporalView::assertionIds)
            .containsExactly(List.of("policy-assert"));
    }

    @Test
    void knownAsOfOnlyReadsKnowledgeThenStateAtRequestTime() {
        InMemoryDocumentValidityStore documents = new InMemoryDocumentValidityStore();
        documents.appendEvent(documentEvent(WS, "doc-1", "doc-publish", DocumentEventType.PUBLISH,
            "2020-01-01", null, "2019-12-01"));
        documents.appendEvent(documentEvent(WS, "doc-1", "doc-repeal", DocumentEventType.REPEAL,
            "2021-01-01", null, "2021-01-02"));
        DefaultTemporalGraphView documentAware = new DefaultTemporalGraphView(projections, assertions, documents);
        assertions.append(baseAssertion("a1", "covers", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2030-01-01", RECORDED)
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .sourceDocumentId("doc-1")
            .build());

        TemporalQuerySpec beforeKnowledge = TemporalQuerySpec.builder()
            .knownAsOf(Instant.parse("2020-06-01T00:00:00Z"))
            .build();
        assertThat(documentAware.neighbors(WS, "A", Direction.OUT, null, beforeKnowledge, 10, null).edges())
            .hasSize(1);

        TemporalQuerySpec afterKnowledge = TemporalQuerySpec.builder()
            .knownAsOf(Instant.parse("2021-06-01T00:00:00Z"))
            .build();
        assertThat(documentAware.neighbors(WS, "A", Direction.OUT, null, afterKnowledge, 10, null).edges())
            .isEmpty();
    }

    @Test
    void supersededVersionsJoinActiveEdgesOnlyWhenAudited() {
        assertions.append(baseAssertion("a1", "works_for", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2030-01-01", RECORDED)
            .supersededAt(Instant.parse("2023-01-01T00:00:00Z"))
            .status(AssertionStatus.SUPERSEDED)
            .build());
        assertions.append(baseAssertion("a2", "works_for", Directionality.DIRECTED, "A", "B",
            "2023-01-01", "2030-01-01", Instant.parse("2023-01-01T00:00:00Z")).build());

        TemporalQuerySpec audited = TemporalQuerySpec.builder()
            .knownAsOf(Instant.parse("2025-01-01T00:00:00Z"))
            .includeSuperseded(true)
            .build();
        TemporalGraphView.EdgeTemporalView edge = view
            .edgeView(WS, edgeIdOf("works_for", "A", "B"), audited).orElseThrow();
        assertThat(edge.status()).isEqualTo(EdgeStatus.ACTIVE);
        assertThat(edge.assertionIds()).containsExactly("a1", "a2");

        TemporalQuerySpec activeOnly = TemporalQuerySpec.builder()
            .knownAsOf(Instant.parse("2025-01-01T00:00:00Z"))
            .build();
        assertThat(view.edgeView(WS, edgeIdOf("works_for", "A", "B"), activeOnly).orElseThrow().assertionIds())
            .containsExactly("a2");
    }

    @Test
    void auditOnlyEdgesKeepHiddenPlanSuccessorsOutOfTheResult() {
        assertions.append(baseAssertion("a1", "works_for", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2030-01-01", RECORDED)
            .supersededAt(Instant.parse("2021-01-01T00:00:00Z"))
            .status(AssertionStatus.SUPERSEDED)
            .build());
        assertions.append(baseAssertion("a2", "works_for", Directionality.DIRECTED, "A", "B",
            "2025-01-01", "2027-01-01", Instant.parse("2021-01-01T00:00:00Z"))
            .timeKind(TimeKind.PLAN)
            .build());

        TemporalQuerySpec audited = TemporalQuerySpec.builder().includeSuperseded(true).build();
        TemporalGraphView.EdgeTemporalView edge = view
            .edgeView(WS, edgeIdOf("works_for", "A", "B"), audited).orElseThrow();
        assertThat(edge.status()).isEqualTo(EdgeStatus.INACTIVE);
        assertThat(edge.assertionIds()).containsExactly("a1");

        assertThat(view.edgeView(WS, edgeIdOf("works_for", "A", "B"), TemporalQuerySpec.current())).isEmpty();
    }

    @Test
    void futureAsOfSurfacesPlansButPastAndTransactionReadsKeepThemHidden() {
        assertions.append(baseAssertion("plan", "will_join", Directionality.DIRECTED, "A", "B",
            "2025-01-01", "2027-01-01", RECORDED)
            .timeKind(TimeKind.PLAN)
            .build());
        Instant now = Instant.parse("2026-10-24T00:00:00Z");
        DefaultTemporalGraphView fixed = new DefaultTemporalGraphView(projections, assertions, null, () -> now);

        TemporalQuerySpec future = TemporalQuerySpec.builder()
            .knownAsOf(now)
            .asOf(Instant.parse("2026-11-01T00:00:00Z"))
            .build();
        assertThat(fixed.neighbors(WS, "A", Direction.OUT, null, future, 10, null).edges()).hasSize(1);

        TemporalQuerySpec past = TemporalQuerySpec.builder()
            .knownAsOf(now)
            .asOf(Instant.parse("2026-06-01T00:00:00Z"))
            .build();
        assertThat(fixed.neighbors(WS, "A", Direction.OUT, null, past, 10, null).edges()).isEmpty();

        TemporalQuerySpec transaction = TemporalQuerySpec.builder()
            .knownAsOf(now)
            .timeAxis(TimeAxis.TRANSACTION)
            .build();
        assertThat(fixed.neighbors(WS, "A", Direction.OUT, null, transaction, 10, null).edges()).hasSize(1);

        TemporalQuerySpec validityOnly = TemporalQuerySpec.builder()
            .knownAsOf(now)
            .timeAxis(TimeAxis.VALID)
            .build();
        assertThat(fixed.neighbors(WS, "A", Direction.OUT, null, validityOnly, 10, null).edges()).isEmpty();
    }

    @Test
    void documentExtensionBeyondCapturedAssertionBoundsIsVisible() {
        InMemoryDocumentValidityStore documents = new InMemoryDocumentValidityStore();
        documents.appendEvent(documentEvent(WS, "doc-1", "publish", DocumentEventType.PUBLISH,
            "2023-01-01", "2025-01-01", "2022-01-01"));
        documents.appendEvent(documentEvent(WS, "doc-1", "extend", DocumentEventType.AMEND,
            "2024-01-01", "2029-01-01", "2023-01-01"));
        DefaultTemporalGraphView documentAware = new DefaultTemporalGraphView(projections, assertions, documents);
        save(WS, edgeIdOf("rel", "A", "B"), "rel", "A", "B",
            List.of(window("2023-01-01", "2025-01-01")), false, TimeKind.STATE, 1);
        assertions.append(baseAssertion("a1", "rel", Directionality.DIRECTED, "A", "B",
            "2023-01-01", "2025-01-01", RECORDED)
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .sourceDocumentId("doc-1")
            .build());

        TemporalQuerySpec extended = TemporalQuerySpec.builder()
            .asOf(Instant.parse("2026-06-01T00:00:00Z"))
            .build();
        TemporalGraphView.EdgeTemporalView edge = documentAware
            .neighbors(WS, "A", Direction.OUT, null, extended, 10, null)
            .edges().get(0);
        assertThat(edge.assertionIds()).containsExactly("a1");
        assertThat(edge.validityWindows()).containsExactly(window("2023-01-01", "2029-01-01"));

        TemporalQuerySpec afterEnd = TemporalQuerySpec.builder()
            .asOf(Instant.parse("2030-01-01T00:00:00Z"))
            .build();
        assertThat(documentAware.neighbors(WS, "A", Direction.OUT, null, afterEnd, 10, null).edges()).isEmpty();
    }

    @Test
    void provisionOverrideExtendsBeyondTheDocumentWindow() {
        InMemoryDocumentValidityStore documents = new InMemoryDocumentValidityStore();
        documents.appendEvent(documentEvent(WS, "doc-1", "publish", DocumentEventType.PUBLISH,
            "2020-01-01", "2021-01-01", "2019-01-01"));
        documents.appendEvent(provisionOverrideEvent(WS, "doc-1", "override", DocumentEventType.AMEND,
            "art-1", "2022-01-01", "2023-01-01", "2022-01-02"));
        DefaultTemporalGraphView documentAware = new DefaultTemporalGraphView(projections, assertions, documents);
        save(WS, edgeIdOf("covers", "A", "B"), "covers", "A", "B",
            List.of(window("2020-01-01", "2021-01-01")), false, TimeKind.STATE, 1);
        assertions.append(baseAssertion("a1", "covers", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2021-01-01", RECORDED)
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .sourceDocumentId("doc-1")
            .sourceProvisionId("art-1")
            .build());

        TemporalQuerySpec covered = TemporalQuerySpec.builder()
            .asOf(Instant.parse("2022-06-01T00:00:00Z"))
            .build();
        TemporalGraphView.EdgeTemporalView edge = documentAware
            .neighbors(WS, "A", Direction.OUT, null, covered, 10, null)
            .edges().get(0);
        assertThat(edge.validityWindows()).containsExactly(window("2022-01-01", "2023-01-01"));

        TemporalQuerySpec outside = TemporalQuerySpec.builder()
            .asOf(Instant.parse("2023-06-01T00:00:00Z"))
            .build();
        assertThat(documentAware.neighbors(WS, "A", Direction.OUT, null, outside, 10, null).edges()).isEmpty();
    }

    @Test
    void provisionOverrideAppliesWhenTheDocumentWindowIsUnknown() {
        InMemoryDocumentValidityStore documents = new InMemoryDocumentValidityStore();
        documents.upsert(documentMetadata("doc-1", DocumentType.POLICY, "family-hf", "topic-1"));
        documents.appendEvent(provisionOverrideEvent(WS, "doc-1", "override", DocumentEventType.AMEND,
            "art-1", "2022-01-01", "2023-01-01", "2022-01-02"));
        DefaultTemporalGraphView documentAware = new DefaultTemporalGraphView(projections, assertions, documents);
        save(WS, edgeIdOf("covers", "A", "B"), "covers", "A", "B",
            List.of(window("2020-01-01", "2021-01-01")), false, TimeKind.STATE, 1);
        assertions.append(baseAssertion("a1", "covers", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2021-01-01", RECORDED)
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .sourceDocumentId("doc-1")
            .sourceProvisionId("art-1")
            .build());

        TemporalQuerySpec covered = TemporalQuerySpec.builder()
            .asOf(Instant.parse("2022-06-01T00:00:00Z"))
            .build();
        TemporalGraphView.EdgeTemporalView edge = documentAware
            .neighbors(WS, "A", Direction.OUT, null, covered, 10, null)
            .edges().get(0);
        assertThat(edge.validityWindows()).containsExactly(window("2022-01-01", "2023-01-01"));

        TemporalQuerySpec capturedOnly = TemporalQuerySpec.builder()
            .asOf(Instant.parse("2020-06-01T00:00:00Z"))
            .build();
        assertThat(documentAware.neighbors(WS, "A", Direction.OUT, null, capturedOnly, 10, null).edges())
            .isEmpty();
    }

    @Test
    void auditOnlyEdgesAreDiscoverableThroughAdjacencyAndTraversal() {
        assertions.append(baseAssertion("a1", "works_for", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2030-01-01", RECORDED)
            .status(AssertionStatus.RETRACTED)
            .retractedAt(Instant.parse("2025-01-01T00:00:00Z"))
            .endReason(EndReason.RETRACTION)
            .build());
        TemporalQuerySpec audited = TemporalQuerySpec.builder().includeSuperseded(true).build();

        TemporalGraphView.NeighborPage page = view.neighbors(WS, "A", Direction.OUT, null, audited, 10, null);
        assertThat(page.edges()).extracting(TemporalGraphView.EdgeTemporalView::edgeId)
            .containsExactly(edgeIdOf("works_for", "A", "B"));
        assertThat(page.edges().get(0).status()).isEqualTo(EdgeStatus.INACTIVE);
        assertThat(view.degree(WS, "A", Direction.OUT, audited)).isEqualTo(1);
        assertThat(view.expand(WS, List.of("A"), 1, audited, 10).paths()).containsExactly(List.of("A", "B"));

        assertThat(view.neighbors(WS, "A", Direction.OUT, null, TemporalQuerySpec.current(), 10, null).edges())
            .isEmpty();
    }

    @Test
    void clockFreezesAssertionVisibilityForCurrentReads() {
        Instant clockAt = Instant.parse("2024-06-01T00:00:00Z");
        DefaultTemporalGraphView fixed = new DefaultTemporalGraphView(projections, assertions, null, () -> clockAt);
        String edgeId = edgeIdOf("works_for", "A", "B");
        save(WS, edgeId, "works_for", "A", "B", List.of(window("2020-01-01", "2030-01-01")),
            false, TimeKind.STATE, 1);
        assertions.append(baseAssertion("a1", "works_for", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2030-01-01", RECORDED).build());
        assertions.markRetracted(WS, "a1", Instant.parse("2024-07-01T00:00:00Z"), "operator");

        assertThat(fixed.neighbors(WS, "A", Direction.OUT, null, TemporalQuerySpec.current(), 10, null).edges())
            .hasSize(1);
        assertThat(fixed.edgeView(WS, edgeId, TemporalQuerySpec.current())).isPresent();
    }

    @Test
    void clockFreezesDocumentVisibilityForCurrentReads() {
        Instant clockAt = Instant.parse("2024-06-01T00:00:00Z");
        InMemoryDocumentValidityStore documents = new InMemoryDocumentValidityStore();
        documents.appendEvent(documentEvent(WS, "doc-1", "publish", DocumentEventType.PUBLISH,
            "2020-01-01", null, "2019-01-01"));
        documents.appendEvent(documentEvent(WS, "doc-1", "repeal", DocumentEventType.REPEAL,
            "2024-05-01", null, "2024-07-01"));
        DefaultTemporalGraphView fixed = new DefaultTemporalGraphView(
            projections, assertions, documents, () -> clockAt
        );
        save(WS, edgeIdOf("rel", "A", "B"), "rel", "A", "B",
            List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 1);
        assertions.append(baseAssertion("a1", "rel", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2030-01-01", RECORDED)
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .sourceDocumentId("doc-1")
            .build());

        assertThat(fixed.neighbors(WS, "A", Direction.OUT, null, TemporalQuerySpec.current(), 10, null).edges())
            .hasSize(1);
    }

    @Test
    void repealedPointQueriesReturnDocumentEdgesEndedByThatPoint() {
        InMemoryDocumentValidityStore documents = new InMemoryDocumentValidityStore();
        documents.appendEvent(documentEvent(WS, "doc-1", "publish", DocumentEventType.PUBLISH,
            "2020-01-01", null, "2019-01-01"));
        documents.appendEvent(documentEvent(WS, "doc-1", "repeal", DocumentEventType.REPEAL,
            "2024-07-01", null, "2024-06-01"));
        DefaultTemporalGraphView documentAware = new DefaultTemporalGraphView(projections, assertions, documents);
        save(WS, edgeIdOf("applies_in", "A", "B"), "applies_in", "A", "B",
            List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 1);
        assertions.append(baseAssertion("a1", "applies_in", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2030-01-01", RECORDED)
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .sourceDocumentId("doc-1")
            .build());

        TemporalQuerySpec beforeRepeal = TemporalQuerySpec.builder()
            .asOf(Instant.parse("2024-06-01T00:00:00Z"))
            .documentStatusFilter(DocumentStatusFilter.REPEALED)
            .build();
        assertThat(documentAware.neighbors(WS, "A", Direction.OUT, null, beforeRepeal, 10, null).edges())
            .isEmpty();

        TemporalQuerySpec afterRepeal = TemporalQuerySpec.builder()
            .asOf(Instant.parse("2024-08-01T00:00:00Z"))
            .documentStatusFilter(DocumentStatusFilter.REPEALED)
            .build();
        assertThat(documentAware.neighbors(WS, "A", Direction.OUT, null, afterRepeal, 10, null).edges())
            .extracting(TemporalGraphView.EdgeTemporalView::assertionIds)
            .containsExactly(List.of("a1"));
    }

    @Test
    void repealedRangeKeepsDocumentEdgesEffectiveEarlierInTheRange() {
        InMemoryDocumentValidityStore documents = new InMemoryDocumentValidityStore();
        documents.appendEvent(documentEvent(WS, "doc-1", "publish", DocumentEventType.PUBLISH,
            "2020-01-01", null, "2019-01-01"));
        documents.appendEvent(documentEvent(WS, "doc-1", "repeal", DocumentEventType.REPEAL,
            "2024-07-01", null, "2024-06-01"));
        DefaultTemporalGraphView documentAware = new DefaultTemporalGraphView(projections, assertions, documents);
        save(WS, edgeIdOf("applies_in", "A", "B"), "applies_in", "A", "B",
            List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 1);
        assertions.append(baseAssertion("a1", "applies_in", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2030-01-01", RECORDED)
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .sourceDocumentId("doc-1")
            .build());

        TemporalQuerySpec range = TemporalQuerySpec.builder()
            .from(Instant.parse("2024-01-01T00:00:00Z"))
            .to(Instant.parse("2025-01-01T00:00:00Z"))
            .documentStatusFilter(DocumentStatusFilter.REPEALED)
            .build();
        assertThat(documentAware.neighbors(WS, "A", Direction.OUT, null, range, 10, null).edges())
            .extracting(TemporalGraphView.EdgeTemporalView::assertionIds)
            .containsExactly(List.of("a1"));

        TemporalQuerySpec outside = TemporalQuerySpec.builder()
            .from(Instant.parse("2019-01-01T00:00:00Z"))
            .to(Instant.parse("2020-01-01T00:00:00Z"))
            .documentStatusFilter(DocumentStatusFilter.REPEALED)
            .build();
        assertThat(documentAware.neighbors(WS, "A", Direction.OUT, null, outside, 10, null).edges()).isEmpty();
    }

    @Test
    void implicitCurrentRepealedIgnoresEndingsAfterTheRequestTime() {
        Instant clockAt = Instant.parse("2024-06-01T00:00:00Z");
        InMemoryDocumentValidityStore documents = new InMemoryDocumentValidityStore();
        documents.appendEvent(documentEvent(WS, "doc-past", "past-publish", DocumentEventType.PUBLISH,
            "2020-01-01", null, "2019-01-01"));
        documents.appendEvent(documentEvent(WS, "doc-past", "past-repeal", DocumentEventType.REPEAL,
            "2023-01-01", null, "2024-02-01"));
        documents.appendEvent(documentEvent(WS, "doc-future", "future-publish", DocumentEventType.PUBLISH,
            "2020-01-01", "2023-01-01", "2019-01-01"));
        documents.appendEvent(documentEvent(WS, "doc-future", "future-repeal", DocumentEventType.REPEAL,
            "2026-01-01", null, "2024-02-01"));
        DefaultTemporalGraphView fixed = new DefaultTemporalGraphView(
            projections, assertions, documents, () -> clockAt
        );
        save(WS, edgeIdOf("applies_in", "A", "B"), "applies_in", "A", "B",
            List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 1);
        save(WS, edgeIdOf("applies_in", "A", "C"), "applies_in", "A", "C",
            List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 2);
        assertions.append(baseAssertion("a1", "applies_in", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2030-01-01", RECORDED)
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .sourceDocumentId("doc-past")
            .build());
        assertions.append(baseAssertion("a2", "applies_in", Directionality.DIRECTED, "A", "C",
            "2020-01-01", "2030-01-01", RECORDED)
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .sourceDocumentId("doc-future")
            .build());

        TemporalQuerySpec repealed = TemporalQuerySpec.builder()
            .documentStatusFilter(DocumentStatusFilter.REPEALED)
            .build();
        assertThat(fixed.neighbors(WS, "A", Direction.OUT, null, repealed, 10, null).edges())
            .extracting(TemporalGraphView.EdgeTemporalView::assertionIds)
            .containsExactly(List.of("a1"));
    }

    @Test
    void expandReportsIncompleteWhenDocumentEligibilityScanIsTruncated() {
        InMemoryDocumentValidityStore documents = new InMemoryDocumentValidityStore();
        documents.upsert(documentMetadata("doc-policy", DocumentType.POLICY, "family-hf", "公积金提取"));
        documents.appendEvent(documentEvent(WS, "doc-policy", "publish", DocumentEventType.PUBLISH,
            "2020-01-01", null, "2019-01-01"));
        DefaultTemporalGraphView capped = new DefaultTemporalGraphView(
            projections, assertions, new IncompleteDocumentStore(documents)
        );
        save(WS, edgeIdOf("applies_in", "A", "B"), "applies_in", "A", "B",
            List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 1);
        assertions.append(baseAssertion("p1", "applies_in", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2030-01-01", RECORDED)
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .sourceDocumentId("doc-policy")
            .build());

        TemporalQuerySpec byType = TemporalQuerySpec.builder()
            .documentTypes(Set.of(DocumentType.POLICY))
            .documentStatusFilter(DocumentStatusFilter.ANY)
            .build();
        TemporalGraphView.PathPage page = capped.expand(WS, List.of("A"), 1, byType, 10);
        assertThat(page.paths()).containsExactly(List.of("A", "B"));
        assertThat(page.complete()).isFalse();
    }

    @Test
    void expandReportsIncompleteWhenDocumentPaginationCannotContinue() {
        InMemoryDocumentValidityStore documents = new InMemoryDocumentValidityStore();
        documents.upsert(documentMetadata("doc-policy", DocumentType.POLICY, "family-hf", "公积金提取"));
        documents.appendEvent(documentEvent(WS, "doc-policy", "publish", DocumentEventType.PUBLISH,
            "2020-01-01", null, "2019-01-01"));
        DefaultTemporalGraphView capped = new DefaultTemporalGraphView(
            projections, assertions, new IncompleteDocumentStore(documents, true)
        );
        save(WS, edgeIdOf("applies_in", "A", "B"), "applies_in", "A", "B",
            List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 1);
        assertions.append(baseAssertion("p1", "applies_in", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2030-01-01", RECORDED)
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .sourceDocumentId("doc-policy")
            .build());

        TemporalQuerySpec byType = TemporalQuerySpec.builder()
            .documentTypes(Set.of(DocumentType.POLICY))
            .documentStatusFilter(DocumentStatusFilter.ANY)
            .build();
        TemporalGraphView.PathPage page = capped.expand(WS, List.of("A"), 1, byType, 10);
        assertThat(page.paths()).containsExactly(List.of("A", "B"));
        assertThat(page.complete()).isFalse();
    }

    @Test
    void expandReportsIncompleteWhenAdjacentAssertionsCannotPageFurther() {
        for (CursorFault fault : CursorFault.values()) {
            InMemoryAssertionStore stuck = new StuckAssertionStore(fault, true, false);
            stuck.append(assertion("a1", "reports_to", "A", "B",
                "2020-01-01", "2030-01-01", RECORDED, null));
            DefaultTemporalGraphView capped = new DefaultTemporalGraphView(projections, stuck);

            TemporalQuerySpec historical = TemporalQuerySpec.builder().knownAsOf(RECORDED).build();
            TemporalGraphView.PathPage page = capped.expand(WS, List.of("A"), 1, historical, 10);

            assertThat(page.paths()).as("fault=%s", fault).containsExactly(List.of("A", "B"));
            assertThat(page.complete()).as("fault=%s", fault).isFalse();
        }
    }

    @Test
    void expandReportsIncompleteWhenEdgeAssertionsCannotPageFurther() {
        save(WS, edgeIdOf("reports_to", "A", "B"), "reports_to", "A", "B",
            List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 1);
        for (CursorFault fault : CursorFault.values()) {
            InMemoryAssertionStore stuck = new StuckAssertionStore(fault, false, true);
            stuck.append(assertion("a1", "reports_to", "A", "B",
                "2020-01-01", "2030-01-01", RECORDED, null));
            DefaultTemporalGraphView capped = new DefaultTemporalGraphView(projections, stuck);

            TemporalQuerySpec currentState = TemporalQuerySpec.builder()
                .asOf(Instant.parse("2024-06-01T00:00:00Z"))
                .build();
            TemporalGraphView.PathPage page = capped.expand(WS, List.of("A"), 1, currentState, 10);

            assertThat(page.paths()).as("fault=%s", fault).containsExactly(List.of("A", "B"));
            assertThat(page.complete()).as("fault=%s", fault).isFalse();
        }
    }

    @Test
    void publicReadsFailInsteadOfReturningIncompleteScans() {
        save(WS, edgeIdOf("reports_to", "A", "B"), "reports_to", "A", "B",
            List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 1);
        InMemoryAssertionStore stuck = new StuckAssertionStore(CursorFault.CYCLING_CURSOR, true, true);
        stuck.append(assertion("a1", "reports_to", "A", "B",
            "2020-01-01", "2030-01-01", RECORDED, null));
        DefaultTemporalGraphView capped = new DefaultTemporalGraphView(projections, stuck);

        TemporalQuerySpec historical = TemporalQuerySpec.builder().knownAsOf(RECORDED).build();
        assertThatThrownBy(() -> capped.neighbors(WS, "A", Direction.OUT, null, historical, 10, null))
            .isInstanceOfSatisfying(TemporalValidationException.class,
                ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.TEMPORAL_SCAN_INCOMPLETE));

        TemporalQuerySpec currentState = TemporalQuerySpec.builder()
            .asOf(Instant.parse("2024-06-01T00:00:00Z"))
            .build();
        assertThatThrownBy(() -> capped.degree(WS, "A", Direction.OUT, currentState))
            .isInstanceOfSatisfying(TemporalValidationException.class,
                ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.TEMPORAL_SCAN_INCOMPLETE));
        assertThatThrownBy(() -> capped.edgeView(WS, edgeIdOf("reports_to", "A", "B"), currentState))
            .isInstanceOfSatisfying(TemporalValidationException.class,
                ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.TEMPORAL_SCAN_INCOMPLETE));
    }

    @Test
    void expandReportsIncompleteWhenDocumentPaginationCycles() {
        InMemoryDocumentValidityStore documents = new InMemoryDocumentValidityStore();
        documents.upsert(documentMetadata("doc-policy", DocumentType.POLICY, "family-hf", "公积金提取"));
        documents.appendEvent(documentEvent(WS, "doc-policy", "publish", DocumentEventType.PUBLISH,
            "2020-01-01", null, "2019-01-01"));
        DefaultTemporalGraphView cycling = new DefaultTemporalGraphView(
            projections, assertions, new IncompleteDocumentStore(documents, false, true)
        );
        save(WS, edgeIdOf("applies_in", "A", "B"), "applies_in", "A", "B",
            List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 1);
        assertions.append(baseAssertion("p1", "applies_in", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2030-01-01", RECORDED)
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .sourceDocumentId("doc-policy")
            .build());

        TemporalQuerySpec byType = TemporalQuerySpec.builder()
            .documentTypes(Set.of(DocumentType.POLICY))
            .documentStatusFilter(DocumentStatusFilter.ANY)
            .build();
        TemporalGraphView.PathPage page = cycling.expand(WS, List.of("A"), 1, byType, 10);
        assertThat(page.paths()).containsExactly(List.of("A", "B"));
        assertThat(page.complete()).isFalse();
    }

    @Test
    void edgeViewFailsWhenDocumentEligibilityScanCannotFinish() {
        InMemoryDocumentValidityStore documents = new InMemoryDocumentValidityStore();
        documents.upsert(documentMetadata("doc-policy", DocumentType.POLICY, "family-hf", "公积金提取"));
        documents.appendEvent(documentEvent(WS, "doc-policy", "publish", DocumentEventType.PUBLISH,
            "2020-01-01", null, "2019-01-01"));
        DefaultTemporalGraphView capped = new DefaultTemporalGraphView(
            projections, assertions, new IncompleteDocumentStore(documents, false, true)
        );
        assertions.append(baseAssertion("p1", "applies_in", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2030-01-01", RECORDED)
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .sourceDocumentId("doc-policy")
            .build());

        TemporalQuerySpec byType = TemporalQuerySpec.builder()
            .documentTypes(Set.of(DocumentType.POLICY))
            .documentStatusFilter(DocumentStatusFilter.ANY)
            .build();

        assertThatThrownBy(() -> capped.edgeView(WS, edgeIdOf("applies_in", "A", "B"), byType))
            .isInstanceOfSatisfying(TemporalValidationException.class,
                ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.TEMPORAL_SCAN_INCOMPLETE));
    }

    @Test
    void edgeViewFailsWhenLifecycleEventScanCannotFinish() {
        InMemoryDocumentValidityStore documents = new InMemoryDocumentValidityStore();
        documents.appendEvent(documentEvent(WS, "doc-policy", "publish", DocumentEventType.PUBLISH,
            "2020-01-01", null, "2019-01-01"));
        DefaultTemporalGraphView capped = new DefaultTemporalGraphView(
            projections, assertions, new IncompleteDocumentStore(documents, false, false, true)
        );
        assertions.append(baseAssertion("p1", "applies_in", Directionality.DIRECTED, "A", "B",
            "2020-01-01", "2030-01-01", RECORDED)
            .validitySource(ValiditySource.DOCUMENT_ONLY)
            .sourceDocumentId("doc-policy")
            .build());

        TemporalQuerySpec repealedRange = TemporalQuerySpec.builder()
            .from(Instant.parse("2024-01-01T00:00:00Z"))
            .to(Instant.parse("2025-01-01T00:00:00Z"))
            .documentStatusFilter(DocumentStatusFilter.REPEALED)
            .build();

        assertThatThrownBy(() -> capped.edgeView(WS, edgeIdOf("applies_in", "A", "B"), repealedRange))
            .isInstanceOfSatisfying(TemporalValidationException.class,
                ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.TEMPORAL_SCAN_INCOMPLETE));
    }

    @Test
    void publicOperationsCaptureTheQueryInstantExactlyOnce() {
        save(WS, "e1", "rel", "A", "B", List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 1);
        save(WS, "e2", "rel", "B", "C", List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 2);
        AtomicInteger reads = new AtomicInteger();
        DefaultTemporalGraphView clocked = new DefaultTemporalGraphView(projections, assertions, null, () -> {
            reads.incrementAndGet();
            return Instant.parse("2026-10-24T00:00:00Z");
        });
        TemporalQuerySpec spec = TemporalQuerySpec.builder()
            .asOf(Instant.parse("2026-06-01T00:00:00Z"))
            .build();

        reads.set(0);
        assertThat(clocked.neighbors(WS, "A", Direction.OUT, null, spec, 10, null).edges()).hasSize(1);
        assertThat(reads).hasValue(1);

        reads.set(0);
        assertThat(clocked.degree(WS, "A", Direction.OUT, spec)).isEqualTo(1);
        assertThat(reads).hasValue(1);

        reads.set(0);
        assertThat(clocked.expand(WS, List.of("A"), 2, spec, 10).paths()).contains(List.of("A", "B", "C"));
        assertThat(reads).hasValue(1);

        reads.set(0);
        assertThat(clocked.edgeView(WS, "e1", spec)).isPresent();
        assertThat(reads).hasValue(1);
    }

    @Test
    void outboxObligationHidesACleanEdgeFromAViewWithoutTheProjectorBarrier() {
        InMemoryRelationProjectionStore store = singleWriterStore();
        store.save(projection(
            WS, "e1", "rel", "A", "B", List.of(window("2020-01-01", "2030-01-01")),
            false, TimeKind.STATE, 1, EdgeStatus.ACTIVE
        ));
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> RECORDED);
        outbox.enqueue(projectionEvent(WS, "ev-1", "e1"));
        assertThat(outbox.markProjectionUncertain(WS, "ev-1")).isTrue();
        // No barrier: the reader only knows about the projector's durable state.
        DefaultTemporalGraphView reader = new DefaultTemporalGraphView(
            store, assertions, null, () -> RECORDED, null, outbox
        );

        assertThat(reader.edgeView(WS, "e1", TemporalQuerySpec.none())).isEmpty();
        assertThat(reader.neighbors(WS, "A", Direction.OUT, null, TemporalQuerySpec.none(), 10, null).edges())
            .isEmpty();
        assertThat(reader.degree(WS, "A", Direction.OUT, TemporalQuerySpec.none())).isZero();

        assertThat(outbox.clearProjectionUncertain(WS, "e1")).isTrue();
        assertThat(reader.edgeView(WS, "e1", TemporalQuerySpec.none())).isPresent();
        assertThat(reader.neighbors(WS, "A", Direction.OUT, null, TemporalQuerySpec.none(), 10, null).edges())
            .extracting(TemporalGraphView.EdgeTemporalView::edgeId)
            .containsExactly("e1");
    }

    @Test
    void projectionOnlyFallbackDoesNotReAddAnEdgeUnderAnOutboxObligation() {
        InMemoryRelationProjectionStore store = singleWriterStore();
        store.save(projection(
            WS, "e1", "rel", "A", "B", List.of(window("2020-01-01", "2030-01-01")),
            false, TimeKind.STATE, 1, EdgeStatus.ACTIVE
        ));
        store.save(projection(
            WS, "e2", "rel", "A", "C", List.of(window("2020-01-01", "2030-01-01")),
            false, TimeKind.STATE, 2, EdgeStatus.ACTIVE
        ));
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> RECORDED);
        outbox.enqueue(projectionEvent(WS, "ev-1", "e1"));
        assertThat(outbox.markProjectionUncertain(WS, "ev-1")).isTrue();
        // An unrelated incident forces the workspace onto the assertion layer, whose merge step
        // re-adds projection-only edges; the obligation must survive that reintroduction.
        store.recordProjectionIncident(WS, "e3", ProjectionIncident.Reason.LEASE_LOST, 0L, 0L, RECORDED);
        DefaultTemporalGraphView reader = new DefaultTemporalGraphView(
            store, assertions, null, () -> RECORDED, null, outbox
        );

        assertThat(reader.neighbors(WS, "A", Direction.OUT, null, TemporalQuerySpec.none(), 10, null).edges())
            .extracting(TemporalGraphView.EdgeTemporalView::edgeId)
            .containsExactly("e2");

        assertThat(outbox.clearProjectionUncertain(WS, "e1")).isTrue();
        assertThat(reader.neighbors(WS, "A", Direction.OUT, null, TemporalQuerySpec.none(), 10, null).edges())
            .extracting(TemporalGraphView.EdgeTemporalView::edgeId)
            .containsExactly("e1", "e2");
    }

    @Test
    void outboxObligationIsIgnoredByStoresThatDoNotRequireASingleWriter() {
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> RECORDED);
        outbox.enqueue(projectionEvent(WS, "ev-1", "e1"));
        assertThat(outbox.markProjectionUncertain(WS, "ev-1")).isTrue();
        save(WS, "e1", "rel", "A", "B", List.of(window("2020-01-01", "2030-01-01")), false, TimeKind.STATE, 1);
        DefaultTemporalGraphView reader = new DefaultTemporalGraphView(
            projections, assertions, null, () -> RECORDED, null, outbox
        );

        assertThat(reader.edgeView(WS, "e1", TemporalQuerySpec.none())).isPresent();
        assertThat(reader.neighbors(WS, "A", Direction.OUT, null, TemporalQuerySpec.none(), 10, null).edges())
            .extracting(TemporalGraphView.EdgeTemporalView::edgeId)
            .containsExactly("e1");
    }

    @Test
    void bulkReadsCollectTheQuarantineSetAfterThePayloadBatch() {
        InMemoryRelationProjectionStore delegate = singleWriterStore();
        delegate.save(projection(
            WS, "e1", "rel", "A", "B", List.of(window("2020-01-01", "2030-01-01")),
            false, TimeKind.STATE, 1, EdgeStatus.ACTIVE
        ));
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> RECORDED);
        outbox.enqueue(projectionEvent(WS, "ev-1", "e1"));
        // The writer records its obligation while the reader is scanning the payload batch. The
        // rows the scan returns already contain the payload, so a blocked set captured beforehand
        // would miss the obligation and serve the untrusted edge.
        ObligationRacingStore racing = new ObligationRacingStore(
            delegate, () -> outbox.markProjectionUncertain(WS, "ev-1")
        );
        DefaultTemporalGraphView reader = new DefaultTemporalGraphView(
            racing, assertions, null, () -> RECORDED, null, outbox
        );

        assertThat(reader.neighbors(WS, "A", Direction.OUT, null, TemporalQuerySpec.none(), 10, null).edges())
            .isEmpty();
        assertThat(reader.degree(WS, "A", Direction.OUT, TemporalQuerySpec.none())).isZero();
        assertThat(racing.fired()).isTrue();
        assertThat(outbox.unsettledProjectionEdges(WS)).containsExactly("e1");
    }

    @Test
    void edgeViewDoesNotServeAPayloadCapturedBeforeAVerifiedRecovery() {
        InMemoryRelationProjectionStore delegate = singleWriterStore();
        delegate.save(projection(
            WS, "e1", "stale", "A", "B", List.of(window("2020-01-01", "2030-01-01")),
            false, TimeKind.STATE, 1, EdgeStatus.ACTIVE
        ));
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> RECORDED);
        outbox.enqueue(projectionEvent(WS, "ev-1", "e1"));
        assertThat(outbox.markProjectionUncertain(WS, "ev-1")).isTrue();
        DefaultTemporalGraphView reader = new DefaultTemporalGraphView(
            recoveringStore(delegate, outbox, "e1"), assertions, null, () -> RECORDED, null, outbox
        );

        assertThat(reader.edgeView(WS, "e1", TemporalQuerySpec.none())
            .map(TemporalGraphView.EdgeTemporalView::relationType))
            .contains("rebuilt");
    }

    @Test
    void bulkReadsDoNotServePayloadsCapturedBeforeAVerifiedRecovery() {
        InMemoryRelationProjectionStore delegate = singleWriterStore();
        delegate.save(projection(
            WS, "e1", "stale", "A", "B", List.of(window("2020-01-01", "2030-01-01")),
            false, TimeKind.STATE, 1, EdgeStatus.ACTIVE
        ));
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> RECORDED);
        outbox.enqueue(projectionEvent(WS, "ev-1", "e1"));
        assertThat(outbox.markProjectionUncertain(WS, "ev-1")).isTrue();
        DefaultTemporalGraphView reader = new DefaultTemporalGraphView(
            recoveringStore(delegate, outbox, "e1"), assertions, null, () -> RECORDED, null, outbox
        );

        assertThat(reader.neighbors(WS, "A", Direction.OUT, null, TemporalQuerySpec.none(), 10, null).edges())
            .extracting(TemporalGraphView.EdgeTemporalView::relationType)
            .containsExactly("rebuilt");
    }

    @Test
    void edgeViewDetectsAFullQuarantineCycleInsideOnePayloadRead() {
        InMemoryRelationProjectionStore delegate = singleWriterStore();
        delegate.save(projection(
            WS, "e1", "stale", "A", "B", List.of(window("2020-01-01", "2030-01-01")),
            false, TimeKind.STATE, 1, EdgeStatus.ACTIVE
        ));
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> RECORDED);
        outbox.enqueue(projectionEvent(WS, "ev-1", "e1"));
        assertThat(outbox.markProjectionUncertain(WS, "ev-1")).isTrue();
        DefaultTemporalGraphView reader = new DefaultTemporalGraphView(
            quarantineCycleStore(delegate, outbox, "e1"), assertions, null, () -> RECORDED, null, outbox
        );

        // The whole quarantine starts and ends inside the read window, so both the blocked set and
        // the obligation observe a clean workspace before and after. Only a durable revision that
        // moves on admission and clear can prove the captured payload was never validated.
        assertThat(reader.edgeView(WS, "e1", TemporalQuerySpec.none())
            .map(TemporalGraphView.EdgeTemporalView::relationType))
            .contains("rebuilt");
        assertThat(outbox.unsettledProjectionEdges(WS)).isEmpty();
    }

    @Test
    void bulkReadsDetectAFullQuarantineCycleInsideOnePayloadRead() {
        InMemoryRelationProjectionStore delegate = singleWriterStore();
        delegate.save(projection(
            WS, "e1", "stale", "A", "B", List.of(window("2020-01-01", "2030-01-01")),
            false, TimeKind.STATE, 1, EdgeStatus.ACTIVE
        ));
        InMemoryRelationProjectionOutbox outbox = new InMemoryRelationProjectionOutbox(() -> RECORDED);
        outbox.enqueue(projectionEvent(WS, "ev-1", "e1"));
        assertThat(outbox.markProjectionUncertain(WS, "ev-1")).isTrue();
        DefaultTemporalGraphView reader = new DefaultTemporalGraphView(
            quarantineCycleStore(delegate, outbox, "e1"), assertions, null, () -> RECORDED, null, outbox
        );

        assertThat(reader.neighbors(WS, "A", Direction.OUT, null, TemporalQuerySpec.none(), 10, null).edges())
            .extracting(TemporalGraphView.EdgeTemporalView::relationType)
            .containsExactly("rebuilt");
        assertThat(reader.degree(WS, "A", Direction.OUT, TemporalQuerySpec.none())).isEqualTo(1);
    }

    /**
     * Admits an obligation, records the incident, writes the rebuilt payload and clears both inside
     * the read window. No quarantine state survives, so the payload and blocked sets alone cannot
     * reveal that the captured rows were never validated.
     */
    private static ObligationRacingStore quarantineCycleStore(
        InMemoryRelationProjectionStore delegate,
        InMemoryRelationProjectionOutbox outbox,
        String edgeId
    ) {
        AtomicBoolean cycled = new AtomicBoolean();
        return new ObligationRacingStore(delegate, () -> {
            if (!cycled.compareAndSet(false, true)) {
                return;
            }
            delegate.recordProjectionIncident(
                WS, edgeId, ProjectionIncident.Reason.LEASE_LOST, 0L, 0L, RECORDED);
            delegate.save(projection(
                WS, edgeId, "rebuilt", "A", "B", List.of(window("2020-01-01", "2030-01-01")),
                false, TimeKind.STATE, 2, EdgeStatus.ACTIVE
            ));
            delegate.clearProjectionIncident(
                WS, edgeId, delegate.projectionIncidents(WS).get(0));
            outbox.clearProjectionUncertain(WS, edgeId);
        });
    }

    /**
     * Simulates a verified recovery that completes right after the reader captured the stale
     * payload: the rebuilt payload is written and the durable obligation is cleared.
     */
    private static ObligationRacingStore recoveringStore(
        InMemoryRelationProjectionStore delegate,
        InMemoryRelationProjectionOutbox outbox,
        String edgeId
    ) {
        AtomicBoolean recovered = new AtomicBoolean();
        return new ObligationRacingStore(delegate, () -> {
            if (!recovered.compareAndSet(false, true)) {
                return;
            }
            delegate.save(projection(
                WS, edgeId, "rebuilt", "A", "B", List.of(window("2020-01-01", "2030-01-01")),
                false, TimeKind.STATE, 2, EdgeStatus.ACTIVE
            ));
            outbox.clearProjectionUncertain(WS, edgeId);
        });
    }

    private static InMemoryRelationProjectionStore singleWriterStore() {
        return new InMemoryRelationProjectionStore(
            ProjectionCapability.levelC("test-c", "single writer without conditional writes")
        );
    }

    private static ProjectionEvent projectionEvent(String workspaceId, String eventId, String edgeId) {
        return new ProjectionEvent(
            workspaceId, eventId, edgeId, "assertion-" + eventId, "fact-" + eventId,
            ProjectionEvent.UPSERT, "key-" + eventId, 1L, 1L, 0, null, 0L, 0L, null, false
        );
    }

    private static RelationAssertion.Builder baseAssertion(
        String id,
        String relationType,
        Directionality directionality,
        String src,
        String tgt,
        String from,
        String to,
        Instant recordedAt
    ) {
        List<AssertionParticipant> participants = List.of(
            new AssertionParticipant(AssertionParticipant.SUBJECT, src, 0, "Entity"),
            new AssertionParticipant(AssertionParticipant.OBJECT, tgt, 0, "Entity")
        );
        RelationAssertion.Builder builder = RelationAssertion.builder()
            .assertionId(id)
            .factId(FactIdentity.factId(WS, relationType, directionality, participants))
            .idempotencyKey("idem-" + id)
            .workspaceId(WS)
            .ontologyVersion("ont-v1")
            .contractHash("contract-1")
            .relationType(relationType)
            .directionality(directionality)
            .participants(participants)
            .timeKind(TimeKind.STATE)
            .timePrecision(TimePrecision.DAY)
            .recordedAt(recordedAt)
            .status(AssertionStatus.ACTIVE)
            .confidence(0.9d);
        if (from != null) {
            builder.validFrom(Instant.parse(from + "T00:00:00Z"));
        }
        if (to != null) {
            builder.validTo(Instant.parse(to + "T00:00:00Z"));
        }
        return builder;
    }

    private static DocumentLifecycleEvent documentEvent(
        String workspaceId,
        String documentId,
        String eventId,
        DocumentEventType type,
        String effectiveAt,
        String effectiveTo,
        String recordedAt
    ) {
        return new DocumentLifecycleEvent(
            eventId,
            workspaceId,
            documentId,
            0L,
            "key-" + eventId,
            type,
            Instant.parse(effectiveAt + "T00:00:00Z"),
            effectiveTo == null ? null : Instant.parse(effectiveTo + "T00:00:00Z"),
            Instant.parse(recordedAt + "T00:00:00Z"),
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

    private static DocumentLifecycleEvent provisionEvent(
        String workspaceId,
        String documentId,
        String eventId,
        DocumentEventType type,
        String provisionId,
        String effectiveAt,
        String recordedAt
    ) {
        return new DocumentLifecycleEvent(
            eventId,
            workspaceId,
            documentId,
            0L,
            "key-" + eventId,
            type,
            Instant.parse(effectiveAt + "T00:00:00Z"),
            null,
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

    private static DocumentLifecycleEvent provisionOverrideEvent(
        String workspaceId,
        String documentId,
        String eventId,
        DocumentEventType type,
        String provisionId,
        String effectiveAt,
        String effectiveTo,
        String recordedAt
    ) {
        return new DocumentLifecycleEvent(
            eventId,
            workspaceId,
            documentId,
            0L,
            "key-" + eventId,
            type,
            Instant.parse(effectiveAt + "T00:00:00Z"),
            effectiveTo == null ? null : Instant.parse(effectiveTo + "T00:00:00Z"),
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

    private static DocumentValidity documentMetadata(
        String documentId,
        DocumentType type,
        String family,
        String topic
    ) {
        return new DocumentValidity(
            WS,
            documentId,
            family,
            topic,
            type,
            "title-" + documentId,
            "issuer",
            "常州",
            null,
            null,
            Instant.parse("2019-01-01T00:00:00Z"),
            List.of(),
            TimePrecision.DAY,
            "Asia/Shanghai",
            false,
            DocumentStatus.DRAFT,
            0L,
            null,
            null,
            List.of(),
            "chunk-" + documentId
        );
    }

    private void append(
        String id,
        String relationType,
        String src,
        String tgt,
        String from,
        String to
    ) {
        assertions.append(assertion(
            id, relationType, src, tgt, from, to, RECORDED, null
        ));
    }

    private static RelationAssertion assertion(
        String id,
        String relationType,
        String src,
        String tgt,
        String from,
        String to,
        Instant recordedAt,
        Instant supersededAt
    ) {
        return RelationAssertion.builder()
            .assertionId(id)
            .factId("fact-" + id)
            .idempotencyKey("idem-" + id)
            .workspaceId(WS)
            .ontologyVersion("ont-v1")
            .contractHash("contract-1")
            .relationType(relationType)
            .directionality(Directionality.DIRECTED)
            .addParticipant(new AssertionParticipant(AssertionParticipant.SUBJECT, src, 0, "Entity"))
            .addParticipant(new AssertionParticipant(AssertionParticipant.OBJECT, tgt, 0, "Entity"))
            .validFrom(Instant.parse(from + "T00:00:00Z"))
            .validTo(Instant.parse(to + "T00:00:00Z"))
            .timeKind(TimeKind.STATE)
            .timePrecision(TimePrecision.DAY)
            .recordedAt(recordedAt)
            .status(supersededAt == null ? AssertionStatus.ACTIVE : AssertionStatus.SUPERSEDED)
            .supersededAt(supersededAt)
            .confidence(0.9d)
            .build();
    }

    private void save(
        String workspaceId,
        String edgeId,
        String relationType,
        String src,
        String tgt,
        List<TimeInterval> windows,
        boolean timeUnknown,
        TimeKind timeKind,
        long version
    ) {
        projections.save(projection(
            workspaceId, edgeId, relationType, src, tgt, windows, timeUnknown, timeKind, version, EdgeStatus.ACTIVE
        ));
    }

    private static RelationEdgeProjection projection(
        String workspaceId,
        String edgeId,
        String relationType,
        String src,
        String tgt,
        List<TimeInterval> windows,
        boolean timeUnknown,
        TimeKind timeKind,
        long version,
        EdgeStatus status
    ) {
        return new RelationEdgeProjection(
            edgeId,
            workspaceId,
            relationType,
            Directionality.DIRECTED,
            src,
            tgt,
            windows,
            windows.isEmpty() ? null : windows.get(0).from(),
            windows.isEmpty() ? null : windows.get(0).to(),
            timeKind,
            Set.of(timeKind),
            TimePrecision.DAY,
            timeUnknown,
            status,
            List.of("assertion-" + edgeId),
            "ont-v1",
            "contract-1",
            0.9d,
            Map.of(),
            List.of(),
            null,
            null,
            1.0d,
            List.of(),
            List.of(),
            version,
            UPDATED
        );
    }

    private static TimeInterval window(String from, String to) {
        return new TimeInterval(
            Instant.parse(from + "T00:00:00Z"),
            Instant.parse(to + "T00:00:00Z"),
            TimePrecision.DAY
        );
    }

    private static String edgeIdOf(String relationType, String src, String tgt) {
        return FactIdentity.edgeId(WS, relationType, Directionality.DIRECTED, src, tgt);
    }

    /** Ways a backend can fail to offer a usable continuation cursor. */
    private enum CursorFault {
        NULL_CURSOR,
        REPEATED_CURSOR,
        CYCLING_CURSOR
    }

    /**
     * Inherits the real paging logic, but the selected scan always claims more rows while offering
     * no usable continuation.
     */
    private static final class StuckAssertionStore extends InMemoryAssertionStore {

        private final CursorFault fault;
        private final boolean stuckAdjacency;
        private final boolean stuckEdges;

        private StuckAssertionStore(CursorFault fault, boolean stuckAdjacency, boolean stuckEdges) {
            this.fault = fault;
            this.stuckAdjacency = stuckAdjacency;
            this.stuckEdges = stuckEdges;
        }

        @Override
        public synchronized AssertionPage findAdjacent(
            String workspaceId,
            String entityId,
            Direction direction,
            String relationType,
            AssertionQuery query,
            AssertionCursor cursor,
            int limit
        ) {
            AssertionPage page = super.findAdjacent(
                workspaceId, entityId, direction, relationType, query, cursor, limit
            );
            return stuckAdjacency ? stuck(page, cursor) : page;
        }

        @Override
        public synchronized AssertionPage findByEdge(
            String workspaceId,
            String edgeId,
            AssertionQuery query,
            AssertionCursor cursor,
            int limit
        ) {
            AssertionPage page = super.findByEdge(workspaceId, edgeId, query, cursor, limit);
            return stuckEdges ? stuck(page, cursor) : page;
        }

        private AssertionPage stuck(AssertionPage page, AssertionCursor cursor) {
            String current = cursor == null ? null : cursor.value();
            String next = switch (fault) {
                case NULL_CURSOR -> null;
                case REPEATED_CURSOR -> current == null ? "stuck-cursor" : current;
                case CYCLING_CURSOR -> "A".equals(current) ? "B" : "A";
            };
            return new AssertionPage(
                current == null ? page.items() : List.of(), next, true, page.totalIfKnown()
            );
        }
    }

    /** Delegates everything but reports workspace pages like a capped or stuck backend. */
    private static final class IncompleteDocumentStore implements DocumentValidityStore {

        private final InMemoryDocumentValidityStore delegate;
        private final boolean stuckCursor;
        private final boolean cycleCursor;
        private final boolean stuckEvents;

        private IncompleteDocumentStore(InMemoryDocumentValidityStore delegate) {
            this(delegate, false, false, false);
        }

        /** When stuck, the page claims completeness yet has more rows and no usable cursor. */
        private IncompleteDocumentStore(InMemoryDocumentValidityStore delegate, boolean stuckCursor) {
            this(delegate, stuckCursor, false, false);
        }

        /** When cycling, every page claims more rows and alternates between two cursors. */
        private IncompleteDocumentStore(
            InMemoryDocumentValidityStore delegate,
            boolean stuckCursor,
            boolean cycleCursor
        ) {
            this(delegate, stuckCursor, cycleCursor, false);
        }

        /** When stuckEvents, every event page repeats the same sequence forever. */
        private IncompleteDocumentStore(
            InMemoryDocumentValidityStore delegate,
            boolean stuckCursor,
            boolean cycleCursor,
            boolean stuckEvents
        ) {
            this.delegate = delegate;
            this.stuckCursor = stuckCursor;
            this.cycleCursor = cycleCursor;
            this.stuckEvents = stuckEvents;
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
            // Cycle cursors are opaque to the delegate, so it is always asked from the start.
            DocumentPage page = delegate.findByWorkspace(
                workspaceId, filter, knownAsOf, cycleCursor ? null : cursor, limit
            );
            if (cycleCursor) {
                return new DocumentPage(
                    page.items(), "cursor-a".equals(cursor) ? "cursor-b" : "cursor-a",
                    true, page.totalIfKnown(), true
                );
            }
            if (stuckCursor) {
                return new DocumentPage(page.items(), null, true, page.totalIfKnown(), true);
            }
            return new DocumentPage(page.items(), page.nextCursor(), page.hasMore(), page.totalIfKnown(), false);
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
            if (stuckEvents) {
                int size = Math.max(limit, 1);
                List<DocumentLifecycleEvent> page = new ArrayList<>(size);
                for (int index = 0; index < size; index++) {
                    page.add(documentEvent(
                        WS, documentId, "stuck-event-" + cursorSequence + "-" + index,
                        DocumentEventType.PUBLISH, "2020-01-01", null, "2019-01-01"
                    ));
                }
                return page;
            }
            return delegate.events(workspaceId, documentId, knownAsOf, cursorSequence, limit);
        }
    }

    /**
     * Delegates the read model but runs a writer step right after every payload read. Incident
     * lookups go straight to the delegate so only payload acquisition triggers it.
     */
    private static final class ObligationRacingStore implements RelationProjectionStore {

        private final InMemoryRelationProjectionStore delegate;
        private final Runnable afterPayloadRead;
        private int payloadReads;

        private ObligationRacingStore(InMemoryRelationProjectionStore delegate, Runnable afterPayloadRead) {
            this.delegate = delegate;
            this.afterPayloadRead = afterPayloadRead;
        }

        @Override
        public void save(RelationEdgeProjection projection) {
            delegate.save(projection);
        }

        @Override
        public void delete(
            String workspaceId,
            String edgeId,
            long sourceWatermark,
            long projectionVersion,
            Instant at
        ) {
            delegate.delete(workspaceId, edgeId, sourceWatermark, projectionVersion, at);
        }

        @Override
        public void delete(String workspaceId, String edgeId, long projectionVersion, Instant at) {
            delegate.delete(workspaceId, edgeId, projectionVersion, at);
        }

        @Override
        public Optional<RelationEdgeProjection> find(String workspaceId, String edgeId) {
            Optional<RelationEdgeProjection> row = delegate.find(workspaceId, edgeId);
            afterPayloadRead.run();
            payloadReads++;
            return row;
        }

        @Override
        public List<RelationEdgeProjection> findAll(String workspaceId) {
            List<RelationEdgeProjection> batch = delegate.findAll(workspaceId);
            afterPayloadRead.run();
            payloadReads++;
            return batch;
        }

        @Override
        public List<RelationEdgeProjection> findAllIncludingTombstones(String workspaceId) {
            return delegate.findAllIncludingTombstones(workspaceId);
        }

        @Override
        public List<ProjectionIncident> projectionIncidents(String workspaceId) {
            return delegate.projectionIncidents(workspaceId);
        }

        @Override
        public boolean hasProjectionIncidents(String workspaceId) {
            return delegate.hasProjectionIncidents(workspaceId);
        }

        @Override
        public boolean hasProjectionIncident(String workspaceId, String edgeId) {
            return delegate.hasProjectionIncident(workspaceId, edgeId);
        }

        @Override
        public boolean clearProjectionIncident(
            String workspaceId,
            String edgeId,
            ProjectionIncident expected
        ) {
            return delegate.clearProjectionIncident(workspaceId, edgeId, expected);
        }

        @Override
        public ProjectionWriteResult saveIfNewer(RelationEdgeProjection projection) {
            return delegate.saveIfNewer(projection);
        }

        @Override
        public Map<String, Long> versions(String workspaceId) {
            return delegate.versions(workspaceId);
        }

        @Override
        public Optional<StoredKey> storedKey(String workspaceId, String edgeId) {
            return delegate.storedKey(workspaceId, edgeId);
        }

        @Override
        public long quarantineRevision(String workspaceId) {
            return delegate.quarantineRevision(workspaceId);
        }

        @Override
        public ProjectionCapability capability() {
            return delegate.capability();
        }

        private boolean fired() {
            return payloadReads > 0;
        }
    }
}
