package io.github.lightrag.temporal.projection;

import io.github.lightrag.temporal.AssertionCursor;
import io.github.lightrag.temporal.AssertionEvidence;
import io.github.lightrag.temporal.AssertionPage;
import io.github.lightrag.temporal.AssertionQuery;
import io.github.lightrag.temporal.Direction;
import io.github.lightrag.temporal.DocumentLifecycleEvent;
import io.github.lightrag.temporal.DocumentProvisionValidity;
import io.github.lightrag.temporal.DocumentSelection;
import io.github.lightrag.temporal.DocumentStatusFilter;
import io.github.lightrag.temporal.DocumentValidity;
import io.github.lightrag.temporal.DocumentValiditySnapshot;
import io.github.lightrag.temporal.DocumentValidityStore;
import io.github.lightrag.temporal.EdgeStatus;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.ProjectionIncident;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationAssertionStore;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.RelationProjectionOutbox;
import io.github.lightrag.temporal.RelationProjectionStore;
import io.github.lightrag.temporal.SourceTextProof;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalGraphView;
import io.github.lightrag.temporal.TemporalIntervals;
import io.github.lightrag.temporal.TemporalPairResolutionLimits;
import io.github.lightrag.temporal.TemporalQuerySpec;
import io.github.lightrag.temporal.TemporalResolutionBudget;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimeUnknownPolicy;
import io.github.lightrag.temporal.ValiditySource;
import io.github.lightrag.temporal.document.DocumentEndingEvents;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Temporal graph view over the current projection for current-cognition queries and over the
 * assertion layer for historical reconstruction.
 */
public final class DefaultTemporalGraphView implements TemporalGraphView {

    private static final int STORE_PAGE_SIZE = 200;
    private static final int DOCUMENT_PAGE_SIZE = 500;
    private static final int EVENT_PAGE_SIZE = 500;
    private static final int TRAVERSAL_PAGE_SIZE = 500;
    private static final int MAX_EVENTS = 10_000;
    private static final int MAX_DOCUMENTS = 100_000;
    /**
     * Open-ended cutoff for "does this edge have any assertion at all". It must stay representable
     * as epoch milliseconds because assertion stores bind instants that way; {@link Instant#MAX}
     * overflows that conversion and fails the read instead of matching every row.
     */
    private static final Instant OPEN_ENDED = Instant.ofEpochMilli(Long.MAX_VALUE);

    private final RelationProjectionStore projectionStore;
    private final RelationAssertionStore assertionStore;
    private final DocumentValidityStore documentValidityStore;
    private final Supplier<Instant> clock;
    private final ProjectionRecoveryBarrier recoveryBarrier;
    private final RelationProjectionOutbox projectionOutbox;
    private final TemporalPairResolutionLimits pairLimits;

    public DefaultTemporalGraphView(RelationProjectionStore projectionStore, RelationAssertionStore assertionStore) {
        this(projectionStore, assertionStore, null, Instant::now, null);
    }

    public DefaultTemporalGraphView(
        RelationProjectionStore projectionStore,
        RelationAssertionStore assertionStore,
        DocumentValidityStore documentValidityStore
    ) {
        this(projectionStore, assertionStore, documentValidityStore, Instant::now, null);
    }

    public DefaultTemporalGraphView(
        RelationProjectionStore projectionStore,
        RelationAssertionStore assertionStore,
        DocumentValidityStore documentValidityStore,
        Supplier<Instant> clock
    ) {
        this(projectionStore, assertionStore, documentValidityStore, clock, null);
    }

    public DefaultTemporalGraphView(
        RelationProjectionStore projectionStore,
        RelationAssertionStore assertionStore,
        DocumentValidityStore documentValidityStore,
        Supplier<Instant> clock,
        ProjectionRecoveryBarrier recoveryBarrier
    ) {
        this(projectionStore, assertionStore, documentValidityStore, clock, recoveryBarrier, null);
    }

    /**
     * @param projectionOutbox the durable obligation source for single-writer stores; a reader that
     *     does not share the projector's in-memory barrier must supply it, otherwise an edge whose
     *     incident write was rejected looks clean even though its remote write is unresolved
     */
    public DefaultTemporalGraphView(
        RelationProjectionStore projectionStore,
        RelationAssertionStore assertionStore,
        DocumentValidityStore documentValidityStore,
        Supplier<Instant> clock,
        ProjectionRecoveryBarrier recoveryBarrier,
        RelationProjectionOutbox projectionOutbox
    ) {
        this(
            projectionStore,
            assertionStore,
            documentValidityStore,
            clock,
            recoveryBarrier,
            projectionOutbox,
            TemporalPairResolutionLimits.defaults()
        );
    }

    public DefaultTemporalGraphView(
        RelationProjectionStore projectionStore,
        RelationAssertionStore assertionStore,
        DocumentValidityStore documentValidityStore,
        Supplier<Instant> clock,
        ProjectionRecoveryBarrier recoveryBarrier,
        RelationProjectionOutbox projectionOutbox,
        TemporalPairResolutionLimits pairLimits
    ) {
        this.projectionStore = Objects.requireNonNull(projectionStore, "projectionStore");
        this.assertionStore = Objects.requireNonNull(assertionStore, "assertionStore");
        this.documentValidityStore = documentValidityStore;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.recoveryBarrier = recoveryBarrier;
        this.projectionOutbox = projectionOutbox;
        this.pairLimits = Objects.requireNonNull(pairLimits, "pairLimits");
    }

    @Override
    public NeighborPage neighbors(
        String workspaceId,
        String nodeId,
        Direction direction,
        String relationType,
        TemporalQuerySpec spec,
        int limit,
        String cursor
    ) {
        // The public page shape cannot express a partial scan, so a scan that cannot finish must
        // fail instead of returning an apparently exhausted page.
        boolean[] scanCompleteness = new boolean[]{true};
        NeighborPage page = neighbors(
            workspaceId, nodeId, direction, relationType, spec, limit, cursor, clock.get(), scanCompleteness
        );
        if (!scanCompleteness[0]) {
            throw incompleteScan("neighbors", workspaceId);
        }
        return page;
    }

    private NeighborPage neighbors(
        String workspaceId,
        String nodeId,
        Direction direction,
        String relationType,
        TemporalQuerySpec spec,
        int limit,
        String cursor,
        Instant queryTime,
        boolean[] scanCompleteness
    ) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(nodeId, "nodeId");
        if (limit <= 0) {
            return new NeighborPage(List.of(), null, false, 0, 0);
        }
        Direction effectiveDirection = direction == null ? Direction.BOTH : direction;
        TemporalQuerySpec effectiveSpec = spec == null ? TemporalQuerySpec.none() : spec;
        Instant knownAsOf = effectiveSpec.knownAsOf() == null ? queryTime : effectiveSpec.knownAsOf();
        boolean pinnedTransactionTime = effectiveSpec.knownAsOf() != null;
        boolean useAssertionLayer = pinnedTransactionTime || projectionReadBlocked(workspaceId);
        List<EdgeCandidate> candidates;
        if (useAssertionLayer || projectionBecameDirty(workspaceId)) {
            // A dirty row was observed after the initial check; the assertion layer is the truth
            // for the affected edge, but unrelated projection-only edges must not disappear.
            candidates = assertionCandidates(
                workspaceId, nodeId, effectiveDirection, relationType, effectiveSpec, queryTime,
                knownAsOf, scanCompleteness
            );
            if (!pinnedTransactionTime) {
                candidates = withProjectionOnlyCandidates(
                    workspaceId, candidates, nodeId, effectiveDirection, relationType
                );
            }
        } else {
            candidates = currentCandidates(workspaceId, nodeId, effectiveDirection, relationType);
            candidates = refineCurrent(
                workspaceId, candidates, effectiveSpec, queryTime, knownAsOf, scanCompleteness
            );
            if (effectiveSpec.includeSuperseded()) {
                candidates = withAuditOnlyCandidates(
                    workspaceId, nodeId, effectiveDirection, relationType, effectiveSpec, queryTime,
                    knownAsOf, candidates, scanCompleteness
                );
            }
        }
        return page(candidates, effectiveSpec, limit, cursor, queryTime);
    }

    @Override
    public TemporalGraphView.PairEdgePage edgesBetween(
        String workspaceId,
        String firstNodeId,
        String secondNodeId,
        TemporalQuerySpec spec,
        int limit,
        String cursor
    ) {
        return edgesBetween(
            workspaceId,
            firstNodeId,
            secondNodeId,
            spec,
            limit,
            cursor,
            new TemporalResolutionBudget(pairLimits)
        );
    }

    @Override
    public TemporalGraphView.PairEdgePage edgesBetween(
        String workspaceId,
        String firstNodeId,
        String secondNodeId,
        TemporalQuerySpec spec,
        int limit,
        String cursor,
        TemporalResolutionBudget budget
    ) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(firstNodeId, "firstNodeId");
        Objects.requireNonNull(secondNodeId, "secondNodeId");
        Objects.requireNonNull(budget, "budget");
        if (limit <= 0) {
            return new TemporalGraphView.PairEdgePage(List.of(), null, false, true, 0);
        }
        TemporalQuerySpec effectiveSpec = spec == null ? TemporalQuerySpec.none() : spec;
        Instant queryTime = clock.get();
        Instant knownAsOf = effectiveSpec.knownAsOf() == null ? queryTime : effectiveSpec.knownAsOf();
        boolean pinnedTransactionTime = effectiveSpec.knownAsOf() != null;
        boolean[] scanCompleteness = new boolean[]{true};
        List<EdgeCandidate> candidates = pairCandidates(
            workspaceId,
            firstNodeId,
            secondNodeId,
            effectiveSpec,
            queryTime,
            knownAsOf,
            pinnedTransactionTime,
            scanCompleteness,
            budget
        );
        NeighborPage page = page(candidates, effectiveSpec, limit, cursor, queryTime);
        return new TemporalGraphView.PairEdgePage(
            page.edges(),
            page.nextCursor(),
            page.hasMore(),
            scanCompleteness[0],
            candidates.size()
        );
    }

    /**
     * Reads the assertion layer for one exact endpoint pair. Every raw assertion row counts against
     * the budget, including rows that belong to other pairs on a hub node; a budget or cursor
     * failure is an incomplete scan, never an empty pair. Aggregation waits until the whole pair
     * scan finished so one assertion page can never produce a "complete" edge.
     */
    private List<EdgeCandidate> pairCandidates(
        String workspaceId,
        String firstNodeId,
        String secondNodeId,
        TemporalQuerySpec spec,
        Instant queryTime,
        Instant knownAsOf,
        boolean pinnedTransactionTime,
        boolean[] scanCompleteness,
        TemporalResolutionBudget budget
    ) {
        Map<String, List<RelationAssertion>> byEdge = new LinkedHashMap<>();
        AssertionCursor cursor = AssertionCursor.start();
        Set<String> visitedCursors = new HashSet<>();
        int pages = 0;
        int rawAssertions = 0;
        AssertionQuery query = new AssertionQuery(
            knownAsOf, spec.includeSuperseded(), null, Set.of(), null, null, true
        );
        while (true) {
            budget.checkBeforeStoreCall();
            AssertionPage page = assertionStore.findAdjacent(
                workspaceId,
                firstNodeId,
                Direction.BOTH,
                null,
                query,
                cursor,
                pairLimits.storePageSize()
            );
            pages++;
            rawAssertions += page.items().size();
            if (pages > pairLimits.maxStorePagesPerPair()) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.TEMPORAL_SCAN_INCOMPLETE,
                    "pair scan exceeded " + pairLimits.maxStorePagesPerPair() + " store pages"
                );
            }
            if (rawAssertions > pairLimits.maxRawAssertionsPerPair()) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.TEMPORAL_SCAN_INCOMPLETE,
                    "pair scan read more than " + pairLimits.maxRawAssertionsPerPair()
                        + " raw assertions"
                );
            }
            budget.afterPage(page.items().size());
            for (RelationAssertion assertion : page.items()) {
                if (!samePair(assertion, firstNodeId, secondNodeId)) {
                    continue;
                }
                String edgeId = edgeIdOf(workspaceId, assertion);
                if (edgeId != null) {
                    byEdge.computeIfAbsent(edgeId, ignored -> new ArrayList<>()).add(assertion);
                }
            }
            if (!page.hasMore()) {
                break;
            }
            String next = page.nextCursor();
            if (next == null || next.equals(cursor.value()) || !visitedCursors.add(next)) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.TEMPORAL_SCAN_INCOMPLETE,
                    "pair scan cursor did not advance"
                );
            }
            cursor = new AssertionCursor(next);
        }
        List<EdgeCandidate> candidates = new ArrayList<>();
        for (Map.Entry<String, List<RelationAssertion>> entry : byEdge.entrySet()) {
            EdgeCandidate candidate = aggregateCandidate(
                workspaceId, entry.getValue(), spec, queryTime, knownAsOf, scanCompleteness
            );
            if (candidate != null && samePair(candidate.view(), firstNodeId, secondNodeId)) {
                candidates.add(candidate);
            }
        }
        if (!pinnedTransactionTime) {
            for (EdgeCandidate projection : currentCandidates(
                workspaceId, firstNodeId, Direction.BOTH, null
            )) {
                String edgeId = projection.view().edgeId();
                if (byEdge.containsKey(edgeId)
                    || !samePair(projection.view(), firstNodeId, secondNodeId)
                    || hasAssertionHistory(workspaceId, edgeId)) {
                    continue;
                }
                // Projection-only rows keep aggregate checks but never fabricate assertion sources.
                candidates.add(projection);
            }
        }
        candidates.sort(Comparator.comparing(candidate -> candidate.view().edgeId()));
        return candidates;
    }

    private static boolean samePair(RelationAssertion assertion, String firstNodeId, String secondNodeId) {
        return unorderedPair(
            assertion.subject().entityId(), assertion.object().entityId(), firstNodeId, secondNodeId
        );
    }

    private static boolean samePair(EdgeTemporalView edge, String firstNodeId, String secondNodeId) {
        return unorderedPair(edge.srcId(), edge.tgtId(), firstNodeId, secondNodeId);
    }

    private static boolean unorderedPair(String left, String right, String first, String second) {
        return (left.equals(first) && right.equals(second))
            || (left.equals(second) && right.equals(first));
    }

    @Override
    public long degree(String workspaceId, String nodeId, Direction direction, TemporalQuerySpec spec) {
        Instant queryTime = clock.get();
        Set<String> neighbors = new LinkedHashSet<>();
        String cursor = null;
        boolean[] scanCompleteness = new boolean[]{true};
        while (true) {
            NeighborPage page = neighbors(
                workspaceId, nodeId, direction, null, spec, TRAVERSAL_PAGE_SIZE, cursor, queryTime,
                scanCompleteness
            );
            for (EdgeTemporalView edge : page.edges()) {
                String neighbor = otherEndpoint(nodeId, edge);
                if (neighbor != null) {
                    neighbors.add(neighbor);
                }
            }
            if (!page.hasMore() || page.nextCursor() == null || page.nextCursor().equals(cursor)) {
                break;
            }
            cursor = page.nextCursor();
        }
        if (!scanCompleteness[0]) {
            // Returning a smaller degree would look authoritative while the scan was incomplete.
            throw incompleteScan("degree", workspaceId);
        }
        return neighbors.size();
    }

    @Override
    public PathPage expand(String workspaceId, List<String> startNodes, int hops, TemporalQuerySpec spec, int limit) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        TemporalQuerySpec effectiveSpec = spec == null ? TemporalQuerySpec.none() : spec;
        if (startNodes == null || startNodes.isEmpty() || hops < 1 || limit <= 0) {
            return new PathPage(List.of(), true, 0);
        }
        List<List<String>> paths = new ArrayList<>();
        Set<String> seenPaths = new HashSet<>();
        int filteredOut = 0;
        boolean complete = true;
        Instant queryTime = clock.get();
        // Document / event scans can be capped; never report a complete traversal when such a scan
        // could have hidden an edge.
        boolean[] scanCompleteness = new boolean[]{true};
        for (String start : startNodes) {
            if (paths.size() >= limit) {
                complete = false;
                break;
            }
            List<List<String>> frontier = new ArrayList<>();
            frontier.add(List.of(start));
            Set<String> visited = new HashSet<>();
            visited.add(start);
            for (int depth = 1; depth <= hops && !frontier.isEmpty(); depth++) {
                List<List<String>> nextFrontier = new ArrayList<>();
                for (List<String> path : frontier) {
                    String node = path.get(path.size() - 1);
                    String cursor = null;
                    while (true) {
                        NeighborPage page = neighbors(
                            workspaceId, node, Direction.BOTH, null, effectiveSpec, TRAVERSAL_PAGE_SIZE,
                            cursor, queryTime, scanCompleteness
                        );
                        filteredOut += page.filteredOut() + page.unknownExcluded();
                        for (EdgeTemporalView edge : page.edges()) {
                            String neighbor = otherEndpoint(node, edge);
                            if (neighbor == null || path.contains(neighbor)) {
                                continue;
                            }
                            List<String> extended = new ArrayList<>(path);
                            extended.add(neighbor);
                            if (seenPaths.add(String.join("\u0000", extended))) {
                                if (paths.size() >= limit) {
                                    complete = false;
                                    break;
                                }
                                paths.add(extended);
                            }
                            if (visited.add(neighbor)) {
                                nextFrontier.add(extended);
                            }
                        }
                        if (!complete) {
                            break;
                        }
                        if (!page.hasMore() || page.nextCursor() == null || page.nextCursor().equals(cursor)) {
                            break;
                        }
                        cursor = page.nextCursor();
                    }
                    if (!complete) {
                        break;
                    }
                }
                if (!complete) {
                    break;
                }
                frontier = nextFrontier;
            }
            if (!complete) {
                break;
            }
        }
        return new PathPage(paths, complete && scanCompleteness[0], filteredOut);
    }

    @Override
    public Optional<EdgeTemporalView> edgeView(String workspaceId, String edgeId, TemporalQuerySpec spec) {
        TemporalQuerySpec effectiveSpec = spec == null ? TemporalQuerySpec.none() : spec;
        Instant queryTime = clock.get();
        if (effectiveSpec.disablesAllFilters()) {
            // Judge the exact row that will be served, fencing it against a recovery that
            // completes between the row read and the validation.
            return trustedProjection(workspaceId, edgeId)
                .map(projection -> new EdgeCandidate(
                    toView(projection),
                    projection.timeKinds(),
                    projection.validityWindows().isEmpty()
                        && !projection.timeUnknown()
                        && projection.timeKinds().contains(TimeKind.TIMELESS),
                    List.of(),
                    false
                ))
                .map(EdgeCandidate::view);
        }
        Instant knownAsOf = effectiveSpec.knownAsOf() == null ? queryTime : effectiveSpec.knownAsOf();
        boolean[] scanCompleteness = new boolean[]{true};
        List<RelationAssertion> assertions = loadEdgeAssertions(
            workspaceId, edgeId, effectiveSpec, knownAsOf, scanCompleteness
        );
        if (!scanCompleteness[0]) {
            // An empty or partial assertion list would be indistinguishable from "no such edge".
            throw incompleteScan("edgeView", workspaceId);
        }
        EdgeCandidate candidate;
        if (assertions.isEmpty()) {
            if (hasAssertionHistory(workspaceId, edgeId)) {
                // The edge has assertion history that this query filtered out (for example a
                // pending retraction or a knownAsOf before ingestion); the projection must not
                // resurrect it.
                return Optional.empty();
            }
            candidate = trustedProjection(workspaceId, edgeId)
                .map(projection -> new EdgeCandidate(
                    toView(projection),
                    projection.timeKinds(),
                    isTimeless(toView(projection)),
                    List.of(),
                    false
                ))
                .orElse(null);
        } else {
            candidate = aggregateCandidate(
                workspaceId, assertions, effectiveSpec, queryTime, knownAsOf, scanCompleteness
            );
        }
        if (!scanCompleteness[0]) {
            // Eligibility and lifecycle-event scans used by aggregation share the same flag.
            throw incompleteScan("edgeView", workspaceId);
        }
        if (candidate == null) {
            return Optional.empty();
        }
        return accepts(candidate, effectiveSpec, new Counters(), queryTime)
            ? Optional.of(candidate.view())
            : Optional.empty();
    }

    @Override
    public boolean supportsHistoricalTopology() {
        return true;
    }

    /**
     * A dirty or blocked projection cannot answer current-cognition queries: the assertion layer is
     * the truth and is complete, so the view falls back to it instead of serving a stale edge.
     * Durable incidents are consulted directly so a view created without the projector's
     * in-memory barrier still sees a marker written by another process. The outbox obligation is
     * part of that durable state: a single-writer store records it before the remote write, so it
     * survives even when the incident write was rejected.
     */
    private boolean projectionReadBlocked(String workspaceId) {
        if (recoveryBarrier != null && recoveryBarrier.requiresAssertionFallback(workspaceId)) {
            return true;
        }
        return projectionStore.hasProjectionIncidents(workspaceId)
            || !unsettledObligations(workspaceId).isEmpty();
    }

    private boolean projectionBecameDirty(String workspaceId) {
        return projectionStore.hasProjectionIncidents(workspaceId)
            || !unsettledObligations(workspaceId).isEmpty();
    }

    /**
     * Edges whose remote projection may still change. The marker is only meaningful for stores
     * that declare the single-writer requirement; consulting it elsewhere would add a query to
     * every read for state that cannot exist.
     */
    private Set<String> unsettledObligations(String workspaceId) {
        if (projectionOutbox == null || !projectionStore.capability().requiresSingleWriter()) {
            return Set.of();
        }
        return projectionOutbox.unsettledProjectionEdges(workspaceId);
    }

    /**
     * Bulk reads resolve the blocked edges once instead of issuing one incident query per row.
     */
    private boolean trusted(RelationEdgeProjection projection, Set<String> blockedEdges) {
        if (recoveryBarrier != null
            && !recoveryBarrier.isReadable(projection.workspaceId(), projection.edgeId())) {
            return false;
        }
        return !projection.projectionDirty() && !blockedEdges.contains(projection.edgeId());
    }

    /**
     * Edges whose payload cannot be trusted right now: durable incidents plus outbox obligations.
     * Sampling this around the payload read is what makes a read safe against a recovery that
     * finishes mid-read: recovery removes the quarantine only after the rebuilt payload is
     * written, so a batch captured while the quarantine was present must not be served once it
     * disappears.
     */
    private Set<String> quarantineEdges(String workspaceId) {
        Set<String> blocked = new LinkedHashSet<>(unsettledObligations(workspaceId));
        for (ProjectionIncident incident : projectionStore.projectionIncidents(workspaceId)) {
            blocked.add(incident.edgeId());
        }
        return blocked;
    }

    private boolean barrierBlocks(String workspaceId) {
        return recoveryBarrier != null && recoveryBarrier.requiresAssertionFallback(workspaceId);
    }

    private boolean barrierBlocks(String workspaceId, String edgeId) {
        return recoveryBarrier != null && !recoveryBarrier.isReadable(workspaceId, edgeId);
    }

    private record ProjectionSnapshot(List<RelationEdgeProjection> projections, Set<String> blockedEdges) {
    }

    /**
     * Monotonic revisions of every quarantine source. Equality of the quarantine snapshots cannot
     * detect a quarantine that starts and ends inside the read window; the durable revisions can,
     * because each transition advances them and they are never reused.
     */
    private record QuarantineFence(long storeRevision, long outboxRevision, long barrierRevision) {
    }

    private QuarantineFence quarantineFence(String workspaceId) {
        long outboxRevision = projectionOutbox != null
            && projectionStore.capability().requiresSingleWriter()
            ? projectionOutbox.quarantineRevision(workspaceId)
            : 0L;
        long barrierRevision = recoveryBarrier == null ? 0L : recoveryBarrier.revision(workspaceId);
        return new QuarantineFence(
            projectionStore.quarantineRevision(workspaceId), outboxRevision, barrierRevision
        );
    }

    /**
     * Reads the payload batch together with the quarantine state and its revisions on both sides
     * of the scan. A transition means the batch may predate a verified recovery, so it is read
     * again. When the state keeps moving, the batch fails closed: no captured row was validated
     * against a stable quarantine, and serving any of them would require trusting a payload whose
     * provenance the read could not establish.
     */
    private ProjectionSnapshot projectionSnapshot(String workspaceId) {
        for (int attempt = 0; attempt < 2; attempt++) {
            QuarantineFence fenceBefore = quarantineFence(workspaceId);
            Set<String> blockedBefore = quarantineEdges(workspaceId);
            boolean barrierBefore = barrierBlocks(workspaceId);
            List<RelationEdgeProjection> projections = projectionStore.findAll(workspaceId);
            QuarantineFence fenceAfter = quarantineFence(workspaceId);
            Set<String> blockedAfter = quarantineEdges(workspaceId);
            boolean barrierAfter = barrierBlocks(workspaceId);
            if (fenceBefore.equals(fenceAfter)
                && blockedBefore.equals(blockedAfter)
                && barrierBefore == barrierAfter) {
                return new ProjectionSnapshot(projections, Set.copyOf(blockedAfter));
            }
        }
        return new ProjectionSnapshot(List.of(), Set.of());
    }

    /** Exact-row variant of {@link #projectionSnapshot(String)} used by {@code edgeView}. */
    private Optional<RelationEdgeProjection> trustedProjection(String workspaceId, String edgeId) {
        for (int attempt = 0; attempt < 2; attempt++) {
            QuarantineFence fenceBefore = quarantineFence(workspaceId);
            Set<String> blockedBefore = quarantineEdges(workspaceId);
            boolean barrierBefore = barrierBlocks(workspaceId, edgeId);
            Optional<RelationEdgeProjection> projection = projectionStore.find(workspaceId, edgeId);
            QuarantineFence fenceAfter = quarantineFence(workspaceId);
            Set<String> blockedAfter = quarantineEdges(workspaceId);
            boolean barrierAfter = barrierBlocks(workspaceId, edgeId);
            if (!fenceBefore.equals(fenceAfter)
                || !blockedBefore.equals(blockedAfter)
                || barrierBefore != barrierAfter) {
                continue;
            }
            if (projection.isEmpty() || barrierAfter || blockedAfter.contains(edgeId)) {
                return Optional.empty();
            }
            return projection.filter(row -> !row.projectionDirty());
        }
        return Optional.empty();
    }

    private List<EdgeCandidate> currentCandidates(
        String workspaceId,
        String nodeId,
        Direction direction,
        String relationType
    ) {
        List<EdgeCandidate> candidates = new ArrayList<>();
        ProjectionSnapshot snapshot = projectionSnapshot(workspaceId);
        for (RelationEdgeProjection projection : snapshot.projections()) {
            if (!trusted(projection, snapshot.blockedEdges())) {
                continue;
            }
            if (relationType != null && !relationType.equals(projection.relationType())) {
                continue;
            }
            if (!matchesDirection(nodeId, direction, projection.directionality().isSymmetric(),
                projection.srcId(), projection.tgtId())) {
                continue;
            }
            EdgeTemporalView view = toView(projection);
            candidates.add(new EdgeCandidate(view, projection.timeKinds(), isTimeless(view), List.of(), false));
        }
        candidates.sort(Comparator.comparing(candidate -> candidate.view().edgeId()));
        return candidates;
    }

    /**
     * Keeps projection-only edges visible when a dirty row forces the workspace onto the assertion
     * layer. Only edges without assertion history are added: an edge with history is already owned
     * by the fallback, and mixing its stale projection back in would defeat the bypass.
     */
    private List<EdgeCandidate> withProjectionOnlyCandidates(
        String workspaceId,
        List<EdgeCandidate> fallback,
        String nodeId,
        Direction direction,
        String relationType
    ) {
        Set<String> known = new LinkedHashSet<>();
        for (EdgeCandidate candidate : fallback) {
            known.add(candidate.view().edgeId());
        }
        List<EdgeCandidate> merged = new ArrayList<>(fallback);
        for (EdgeCandidate candidate : currentCandidates(workspaceId, nodeId, direction, relationType)) {
            String edgeId = candidate.view().edgeId();
            if (!known.add(edgeId)) {
                continue;
            }
            if (hasAssertionHistory(workspaceId, edgeId)) {
                continue;
            }
            merged.add(candidate);
        }
        if (merged.size() != fallback.size()) {
            merged.sort(Comparator.comparing(candidate -> candidate.view().edgeId()));
        }
        return merged;
    }

    private List<EdgeCandidate> refineCurrent(
        String workspaceId,
        List<EdgeCandidate> candidates,
        TemporalQuerySpec spec,
        Instant queryTime,
        Instant knownAsOf,
        boolean[] scanCompleteness
    ) {
        if (spec.disablesAllFilters()) {
            return candidates;
        }
        List<EdgeCandidate> refined = new ArrayList<>(candidates.size());
        for (EdgeCandidate candidate : candidates) {
            List<RelationAssertion> assertions = loadEdgeAssertions(
                workspaceId, candidate.view().edgeId(), spec, knownAsOf, scanCompleteness
            );
            if (assertions.isEmpty()) {
                if (hasAssertionHistory(workspaceId, candidate.view().edgeId())) {
                    // The projection survived only because its assertions are excluded by
                    // transaction visibility or time filters; do not keep it as a projection-only
                    // edge.
                    continue;
                }
                // Projection-only edge: assertion-level filters cannot apply, keep aggregate checks.
                refined.add(candidate);
                continue;
            }
            EdgeCandidate rebuilt = aggregateCandidate(
                workspaceId, assertions, spec, queryTime, knownAsOf, scanCompleteness
            );
            if (rebuilt == null) {
                continue;
            }
            if (candidate.view().status() == EdgeStatus.CONFLICT) {
                rebuilt = new EdgeCandidate(
                    withStatus(rebuilt.view(), EdgeStatus.CONFLICT),
                    rebuilt.timeKinds(),
                    rebuilt.timeless(),
                    rebuilt.assertions(),
                    rebuilt.documentScoped()
                );
            }
            refined.add(rebuilt);
        }
        return refined;
    }

    private List<EdgeCandidate> assertionCandidates(
        String workspaceId,
        String nodeId,
        Direction direction,
        String relationType,
        TemporalQuerySpec spec,
        Instant queryTime,
        Instant knownAsOf,
        boolean[] scanCompleteness
    ) {
        Map<String, List<RelationAssertion>> byEdge = new LinkedHashMap<>();
        AssertionCursor cursor = AssertionCursor.start();
        Set<String> visitedCursors = new HashSet<>();
        AssertionQuery query = new AssertionQuery(
            knownAsOf, spec.includeSuperseded(), relationType, Set.of(), null, null, true
        );
        while (true) {
            AssertionPage page = assertionStore.findAdjacent(
                workspaceId,
                nodeId,
                Direction.BOTH,
                relationType,
                query,
                cursor,
                STORE_PAGE_SIZE
            );
            for (RelationAssertion assertion : page.items()) {
                String edgeId = edgeIdOf(workspaceId, assertion);
                if (edgeId != null) {
                    byEdge.computeIfAbsent(edgeId, ignored -> new ArrayList<>()).add(assertion);
                }
            }
            if (!page.hasMore()) {
                break;
            }
            String next = page.nextCursor();
            if (next == null || !visitedCursors.add(next)) {
                if (scanCompleteness != null) {
                    // More adjacent assertions are claimed but the continuation is missing,
                    // repeated, or cycling.
                    scanCompleteness[0] = false;
                }
                break;
            }
            cursor = new AssertionCursor(next);
        }
        List<EdgeCandidate> candidates = new ArrayList<>();
        for (Map.Entry<String, List<RelationAssertion>> entry : byEdge.entrySet()) {
            EdgeCandidate candidate = aggregateCandidate(
                workspaceId, entry.getValue(), spec, queryTime, knownAsOf, scanCompleteness
            );
            if (candidate == null) {
                continue;
            }
            EdgeTemporalView view = candidate.view();
            if (relationType != null && !relationType.equals(view.relationType())) {
                continue;
            }
            if (!matchesDirection(nodeId, direction, view.directionality().isSymmetric(),
                view.srcId(), view.tgtId())) {
                continue;
            }
            candidates.add(candidate);
        }
        candidates.sort(Comparator.comparing(candidate -> candidate.view().edgeId()));
        return candidates;
    }

    /**
     * Adds INACTIVE audit edges that exist only in the assertion history (for example after the
     * last assertion was retracted and its projection removed). Without this, {@code edgeView}
     * could reconstruct such an edge while traversal reported it as unreachable.
     */
    private List<EdgeCandidate> withAuditOnlyCandidates(
        String workspaceId,
        String nodeId,
        Direction direction,
        String relationType,
        TemporalQuerySpec spec,
        Instant queryTime,
        Instant knownAsOf,
        List<EdgeCandidate> current,
        boolean[] scanCompleteness
    ) {
        Set<String> known = new LinkedHashSet<>();
        for (EdgeCandidate candidate : current) {
            known.add(candidate.view().edgeId());
        }
        List<EdgeCandidate> merged = new ArrayList<>(current);
        for (EdgeCandidate candidate : assertionCandidates(
            workspaceId, nodeId, direction, relationType, spec, queryTime, knownAsOf, scanCompleteness
        )) {
            if (candidate.view().status() != EdgeStatus.INACTIVE) {
                continue;
            }
            if (!known.add(candidate.view().edgeId())) {
                continue;
            }
            merged.add(candidate);
        }
        if (merged.size() != current.size()) {
            merged.sort(Comparator.comparing(candidate -> candidate.view().edgeId()));
        }
        return merged;
    }

    private EdgeCandidate aggregateCandidate(
        String workspaceId,
        List<RelationAssertion> assertions,
        TemporalQuerySpec spec,
        Instant queryTime,
        Instant knownAsOf,
        boolean[] scanCompleteness
    ) {
        if (assertions == null || assertions.isEmpty()) {
            return null;
        }
        Instant evaluation = spec.effectiveAsOf(queryTime);
        Set<String> eligibleDocuments = eligibleDocumentIds(
            workspaceId, spec, knownAsOf, queryTime, scanCompleteness
        );
        List<RelationAssertion> active = new ArrayList<>();
        List<RelationAssertion> audit = new ArrayList<>();
        for (RelationAssertion assertion : assertions) {
            if (!assertionAccepted(
                workspaceId, assertion, spec, evaluation, queryTime, knownAsOf, eligibleDocuments,
                scanCompleteness
            )) {
                continue;
            }
            if (!visibleAt(assertion, knownAsOf)) {
                if (spec.includeSuperseded()) {
                    audit.add(assertion);
                }
                continue;
            }
            active.add(assertion);
        }
        if (!active.isEmpty()) {
            return buildCandidate(workspaceId, active, audit, false, knownAsOf);
        }
        if (!audit.isEmpty()) {
            return buildCandidate(workspaceId, audit, List.of(), true, knownAsOf);
        }
        return null;
    }

    private EdgeCandidate buildCandidate(
        String workspaceId,
        List<RelationAssertion> selected,
        List<RelationAssertion> auditContributors,
        boolean auditOnly,
        Instant knownAsOf
    ) {
        List<RelationAssertion> ordered = new ArrayList<>(selected);
        ordered.sort(Comparator.comparing(RelationAssertion::assertionId));
        List<RelationAssertion> orderedAudit = new ArrayList<>(auditContributors);
        orderedAudit.sort(Comparator.comparing(RelationAssertion::assertionId));
        RelationAssertion first = ordered.get(0);
        Endpoints endpoints = canonicalEndpoints(first);

        List<TimeInterval> windows = new ArrayList<>();
        Set<TimeKind> timeKinds = new LinkedHashSet<>();
        List<String> assertionIds = new ArrayList<>(ordered.size() + orderedAudit.size());
        boolean timeUnknown = false;
        Instant updatedAt = first.recordedAt();
        for (RelationAssertion assertion : ordered) {
            assertionIds.add(assertion.assertionId());
            timeKinds.add(assertion.timeKind());
            timeUnknown |= assertion.timeUnknown();
            updatedAt = TemporalIntervals.later(updatedAt, assertion.recordedAt());
            if (!assertion.timeUnknown() && assertion.timeKind() != TimeKind.TIMELESS) {
                // DOCUMENT_ONLY assertions must use the live document / provision windows: the
                // captured bounds may have been corrected or extended after ingestion, and using
                // them here would clip the edge even though document gating accepted it.
                List<TimeInterval> effective = effectiveWindows(workspaceId, assertion, knownAsOf);
                if (effective != null) {
                    windows.addAll(effective);
                }
            }
        }
        for (RelationAssertion assertion : orderedAudit) {
            assertionIds.add(assertion.assertionId());
            updatedAt = TemporalIntervals.later(updatedAt, assertion.recordedAt());
        }
        assertionIds.sort(String::compareTo);
        List<TimeInterval> merged = TemporalIntervals.merge(windows);
        EdgeTemporalView view = new EdgeTemporalView(
            edgeIdOf(workspaceId, first),
            first.relationType(),
            first.directionality(),
            endpoints.srcId(),
            endpoints.tgtId(),
            merged,
            assertionIds,
            timeUnknown,
            auditOnly ? EdgeStatus.INACTIVE : EdgeStatus.ACTIVE,
            1.0d,
            updatedAt,
            ordered.stream().map(assertion -> new TemporalGraphView.EdgeSourceRef(
                edgeIdOf(workspaceId, first), assertion.assertionId(),
                assertion.sourceDocumentId(), assertion.sourceChunkId(),
                assertion.sourceRevisionId(),
                sourceTextSha256(assertion),
                evidenceOf(assertion))).toList(),
            !timeUnknown && merged.isEmpty() && timeKinds.contains(TimeKind.TIMELESS),
            ordered.stream().anyMatch(assertion -> assertion.validitySource() == null
                || !assertion.validitySource().isSupportedInFirstRelease() || assertion.provisionUnresolved())
        );
        boolean timeless = view.timeless();
        boolean documentScoped = ordered.stream()
            .allMatch(assertion -> assertion.validitySource() != null
                && assertion.validitySource().isDocumentScoped());
        return new EdgeCandidate(view, timeKinds, timeless, List.copyOf(ordered), documentScoped);
    }

    private static String sourceTextSha256(RelationAssertion assertion) {
        Map<String, Object> attributes = assertion.attributes();
        Object stored = attributes == null ? null : attributes.get(SourceTextProof.RESERVED_ATTRIBUTE);
        return stored instanceof String text && !text.isBlank() ? text : null;
    }

    /** Only evidence recorded for this assertion's own document/chunk proves this source. */
    private static List<AssertionEvidence> evidenceOf(RelationAssertion assertion) {
        List<AssertionEvidence> evidence = assertion.evidence();
        if (evidence == null || evidence.isEmpty()) {
            return List.of();
        }
        return evidence.stream()
            .filter(item -> Objects.equals(item.documentId(), assertion.sourceDocumentId())
                && Objects.equals(item.chunkId(), assertion.sourceChunkId()))
            .toList();
    }

    /**
     * Windows that govern this assertion at the knowledge cutoff. DOCUMENT_ONLY validity is
     * governed by the document / provision views, so a correction or extension recorded after
     * ingestion replaces the captured bounds instead of being clipped by them.
     */
    private List<TimeInterval> effectiveWindows(
        String workspaceId,
        RelationAssertion assertion,
        Instant knownAsOf
    ) {
        if (assertion.validitySource() == ValiditySource.DOCUMENT_ONLY && documentValidityStore != null) {
            String documentId = firstDocumentId(assertion);
            if (documentId != null) {
                DocumentValidity document = documentValidityStore
                    .findAsOf(workspaceId, documentId, knownAsOf)
                    .orElse(null);
                DocumentValiditySnapshot snapshot = assertion.documentValiditySnapshot();
                List<TimeInterval> windows = document != null
                    ? document.inForceWindows()
                    : snapshot == null ? null : snapshot.inForceWindows();
                // Resolve the provision before deciding whether the document carries a live
                // signal: an overriding provision can be determinable even when the parent
                // document window is empty, and using captured bounds there would clip it.
                if (assertion.sourceProvisionId() != null) {
                    for (DocumentProvisionValidity provision : documentValidityStore
                        .provisionsAsOf(workspaceId, documentId, knownAsOf)) {
                        if (provision.provisionId().equals(assertion.sourceProvisionId())) {
                            windows = provision.inForceWindows();
                            break;
                        }
                    }
                }
                if (windows != null && !windows.isEmpty()) {
                    return windows;
                }
                // A document without any determinable window (metadata only, or only unknown
                // starts) carries no live signal; fall back to the captured assertion bounds.
            }
        }
        return assertion.validFrom() == null
            ? null
            : List.of(new TimeInterval(assertion.validFrom(), assertion.validTo(), assertion.timePrecision()));
    }

    private boolean assertionAccepted(
        String workspaceId,
        RelationAssertion assertion,
        TemporalQuerySpec spec,
        Instant evaluation,
        Instant queryTime,
        Instant knownAsOf,
        Set<String> eligibleDocuments,
        boolean[] scanCompleteness
    ) {
        if (spec.usesValidityAxis()) {
            if (spec.timeUnknownPolicy() == TimeUnknownPolicy.REQUIRE && !assertion.timeUnknown()) {
                return false;
            }
            if (!spec.timeKinds().isEmpty() && !spec.timeKinds().contains(assertion.timeKind())) {
                return false;
            }
            if (assertion.timeKind() == TimeKind.PLAN
                && !spec.includePlans()
                && !evaluation.isAfter(queryTime)) {
                return false;
            }
            if (assertion.timeUnknown()) {
                if (spec.timeUnknownPolicy() == TimeUnknownPolicy.EXCLUDE) {
                    return false;
                }
            } else if (assertion.timeKind() == TimeKind.TIMELESS) {
                if (spec.timeUnknownPolicy() == TimeUnknownPolicy.REQUIRE) {
                    return false;
                }
            } else if (assertion.validitySource() != ValiditySource.DOCUMENT_ONLY
                || documentValidityStore == null) {
                // knownAsOf only changes which versions are visible; valid time is always evaluated
                // at asOf ?? query time. DOCUMENT_ONLY validity is evaluated against the document
                // windows below so corrected or extended windows are not clipped by the assertion;
                // without a document store the captured assertion window is the only signal left.
                boolean hits = spec.asOf() != null
                    ? assertion.containsValidInstant(spec.asOf())
                    : spec.hasRange()
                        ? assertion.overlapsValidRange(spec.from(), spec.to())
                        : assertion.containsValidInstant(evaluation);
                if (!hits) {
                    return false;
                }
            }
        }
        return documentAccepted(
            workspaceId, assertion, spec, evaluation, knownAsOf, eligibleDocuments, scanCompleteness
        );
    }

    private boolean documentAccepted(
        String workspaceId,
        RelationAssertion assertion,
        TemporalQuerySpec spec,
        Instant evaluation,
        Instant knownAsOf,
        Set<String> eligibleDocuments,
        boolean[] scanCompleteness
    ) {
        if (documentValidityStore == null) {
            return true;
        }
        DocumentStatusFilter filter = spec.documentStatusFilter();
        if (filter == DocumentStatusFilter.ANY && eligibleDocuments == null) {
            return true;
        }
        ValiditySource source = assertion.validitySource();
        if (source == null || !source.isDocumentScoped()) {
            return true;
        }
        String documentId = firstDocumentId(assertion);
        if (documentId == null) {
            return filter != DocumentStatusFilter.IN_FORCE && eligibleDocuments == null;
        }
        if (eligibleDocuments != null && !eligibleDocuments.contains(documentId)) {
            return false;
        }
        DocumentValidity document = documentValidityStore
            .findAsOf(workspaceId, documentId, knownAsOf)
            .orElse(null);
        DocumentValiditySnapshot snapshot = assertion.documentValiditySnapshot();
        if (document == null && snapshot == null) {
            return spec.timeUnknownPolicy() == TimeUnknownPolicy.INCLUDE;
        }
        List<TimeInterval> windows = document == null ? snapshot.inForceWindows() : document.inForceWindows();
        if (assertion.sourceProvisionId() != null) {
            for (DocumentProvisionValidity provision : documentValidityStore
                .provisionsAsOf(workspaceId, documentId, knownAsOf)) {
                if (provision.provisionId().equals(assertion.sourceProvisionId())) {
                    // Non-overriding windows are already clipped to the document window and reflect
                    // suspension/repeal of that provision.
                    windows = provision.inForceWindows();
                    break;
                }
            }
        }
        if (spec.hasRange()) {
            if (filter == DocumentStatusFilter.IN_FORCE) {
                return TemporalIntervals.anyOverlaps(windows, spec.from(), spec.to());
            }
            if (filter == DocumentStatusFilter.REPEALED) {
                // Range REPEALED is defined by an ending event inside the range, regardless of
                // whether the document was still in force earlier in that range.
                return hasEndingEvent(
                    workspaceId, documentId, knownAsOf, null, spec.from(), spec.to(), scanCompleteness
                );
            }
            return true;
        }
        Instant validAt = spec.asOf() != null ? spec.asOf() : evaluation;
        boolean inForce = TemporalIntervals.anyContains(windows, validAt);
        if (filter == DocumentStatusFilter.IN_FORCE) {
            return inForce;
        }
        if (filter == DocumentStatusFilter.REPEALED) {
            // No asOf and no range: the captured request time is the implicit point, so a future
            // repeal cannot satisfy a current query and a natural expiry is not "repealed".
            return !inForce && hasEndingEvent(
                workspaceId, documentId, knownAsOf, validAt, null, null, scanCompleteness
            );
        }
        return true;
    }

    private Set<String> eligibleDocumentIds(
        String workspaceId,
        TemporalQuerySpec spec,
        Instant knownAsOf,
        Instant queryTime,
        boolean[] scanCompleteness
    ) {
        if (documentValidityStore == null) {
            return null;
        }
        boolean narrowed = !spec.documentTypes().isEmpty()
            || spec.documentScope() != null
            || spec.documentSelection() == DocumentSelection.LATEST_IN_FORCE;
        if (!narrowed) {
            return null;
        }
        List<DocumentValidity> candidates = new ArrayList<>();
        if (spec.documentSelection() == DocumentSelection.LATEST_IN_FORCE) {
            DocumentValidityStore.DocumentPage page = documentValidityStore.findLatestInForce(
                workspaceId, spec.documentTypes(), spec.effectiveAsOf(queryTime), knownAsOf,
                spec.documentScope(), 0
            );
            candidates.addAll(page.items());
            if ((!page.complete() || page.hasMore()) && scanCompleteness != null) {
                scanCompleteness[0] = false;
            }
        } else {
            String cursor = null;
            Set<String> visitedCursors = new HashSet<>();
            while (true) {
                DocumentValidityStore.DocumentPage page = documentValidityStore.findByWorkspace(
                    workspaceId, DocumentStatusFilter.ANY, knownAsOf, cursor, DOCUMENT_PAGE_SIZE
                );
                candidates.addAll(page.items());
                if (!page.complete() && scanCompleteness != null) {
                    scanCompleteness[0] = false;
                }
                String next = page.nextCursor();
                boolean canContinue = next != null && visitedCursors.add(next);
                if (!page.hasMore() || !canContinue) {
                    if (page.hasMore() && !canContinue && scanCompleteness != null) {
                        // There are more matches but the continuation is missing, repeated, or
                        // cycling: the scan cannot finish, so traversal must not claim completeness.
                        scanCompleteness[0] = false;
                    }
                    break;
                }
                cursor = next;
                if (candidates.size() >= MAX_DOCUMENTS) {
                    // There is at least one more page we are not reading.
                    if (scanCompleteness != null) {
                        scanCompleteness[0] = false;
                    }
                    break;
                }
            }
        }
        Set<String> ids = new LinkedHashSet<>();
        for (DocumentValidity validity : candidates) {
            if (!spec.documentTypes().isEmpty() && !spec.documentTypes().contains(validity.documentType())) {
                continue;
            }
            if (spec.documentScope() != null && !spec.documentScope().matches(validity)) {
                continue;
            }
            ids.add(validity.documentId());
        }
        return ids;
    }

    private boolean hasEndingEvent(
        String workspaceId,
        String documentId,
        Instant knownAsOf,
        Instant pointAt,
        Instant rangeFrom,
        Instant rangeTo,
        boolean[] completeness
    ) {
        if (documentValidityStore == null) {
            return false;
        }
        List<DocumentLifecycleEvent> events = loadEvents(workspaceId, documentId, knownAsOf, completeness);
        return DocumentEndingEvents.hasEndingEvent(events, knownAsOf, pointAt, rangeFrom, rangeTo);
    }

    /**
     * Reads every lifecycle event visible at {@code knownAsOf}, paging by sequence so a later
     * repeal or correction is never silently dropped. Exhausting the hard cap marks the caller's
     * scan as incomplete.
     */
    private List<DocumentLifecycleEvent> loadEvents(
        String workspaceId,
        String documentId,
        Instant knownAsOf,
        boolean[] completeness
    ) {
        List<DocumentLifecycleEvent> result = new ArrayList<>();
        // The store's cursor is exclusive and stores number the first event 0, so a full scan must
        // start below the first possible sequence.
        long cursor = -1L;
        while (result.size() < MAX_EVENTS) {
            List<DocumentLifecycleEvent> page = documentValidityStore.events(
                workspaceId, documentId, knownAsOf, cursor, EVENT_PAGE_SIZE
            );
            result.addAll(page);
            if (page.size() < EVENT_PAGE_SIZE) {
                return result;
            }
            long lastSequence = page.get(page.size() - 1).sequence();
            if (lastSequence <= cursor) {
                if (completeness != null) {
                    completeness[0] = false;
                }
                return result;
            }
            cursor = lastSequence;
        }
        if (completeness != null) {
            completeness[0] = false;
        }
        return result;
    }

    private static String firstDocumentId(RelationAssertion assertion) {
        if (assertion.sourceDocumentId() != null) {
            return assertion.sourceDocumentId();
        }
        for (var evidence : assertion.evidence()) {
            if (evidence.documentId() != null) {
                return evidence.documentId();
            }
        }
        return null;
    }

    private static EdgeTemporalView withStatus(EdgeTemporalView view, EdgeStatus status) {
        return new EdgeTemporalView(
            view.edgeId(),
            view.relationType(),
            view.directionality(),
            view.srcId(),
            view.tgtId(),
            view.validityWindows(),
            view.assertionIds(),
            view.timeUnknown(),
            status,
            view.weight(),
            view.updatedAt(),
            view.sources(),
            view.timeless(),
            view.unverifiedValidity()
        );
    }

    private List<RelationAssertion> loadEdgeAssertions(
        String workspaceId,
        String edgeId,
        TemporalQuerySpec spec,
        Instant knownAsOf,
        boolean[] scanCompleteness
    ) {
        AssertionQuery query = new AssertionQuery(
            knownAsOf, spec.includeSuperseded(), null, Set.of(), null, null, true
        );
        AssertionCursor cursor = AssertionCursor.start();
        Set<String> visitedCursors = new HashSet<>();
        List<RelationAssertion> result = new ArrayList<>();
        while (true) {
            AssertionPage page = assertionStore.findByEdge(workspaceId, edgeId, query, cursor, STORE_PAGE_SIZE);
            result.addAll(page.items());
            if (!page.hasMore()) {
                break;
            }
            String next = page.nextCursor();
            if (next == null || !visitedCursors.add(next)) {
                if (scanCompleteness != null) {
                    // More assertions are claimed for this edge but the continuation is missing,
                    // repeated, or cycling.
                    scanCompleteness[0] = false;
                }
                break;
            }
            cursor = new AssertionCursor(next);
        }
        return result;
    }

    private NeighborPage page(
        List<EdgeCandidate> candidates,
        TemporalQuerySpec spec,
        int limit,
        String cursor,
        Instant queryTime
    ) {
        List<EdgeTemporalView> edges = new ArrayList<>();
        Counters counters = new Counters();
        boolean legacy = spec.disablesAllFilters();
        boolean hasMore = false;
        for (int index = 0; index < candidates.size(); index++) {
            EdgeCandidate candidate = candidates.get(index);
            if (cursor != null && candidate.view().edgeId().compareTo(cursor) <= 0) {
                continue;
            }
            if (legacy || accepts(candidate, spec, counters, queryTime)) {
                if (edges.size() >= limit) {
                    hasMore = true;
                    break;
                }
                edges.add(candidate.view());
            }
            if (edges.size() == limit && index < candidates.size() - 1) {
                hasMore = true;
                break;
            }
        }
        String nextCursor = hasMore && !edges.isEmpty() ? edges.get(edges.size() - 1).edgeId() : null;
        return new NeighborPage(edges, nextCursor, hasMore, counters.filteredOut, counters.unknownExcluded);
    }

    private boolean accepts(
        EdgeCandidate candidate,
        TemporalQuerySpec spec,
        Counters counters,
        Instant queryTime
    ) {
        EdgeTemporalView view = candidate.view();
        if (view.status() == EdgeStatus.CONFLICT && !spec.includeConflicts()) {
            counters.filteredOut++;
            return false;
        }
        if (view.status() == EdgeStatus.INACTIVE && !spec.includeSuperseded()) {
            counters.filteredOut++;
            return false;
        }
        if (spec.usesValidityAxis()) {
            boolean futurePlan = candidate.plannedOnly()
                && spec.asOf() != null
                && spec.asOf().isAfter(queryTime);
            if (!spec.includePlans() && candidate.plannedOnly() && !futurePlan) {
                counters.filteredOut++;
                return false;
            }
            if (!spec.timeKinds().isEmpty() && !candidate.timeKinds().isEmpty()
                && candidate.timeKinds().stream().noneMatch(spec.timeKinds()::contains)) {
                counters.filteredOut++;
                return false;
            }
            if (view.timeUnknown()) {
                if (spec.timeUnknownPolicy() == TimeUnknownPolicy.EXCLUDE) {
                    counters.unknownExcluded++;
                    counters.filteredOut++;
                    return false;
                }
            } else if (spec.timeUnknownPolicy() == TimeUnknownPolicy.REQUIRE) {
                counters.filteredOut++;
                return false;
            }
        }
        if (!spec.usesValidityAxis()) {
            return true;
        }
        // A REPEALED document filter selects edges whose source document was ended by the query
        // point or inside the range. For document-scoped edges the edge windows are the document
        // windows, so re-checking them here would reject exactly the ended documents the filter
        // asked for; documentAccepted already applied the REPEALED truth table.
        boolean repealedDocumentQuery = spec.documentStatusFilter() == DocumentStatusFilter.REPEALED
            && candidate.documentScoped();
        if (!candidate.timeless() && !view.timeUnknown() && !repealedDocumentQuery) {
            boolean hits = spec.asOf() != null
                ? view.validAt(spec.asOf())
                : spec.hasRange()
                    ? TemporalIntervals.anyOverlaps(view.validityWindows(), spec.from(), spec.to())
                    : view.validAt(spec.effectiveAsOf(queryTime));
            if (!hits) {
                counters.filteredOut++;
                return false;
            }
        }
        return true;
    }

    private static boolean visibleAt(RelationAssertion assertion, Instant knownAsOf) {
        if (knownAsOf != null && assertion.recordedAt().isAfter(knownAsOf)) {
            return false;
        }
        if (assertion.supersededAt() != null && (knownAsOf == null || !assertion.supersededAt().isAfter(knownAsOf))) {
            return false;
        }
        if (assertion.retractedAt() != null && (knownAsOf == null || !assertion.retractedAt().isAfter(knownAsOf))) {
            return false;
        }
        return true;
    }

    private static String edgeIdOf(String workspaceId, RelationAssertion assertion) {
        if (workspaceId == null) {
            return null;
        }
        Endpoints endpoints = canonicalEndpoints(assertion);
        try {
            return FactIdentity.edgeId(
                workspaceId,
                assertion.relationType(),
                assertion.directionality(),
                endpoints.srcId(),
                endpoints.tgtId()
            );
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private static Endpoints canonicalEndpoints(RelationAssertion assertion) {
        String srcId = assertion.subject().entityId();
        String tgtId = assertion.object().entityId();
        if (assertion.directionality().isSymmetric()
            && srcId.strip().toLowerCase(java.util.Locale.ROOT)
                .compareTo(tgtId.strip().toLowerCase(java.util.Locale.ROOT)) > 0) {
            String swap = srcId;
            srcId = tgtId;
            tgtId = swap;
        }
        return new Endpoints(srcId, tgtId);
    }

    private static EdgeTemporalView toView(RelationEdgeProjection projection) {
        return new EdgeTemporalView(
            projection.edgeId(),
            projection.relationType(),
            projection.directionality(),
            projection.srcId(),
            projection.tgtId(),
            projection.validityWindows(),
            projection.assertionIds(),
            projection.timeUnknown(),
            projection.status(),
            projection.weight(),
            projection.updatedAt()
        );
    }

    /**
     * Structural check: does this edge have any assertion layer at all? The cutoff is deliberately
     * open-ended because this only decides whether the projection may be used as a fallback, not
     * whether the edge is visible; a query pinned before ingestion must not resurrect a projection.
     */
    private boolean hasAssertionHistory(String workspaceId, String edgeId) {
        AssertionQuery query = new AssertionQuery(OPEN_ENDED, true, null, Set.of(), null, null, true);
        AssertionPage page = assertionStore.findByEdge(
            workspaceId, edgeId, query, AssertionCursor.start(), 1
        );
        return !page.items().isEmpty();
    }

    private static TemporalValidationException incompleteScan(String operation, String workspaceId) {
        return new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_SCAN_INCOMPLETE,
            operation + " could not complete its scan for workspace " + workspaceId
        );
    }

    private static boolean isTimeless(EdgeTemporalView view) {
        return view.validityWindows().isEmpty() && !view.timeUnknown();
    }

    private static boolean matchesDirection(
        String nodeId,
        Direction direction,
        boolean symmetric,
        String srcId,
        String tgtId
    ) {
        boolean source = srcId.equals(nodeId);
        boolean target = tgtId.equals(nodeId);
        if (direction != Direction.BOTH && symmetric) {
            return source || target;
        }
        return switch (direction) {
            case OUT -> source;
            case IN -> target;
            case BOTH -> source || target;
        };
    }

    private static String otherEndpoint(String nodeId, EdgeTemporalView edge) {
        if (nodeId.equals(edge.srcId())) {
            return edge.tgtId();
        }
        if (nodeId.equals(edge.tgtId())) {
            return edge.srcId();
        }
        return null;
    }

    private record Endpoints(String srcId, String tgtId) {
    }

    private record EdgeCandidate(
        EdgeTemporalView view,
        Set<TimeKind> timeKinds,
        boolean timeless,
        List<RelationAssertion> assertions,
        boolean documentScoped
    ) {
        private boolean plannedOnly() {
            return !timeKinds.isEmpty() && timeKinds.stream().allMatch(kind -> kind == TimeKind.PLAN);
        }
    }

    private static final class Counters {
        private int filteredOut;
        private int unknownExcluded;
    }
}
