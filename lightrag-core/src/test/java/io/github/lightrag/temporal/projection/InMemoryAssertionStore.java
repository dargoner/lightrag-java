package io.github.lightrag.temporal.projection;

import io.github.lightrag.temporal.AssertionCursor;
import io.github.lightrag.temporal.AssertionPage;
import io.github.lightrag.temporal.AssertionQuery;
import io.github.lightrag.temporal.AssertionStatus;
import io.github.lightrag.temporal.Direction;
import io.github.lightrag.temporal.FactBinding;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationAssertionStore;
import io.github.lightrag.temporal.TimeInterval;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Test-only append-only assertion store with the same transaction visibility rules as the
 * relational implementation.
 */
class InMemoryAssertionStore implements RelationAssertionStore {

    private final Map<String, LinkedHashMap<String, RelationAssertion>> byWorkspace = new LinkedHashMap<>();

    @Override
    public synchronized RelationAssertion append(RelationAssertion assertion) {
        byWorkspace.computeIfAbsent(assertion.workspaceId(), ignored -> new LinkedHashMap<>())
            .put(assertion.assertionId(), assertion);
        return assertion;
    }

    @Override
    public synchronized Optional<RelationAssertion> find(String workspaceId, String assertionId) {
        return Optional.ofNullable(
            byWorkspace.getOrDefault(workspaceId, new LinkedHashMap<>()).get(assertionId)
        );
    }

    @Override
    public synchronized AssertionPage findByFact(
        String workspaceId,
        String factId,
        AssertionQuery query,
        AssertionCursor cursor,
        int limit
    ) {
        return page(matching(workspaceId, query, assertion -> assertion.factId().equals(factId)), cursor, limit);
    }

    @Override
    public synchronized AssertionPage findByEdge(
        String workspaceId,
        String edgeId,
        AssertionQuery query,
        AssertionCursor cursor,
        int limit
    ) {
        return page(matching(workspaceId, query, assertion -> edgeId.equals(edgeIdOf(assertion))), cursor, limit);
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
        return page(
            matching(workspaceId, query, assertion -> incident(assertion, entityId, direction, relationType)),
            cursor,
            limit
        );
    }

    @Override
    public synchronized AssertionPage findAll(
        String workspaceId,
        AssertionQuery query,
        AssertionCursor cursor,
        int limit
    ) {
        return page(matching(workspaceId, query, assertion -> true), cursor, limit);
    }

    @Override
    public synchronized List<FactBinding> findActiveFacts(
        String workspaceId,
        String relationType,
        Map<String, String> keyRoles,
        TimeInterval overlap,
        Instant knownAsOf
    ) {
        return List.of();
    }

    @Override
    public synchronized void linkSupersede(
        String workspaceId,
        String supersedeOpId,
        String previousAssertionId,
        String nextAssertionId,
        Instant at,
        String reason
    ) {
        RelationAssertion previous = find(workspaceId, previousAssertionId).orElse(null);
        if (previous == null) {
            return;
        }
        append(previous.toBuilder()
            .status(AssertionStatus.SUPERSEDED)
            .supersededAt(at)
            .build());
    }

    @Override
    public synchronized void markRetracted(String workspaceId, String assertionId, Instant at, String reason) {
        RelationAssertion assertion = find(workspaceId, assertionId).orElse(null);
        if (assertion == null) {
            return;
        }
        append(assertion.toBuilder()
            .status(AssertionStatus.RETRACTED)
            .retractedAt(at)
            .build());
    }

    private List<RelationAssertion> matching(
        String workspaceId,
        AssertionQuery query,
        java.util.function.Predicate<RelationAssertion> filter
    ) {
        List<RelationAssertion> result = new ArrayList<>();
        for (RelationAssertion assertion : byWorkspace.getOrDefault(workspaceId, new LinkedHashMap<>()).values()) {
            if (query.relationType() != null && !query.relationType().equals(assertion.relationType())) {
                continue;
            }
            if (!query.includeUnknownTime() && assertion.timeUnknown()) {
                continue;
            }
            if (!visible(assertion, query)) {
                continue;
            }
            if (!filter.test(assertion)) {
                continue;
            }
            result.add(assertion);
        }
        return result;
    }

    private static boolean visible(RelationAssertion assertion, AssertionQuery query) {
        if (query.knownAsOf() != null) {
            if (assertion.recordedAt().isAfter(query.knownAsOf())) {
                return false;
            }
            if (query.includeSuperseded()) {
                return true;
            }
            return transactionVisibleAt(assertion, query.knownAsOf());
        }
        return query.includeSuperseded() || assertion.status() == AssertionStatus.ACTIVE;
    }

    private static boolean transactionVisibleAt(RelationAssertion assertion, Instant knownAsOf) {
        if (assertion.supersededAt() != null && !assertion.supersededAt().isAfter(knownAsOf)) {
            return false;
        }
        return assertion.retractedAt() == null || assertion.retractedAt().isAfter(knownAsOf);
    }

    private AssertionPage page(List<RelationAssertion> items, AssertionCursor cursor, int limit) {
        items.sort(Comparator.comparing(RelationAssertion::assertionId));
        String after = cursor == null ? null : cursor.value();
        List<RelationAssertion> remaining = new ArrayList<>();
        for (RelationAssertion assertion : items) {
            if (after == null || assertion.assertionId().compareTo(after) > 0) {
                remaining.add(assertion);
            }
        }
        int pageSize = limit <= 0 ? remaining.size() : Math.min(limit, remaining.size());
        List<RelationAssertion> pageItems = List.copyOf(remaining.subList(0, pageSize));
        boolean hasMore = remaining.size() > pageSize;
        String nextCursor = hasMore && !pageItems.isEmpty()
            ? pageItems.get(pageItems.size() - 1).assertionId()
            : null;
        return new AssertionPage(pageItems, nextCursor, hasMore, items.size());
    }

    private static boolean incident(
        RelationAssertion assertion,
        String entityId,
        Direction direction,
        String relationType
    ) {
        if (relationType != null && !relationType.equals(assertion.relationType())) {
            return false;
        }
        String src = assertion.subject().entityId();
        String tgt = assertion.object().entityId();
        if (assertion.directionality().isSymmetric()
            && src.strip().toLowerCase(Locale.ROOT)
                .compareTo(tgt.strip().toLowerCase(Locale.ROOT)) > 0) {
            String swap = src;
            src = tgt;
            tgt = swap;
        }
        Direction effective = direction == null ? Direction.BOTH : direction;
        return switch (effective) {
            case OUT -> src.equals(entityId);
            case IN -> tgt.equals(entityId);
            case BOTH -> src.equals(entityId) || tgt.equals(entityId);
        };
    }

    private static String edgeIdOf(RelationAssertion assertion) {
        try {
            return FactIdentity.edgeId(
                assertion.workspaceId(),
                assertion.relationType(),
                assertion.directionality(),
                assertion.subject().entityId(),
                assertion.object().entityId()
            );
        } catch (RuntimeException exception) {
            return null;
        }
    }
}
