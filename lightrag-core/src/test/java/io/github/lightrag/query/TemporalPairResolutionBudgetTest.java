package io.github.lightrag.query;

import io.github.lightrag.storage.GraphStore;
import io.github.lightrag.temporal.AssertionCursor;
import io.github.lightrag.temporal.AssertionPage;
import io.github.lightrag.temporal.AssertionQuery;
import io.github.lightrag.temporal.Direction;
import io.github.lightrag.temporal.EdgeStatus;
import io.github.lightrag.temporal.FactBinding;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationAssertionStore;
import io.github.lightrag.temporal.TemporalGraphView;
import io.github.lightrag.temporal.TemporalPairResolutionLimits;
import io.github.lightrag.temporal.TemporalQuerySpec;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.projection.DefaultTemporalGraphView;
import io.github.lightrag.temporal.projection.InMemoryRelationProjectionStore;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * TD-01: pair resolution must meter physical reads, refuse cycling cursors and never report a
 * partial pair as an empty or complete result.
 */
class TemporalPairResolutionBudgetTest {

    private static final String WORKSPACE = "ws";
    private static final TemporalQuerySpec SPEC = TemporalQuerySpec.builder().asOf(Instant.parse("2026-06-01T00:00:00Z")).build();

    @Test
    void cyclingCursorFailsInsteadOfEndingThePairScan() {
        var view = view(new StubAssertionStore(0) {
            @Override
            public AssertionPage findAdjacent(String workspaceId, String entityId, Direction direction,
                                              String relationType, AssertionQuery query, AssertionCursor cursor,
                                              int limit) {
                return new AssertionPage(List.of(), "stuck", true, 0);
            }
        }, TemporalPairResolutionLimits.defaults());

        assertThatThrownBy(() -> view.edgesBetween(WORKSPACE, "a", "b", SPEC, 10, null))
            .isInstanceOf(TemporalValidationException.class)
            .hasMessageContaining("cursor did not advance");
    }

    @Test
    void endlessEmptyPagesExhaustThePairPageBudget() {
        var store = new StubAssertionStore(0) {
            private int page;

            @Override
            public AssertionPage findAdjacent(String workspaceId, String entityId, Direction direction,
                                              String relationType, AssertionQuery query, AssertionCursor cursor,
                                              int limit) {
                return new AssertionPage(List.of(), "page-" + (page++), true, 0);
            }
        };
        var limits = new TemporalPairResolutionLimits(2, 3, 100, 100, 100, Duration.ofSeconds(5));
        var view = view(store, limits);

        assertThatThrownBy(() -> view.edgesBetween(WORKSPACE, "a", "b", SPEC, 10, null))
            .isInstanceOf(TemporalValidationException.class)
            .hasMessageContaining("exceeded 3 store pages");
    }

    @Test
    void staleVectorSeedIsReportedInsteadOfFailingTheQuery() {
        var resolver = new TemporalRelationSeedResolver(
            new FailingView(), WORKSPACE, SPEC, TemporalPairResolutionLimits.defaults()
        );

        var resolved = resolver.resolve(Map.of("rel-missing", 0.7d), Map.of());

        assertThat(resolved).isEmpty();
        assertThat(resolver.diagnostics()).containsExactly(TemporalRelationSeedResolver.REASON_SEED_STALE);
    }

    @Test
    void adapterEdgeFromAnotherPairIsRejected() {
        var foreign = new TemporalGraphView.EdgeTemporalView(
            "edge-x", "发布", null, "x", "y", List.of(new TimeInterval(
                Instant.parse("2026-01-01T00:00:00Z"), null, null)), List.of(),
            false, EdgeStatus.ACTIVE, 1.0d, Instant.parse("2026-01-01T00:00:00Z")
        );
        var view = new FailingView() {
            @Override
            public PairEdgePage edgesBetween(String workspaceId, String firstNodeId, String secondNodeId,
                                             TemporalQuerySpec spec, int limit, String cursor,
                                             io.github.lightrag.temporal.TemporalResolutionBudget budget) {
                return new PairEdgePage(List.of(foreign), null, false, true, 1);
            }
        };
        var resolver = new TemporalRelationSeedResolver(
            view, WORKSPACE, SPEC, TemporalPairResolutionLimits.defaults()
        );
        var record = new GraphStore.RelationRecord("rel-pair", "a", "b", "发布", "", 1.0d, "", "");

        assertThatThrownBy(() -> resolver.resolve(Map.of("rel-pair", 0.5d), Map.of("rel-pair", record)))
            .isInstanceOf(TemporalValidationException.class)
            .hasMessageContaining("another entity pair");
    }

    @Test
    void pairIsScannedOnceAndRepeatedSeedsTakeTheMaximumScore() {
        var edges = List.of(edge("edge-1", "a", "b"), edge("edge-2", "b", "a"));
        var scans = new java.util.concurrent.atomic.AtomicInteger();
        var view = new FailingView() {
            @Override
            public PairEdgePage edgesBetween(String workspaceId, String firstNodeId, String secondNodeId,
                                             TemporalQuerySpec spec, int limit, String cursor,
                                             io.github.lightrag.temporal.TemporalResolutionBudget budget) {
                scans.incrementAndGet();
                return new PairEdgePage(edges, null, false, true, edges.size());
            }
        };
        var resolver = new TemporalRelationSeedResolver(
            view, WORKSPACE, SPEC, TemporalPairResolutionLimits.defaults()
        );
        var records = Map.of(
            "rel-1", new GraphStore.RelationRecord("rel-1", "a", "b", "发布", "短", 1.0d, "", ""),
            "rel-2", new GraphStore.RelationRecord("rel-2", "b", "a", "发布", "更长的描述", 0.9d, "", "")
        );

        var resolved = resolver.resolve(Map.of("rel-1", 0.4d, "rel-2", 0.9d), records);

        assertThat(scans).hasValue(1);
        assertThat(resolved).containsOnlyKeys("edge-1", "edge-2");
        assertThat(resolved.get("edge-1").score()).isEqualTo(0.9d);
        assertThat(resolved.get("edge-2").score()).isEqualTo(0.9d);
        assertThat(resolved.get("edge-1").description()).isEqualTo("更长的描述");
    }

    @Test
    void incompletePairPageIsNotReadAsAnEmptyRemainder() {
        var view = new FailingView() {
            @Override
            public PairEdgePage edgesBetween(String workspaceId, String firstNodeId, String secondNodeId,
                                             TemporalQuerySpec spec, int limit, String cursor,
                                             io.github.lightrag.temporal.TemporalResolutionBudget budget) {
                return new PairEdgePage(List.of(), null, false, false, 0);
            }
        };
        var resolver = new TemporalRelationSeedResolver(
            view, WORKSPACE, SPEC, TemporalPairResolutionLimits.defaults()
        );
        var record = new GraphStore.RelationRecord("rel-pair", "a", "b", "发布", "", 1.0d, "", "");

        assertThatThrownBy(() -> resolver.resolve(Map.of("rel-pair", 0.5d), Map.of("rel-pair", record)))
            .isInstanceOf(TemporalValidationException.class)
            .hasMessageContaining("incomplete");
        assertThat(resolver.diagnostics())
            .contains(TemporalRelationSeedResolver.REASON_PAIR_SCAN_INCOMPLETE);
    }

    @Test
    void deadlineExceededBeforeAStoreCallFailsInsteadOfReturningScannedRows() throws InterruptedException {
        var budget = new io.github.lightrag.temporal.TemporalResolutionBudget(
            new TemporalPairResolutionLimits(2, 100, 100, 100, 100, Duration.ofMillis(1))
        );

        Thread.sleep(5);

        assertThatThrownBy(budget::checkBeforeStoreCall)
            .isInstanceOf(TemporalValidationException.class)
            .hasMessageContaining("deadline");
    }

    @Test
    void requestWidePageBudgetIsSharedAcrossPairs() {
        var store = new StubAssertionStore(0) {
            @Override
            public AssertionPage findAdjacent(String workspaceId, String entityId, Direction direction,
                                              String relationType, AssertionQuery query, AssertionCursor cursor,
                                              int limit) {
                return cursor.value() == null
                    ? new AssertionPage(List.of(), "next", true, 0)
                    : new AssertionPage(List.of(), null, false, 0);
            }
        };
        var limits = new TemporalPairResolutionLimits(2, 100, 1_000, 1_000, 2, Duration.ofSeconds(5));
        var resolver = new TemporalRelationSeedResolver(
            view(store, limits), WORKSPACE, SPEC, limits
        );
        var records = Map.of(
            "rel-1", new GraphStore.RelationRecord("rel-1", "a", "b", "发布", "", 1.0d, "", ""),
            "rel-2", new GraphStore.RelationRecord("rel-2", "c", "d", "发布", "", 1.0d, "", "")
        );

        assertThatThrownBy(() -> resolver.resolve(Map.of("rel-1", 0.5d, "rel-2", 0.5d), records))
            .isInstanceOf(TemporalValidationException.class)
            .hasMessageContaining("exceeded 2 store pages");
    }

    private static TemporalGraphView.EdgeTemporalView edge(String edgeId, String srcId, String tgtId) {
        return new TemporalGraphView.EdgeTemporalView(
            edgeId, "发布", null, srcId, tgtId, List.of(), List.of(),
            false, EdgeStatus.ACTIVE, 1.0d, Instant.parse("2026-01-01T00:00:00Z")
        );
    }

    private static DefaultTemporalGraphView view(RelationAssertionStore store, TemporalPairResolutionLimits limits) {
        return new DefaultTemporalGraphView(
            new InMemoryRelationProjectionStore(),
            store,
            null,
            () -> Instant.parse("2026-06-01T00:00:00Z"),
            null,
            null,
            limits
        );
    }

    private static class FailingView implements TemporalGraphView {
        @Override
        public NeighborPage neighbors(String workspaceId, String nodeId, Direction direction, String relationType,
                                      TemporalQuerySpec spec, int limit, String cursor) {
            throw new UnsupportedOperationException("neighbors is not used by the resolver");
        }

        @Override
        public PairEdgePage edgesBetween(String workspaceId, String firstNodeId, String secondNodeId,
                                         TemporalQuerySpec spec, int limit, String cursor) {
            throw new UnsupportedOperationException("stale seeds must not resolve any pair");
        }

        @Override
        public long degree(String workspaceId, String nodeId, Direction direction, TemporalQuerySpec spec) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PathPage expand(String workspaceId, List<String> startNodes, int hops,
                               TemporalQuerySpec spec, int limit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<EdgeTemporalView> edgeView(String workspaceId, String edgeId, TemporalQuerySpec spec) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean supportsHistoricalTopology() {
            return true;
        }
    }

    private static class StubAssertionStore implements RelationAssertionStore {
        private final int unused;

        StubAssertionStore(int unused) {
            this.unused = unused;
        }

        @Override
        public RelationAssertion append(RelationAssertion assertion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<RelationAssertion> find(String workspaceId, String assertionId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public AssertionPage findByFact(String workspaceId, String factId, AssertionQuery query,
                                        AssertionCursor cursor, int limit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public AssertionPage findByEdge(String workspaceId, String edgeId, AssertionQuery query,
                                        AssertionCursor cursor, int limit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public AssertionPage findAdjacent(String workspaceId, String entityId, Direction direction,
                                          String relationType, AssertionQuery query, AssertionCursor cursor,
                                          int limit) {
            return AssertionPage.empty();
        }

        @Override
        public AssertionPage findAll(String workspaceId, AssertionQuery query, AssertionCursor cursor, int limit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<FactBinding> findActiveFacts(String workspaceId, String relationType,
                                                 Map<String, String> keyRoles, TimeInterval overlap,
                                                 Instant knownAsOf) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void linkSupersede(String workspaceId, String supersedeOpId, String previousAssertionId,
                                  String nextAssertionId, Instant at, String reason) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void markRetracted(String workspaceId, String assertionId, Instant at, String reason) {
            throw new UnsupportedOperationException();
        }
    }
}
