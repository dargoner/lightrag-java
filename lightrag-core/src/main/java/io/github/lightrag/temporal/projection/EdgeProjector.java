package io.github.lightrag.temporal.projection;

import io.github.lightrag.temporal.AssertionCursor;
import io.github.lightrag.temporal.AssertionEvidence;
import io.github.lightrag.temporal.AssertionPage;
import io.github.lightrag.temporal.AssertionQuery;
import io.github.lightrag.temporal.AssertionStatus;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.EdgeStatus;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.ProjectionEvent;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationAssertionStore;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.RelationProjectionOutbox;
import io.github.lightrag.temporal.RelationProjectionStore;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalIntervals;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Projects transaction-active assertions into predicate-level edges. The projector never deletes
 * an edge because of natural expiry; only tombstones or the absence of active assertions delete.
 */
public final class EdgeProjector {

    private static final int ASSERTION_PAGE_SIZE = 200;
    private static final Duration LEASE_DURATION = Duration.ofMinutes(1);
    private static final Comparator<RelationAssertion> ASSERTION_ORDER =
        Comparator.comparing(RelationAssertion::recordedAt)
            .thenComparingInt(RelationAssertion::versionNo)
            .thenComparing(RelationAssertion::assertionId);

    private final String workspaceId;
    private final RelationAssertionStore assertionStore;
    private final RelationProjectionStore projectionStore;
    private final RelationProjectionOutbox outbox;

    public EdgeProjector(
        String workspaceId,
        RelationAssertionStore assertionStore,
        RelationProjectionStore projectionStore,
        RelationProjectionOutbox outbox
    ) {
        this.workspaceId = Objects.requireNonNull(workspaceId, "workspaceId");
        this.assertionStore = Objects.requireNonNull(assertionStore, "assertionStore");
        this.projectionStore = Objects.requireNonNull(projectionStore, "projectionStore");
        this.outbox = Objects.requireNonNull(outbox, "outbox");
    }

    public Optional<RelationEdgeProjection> rebuild(String edgeId, Instant at) {
        return rebuild(edgeId, at, List.of());
    }

    public Optional<RelationEdgeProjection> rebuild(
        String edgeId,
        Instant at,
        List<RelationAssertion> conflictingFacts
    ) {
        Instant projectionTime = at == null ? Instant.now() : at;
        long version = currentVersion(edgeId) + 1;
        return build(edgeId, projectionTime, version, loadActiveAssertions(edgeId, projectionTime), conflictingFacts);
    }

    public ProjectionRunResult projectPending(String owner, int batchSize, Instant now) {
        Objects.requireNonNull(owner, "owner");
        Instant at = now == null ? Instant.now() : now;
        List<ProjectionEvent> claimed = outbox.claim(workspaceId, batchSize, owner, at.plus(LEASE_DURATION));
        int processed = 0;
        int failed = 0;
        int skipped = 0;
        for (int index = 0; index < claimed.size(); index++) {
            ProjectionEvent event = claimed.get(index);
            try {
                Outcome outcome = projectEvent(event, at);
                if (outcome == Outcome.PROCESSED) {
                    processed++;
                } else {
                    skipped++;
                }
                if (!outbox.markProcessed(workspaceId, event.eventId(), owner, event.leaseGeneration(), at)) {
                    skipped += claimed.size() - index - 1;
                    break;
                }
            } catch (RuntimeException exception) {
                failed++;
                if (!outbox.markFailed(
                    workspaceId,
                    event.eventId(),
                    owner,
                    event.leaseGeneration(),
                    exception.getMessage(),
                    null
                )) {
                    skipped += claimed.size() - index - 1;
                    break;
                }
            }
        }
        return new ProjectionRunResult(claimed.size(), processed, failed, skipped);
    }

    private Outcome projectEvent(ProjectionEvent event, Instant at) {
        if (!leaseAlive(event)) {
            return Outcome.SKIPPED;
        }
        boolean deleted = event.tombstone() || ProjectionEvent.DELETE.equalsIgnoreCase(event.eventType());
        long version = Math.max(event.sourceWatermark(), event.payloadVersion()) + 1;
        if (deleted) {
            return fenced(event, () -> {
                if (version <= currentVersion(event.edgeId())) {
                    return Outcome.SKIPPED;
                }
                projectionStore.delete(workspaceId, event.edgeId(), version, at);
                return Outcome.PROCESSED;
            });
        }
        List<RelationAssertion> active = loadActiveAssertions(event.edgeId(), at);
        if (active.isEmpty()) {
            return fenced(event, () -> {
                if (version <= currentVersion(event.edgeId())) {
                    return Outcome.SKIPPED;
                }
                projectionStore.delete(workspaceId, event.edgeId(), version, at);
                return Outcome.PROCESSED;
            });
        }
        Optional<RelationEdgeProjection> projection = build(event.edgeId(), at, version, active, List.of());
        if (projection.isEmpty()) {
            return fenced(event, () -> {
                if (version <= currentVersion(event.edgeId())) {
                    return Outcome.SKIPPED;
                }
                projectionStore.delete(workspaceId, event.edgeId(), version, at);
                return Outcome.PROCESSED;
            });
        }
        return fenced(event, () -> {
            if (version <= currentVersion(event.edgeId())) {
                return Outcome.SKIPPED;
            }
            return projectionStore.saveIfNewer(projection.get()).accepted()
                ? Outcome.PROCESSED
                : Outcome.SKIPPED;
        });
    }

    /**
     * Runs a projection mutation only while the caller still owns the lease. The outbox validates
     * the lease generation in the same critical section that grants it, so a worker whose lease
     * expired and was reclaimed cannot persist a stale projection.
     */
    private Outcome fenced(ProjectionEvent event, java.util.function.Supplier<Outcome> mutation) {
        return outbox.withLease(
            workspaceId, event.eventId(), event.leaseOwner(), event.leaseGeneration(), mutation
        ).orElse(Outcome.SKIPPED);
    }

    private boolean leaseAlive(ProjectionEvent event) {
        return outbox.isLeaseValid(
            workspaceId, event.eventId(), event.leaseOwner(), event.leaseGeneration()
        );
    }

    private List<RelationAssertion> loadActiveAssertions(String edgeId, Instant at) {
        AssertionQuery query = new AssertionQuery(at, false, null, Set.of(edgeId), null, null, true);
        AssertionCursor cursor = AssertionCursor.start();
        Set<String> visitedCursors = new HashSet<>();
        Map<String, RelationAssertion> active = new LinkedHashMap<>();
        while (true) {
            AssertionPage page = assertionStore.findByEdge(workspaceId, edgeId, query, cursor, ASSERTION_PAGE_SIZE);
            for (RelationAssertion assertion : page.items()) {
                if (assertion.status() == AssertionStatus.ACTIVE) {
                    active.putIfAbsent(assertion.assertionId(), assertion);
                }
            }
            if (!page.hasMore()) {
                break;
            }
            String next = page.nextCursor();
            if (next == null || !visitedCursors.add(next)) {
                // Publishing a projection from a partial scan would permanently under-project the
                // edge, so refuse the rebuild instead of returning what was read.
                throw new TemporalValidationException(
                    TemporalDiagnostics.TEMPORAL_SCAN_INCOMPLETE,
                    "assertion scan for edge " + edgeId + " cannot continue: "
                        + (next == null ? "missing continuation cursor" : "cursor cycle at " + next)
                );
            }
            cursor = new AssertionCursor(next);
        }
        List<RelationAssertion> result = new ArrayList<>(active.values());
        result.sort(ASSERTION_ORDER);
        return result;
    }

    private Optional<RelationEdgeProjection> build(
        String edgeId,
        Instant at,
        long projectionVersion,
        List<RelationAssertion> assertions,
        List<RelationAssertion> conflictingFacts
    ) {
        if (assertions.isEmpty()) {
            return Optional.empty();
        }
        RelationAssertion first = assertions.get(0);
        RelationAssertion latest = assertions.get(assertions.size() - 1);
        Endpoints endpoints = endpoints(first);
        String expectedEdgeId = FactIdentity.edgeId(
            workspaceId,
            endpoints.relationType(),
            endpoints.directionality(),
            endpoints.srcId(),
            endpoints.tgtId()
        );
        if (!expectedEdgeId.equals(edgeId)) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_INVALID_INTERVAL,
                "assertions do not match edge " + edgeId + ": " + expectedEdgeId
            );
        }

        List<TimeInterval> windows = new ArrayList<>();
        Set<TimeKind> timeKinds = new LinkedHashSet<>();
        List<String> assertionIds = new ArrayList<>(assertions.size());
        Set<String> chunkIds = new LinkedHashSet<>();
        Set<String> filePaths = new LinkedHashSet<>();
        double confidence = 0.0d;
        boolean timeUnknown = false;
        for (RelationAssertion assertion : assertions) {
            assertionIds.add(assertion.assertionId());
            timeKinds.add(assertion.timeKind());
            confidence = Math.max(confidence, assertion.confidence());
            timeUnknown |= assertion.timeUnknown();
            if (!assertion.timeUnknown() && assertion.timeKind() != TimeKind.TIMELESS && assertion.validFrom() != null) {
                windows.add(new TimeInterval(assertion.validFrom(), assertion.validTo(), assertion.timePrecision()));
            }
            for (AssertionEvidence evidence : assertion.evidence()) {
                chunkIds.add(evidence.chunkId());
                if (evidence.sourceFile() != null && !evidence.sourceFile().isBlank()) {
                    filePaths.add(evidence.sourceFile());
                }
            }
        }
        List<TimeInterval> merged = TemporalIntervals.merge(windows);
        TimeInterval mainWindow = mainWindow(merged, at);
        List<String> attributeConflicts = attributeConflicts(assertions);

        return Optional.of(new RelationEdgeProjection(
            edgeId,
            workspaceId,
            endpoints.relationType(),
            endpoints.directionality(),
            endpoints.srcId(),
            endpoints.tgtId(),
            merged,
            mainWindow == null ? null : mainWindow.from(),
            mainWindow == null ? null : mainWindow.to(),
            latest.timeKind(),
            timeKinds,
            precision(merged),
            timeUnknown,
            conflictingFacts == null || conflictingFacts.isEmpty() ? EdgeStatus.ACTIVE : EdgeStatus.CONFLICT,
            assertionIds,
            latest.ontologyVersion(),
            latest.contractHash(),
            confidence,
            latest.attributes(),
            attributeConflicts,
            description(assertions),
            keywords(latest),
            1.0d,
            List.copyOf(chunkIds),
            List.copyOf(filePaths),
            projectionVersion,
            at
        ));
    }

    private Endpoints endpoints(RelationAssertion assertion) {
        String srcId = assertion.subject().entityId();
        String tgtId = assertion.object().entityId();
        Directionality directionality = assertion.directionality();
        if (directionality.isSymmetric() && normalize(srcId).compareTo(normalize(tgtId)) > 0) {
            String swap = srcId;
            srcId = tgtId;
            tgtId = swap;
        }
        return new Endpoints(assertion.relationType(), directionality, srcId, tgtId);
    }

    private long currentVersion(String edgeId) {
        return projectionStore.versions(workspaceId).getOrDefault(edgeId, 0L);
    }

    private static TimeInterval mainWindow(List<TimeInterval> windows, Instant at) {
        if (windows.isEmpty()) {
            return null;
        }
        for (TimeInterval window : windows) {
            if (window.contains(at)) {
                return window;
            }
        }
        return windows.get(windows.size() - 1);
    }

    private static TimePrecision precision(List<TimeInterval> windows) {
        TimePrecision result = null;
        for (TimeInterval window : windows) {
            result = result == null ? window.precision() : TemporalIntervals.earlierPrecision(result, window.precision());
        }
        return result == null ? TimePrecision.UNKNOWN : result;
    }

    private static List<String> attributeConflicts(List<RelationAssertion> assertions) {
        Map<String, Set<String>> valuesByKey = new LinkedHashMap<>();
        for (RelationAssertion assertion : assertions) {
            for (Map.Entry<String, Object> entry : assertion.attributes().entrySet()) {
                valuesByKey.computeIfAbsent(entry.getKey(), ignored -> new LinkedHashSet<>())
                    .add(String.valueOf(entry.getValue()));
            }
        }
        Set<String> conflicts = new TreeSet<>();
        valuesByKey.forEach((key, values) -> {
            if (values.size() > 1) {
                conflicts.add(key);
            }
        });
        return List.copyOf(conflicts);
    }

    private static String description(List<RelationAssertion> assertions) {
        for (int index = assertions.size() - 1; index >= 0; index--) {
            String description = assertions.get(index).description();
            if (description != null) {
                return description;
            }
        }
        return null;
    }

    private static String keywords(RelationAssertion latest) {
        Object keywords = latest.attributes().get("keywords");
        return keywords == null ? null : String.valueOf(keywords);
    }

    private static String normalize(String value) {
        return value.strip().toLowerCase(Locale.ROOT);
    }

    private enum Outcome {
        PROCESSED,
        SKIPPED
    }

    private record Endpoints(String relationType, Directionality directionality, String srcId, String tgtId) {
    }

    public record ProjectionRunResult(int claimed, int processed, int failed, int skipped) {
    }
}
