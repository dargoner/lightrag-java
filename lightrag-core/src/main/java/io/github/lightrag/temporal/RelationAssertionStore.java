package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Append-only assertion storage. Implementations must scope every operation by workspace.
 */
public interface RelationAssertionStore {

    RelationAssertion append(RelationAssertion assertion);

    Optional<RelationAssertion> find(String workspaceId, String assertionId);

    AssertionPage findByFact(String workspaceId, String factId, AssertionQuery query, AssertionCursor cursor, int limit);

    AssertionPage findByEdge(String workspaceId, String edgeId, AssertionQuery query, AssertionCursor cursor, int limit);

    AssertionPage findAdjacent(
        String workspaceId,
        String entityId,
        Direction direction,
        String relationType,
        AssertionQuery query,
        AssertionCursor cursor,
        int limit
    );

    AssertionPage findAll(String workspaceId, AssertionQuery query, AssertionCursor cursor, int limit);

    /**
     * Returns distinct active facts for a cardinality scope, grouped by {@code factGroupId}.
     */
    List<FactBinding> findActiveFacts(
        String workspaceId,
        String relationType,
        Map<String, String> keyRoles,
        TimeInterval overlap,
        Instant knownAsOf
    );

    void linkSupersede(
        String workspaceId,
        String supersedeOpId,
        String previousAssertionId,
        String nextAssertionId,
        Instant at,
        String reason
    );

    void markRetracted(String workspaceId, String assertionId, Instant at, String reason);
}
