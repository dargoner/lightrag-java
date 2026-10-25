package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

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

    /**
     * Returns every assertion in the workspace, including superseded and retracted history, in
     * ascending assertion-id order. The default pages through {@link #findAll} with
     * {@code includeSuperseded=true}; stores should override it when a single scan is cheaper.
     */
    default List<RelationAssertion> exportAll(String workspaceId) {
        AssertionQuery query = new AssertionQuery(null, true, null, Set.of(), null, null, true);
        List<RelationAssertion> result = new ArrayList<>();
        String cursor = null;
        while (true) {
            AssertionPage page = findAll(
                workspaceId,
                query,
                cursor == null ? AssertionCursor.start() : new AssertionCursor(cursor),
                500
            );
            result.addAll(page.items());
            if (!page.hasMore() || page.nextCursor() == null) {
                break;
            }
            cursor = page.nextCursor();
        }
        result.sort((left, right) -> left.assertionId().compareTo(right.assertionId()));
        return List.copyOf(result);
    }

    /**
     * Atomically replaces the workspace assertion history with the given records, preserving ids,
     * versions, timestamps and statuses. Snapshot restores must not re-derive versions through
     * {@link #append} because that would rewrite the exported history.
     */
    default void replaceAll(String workspaceId, List<RelationAssertion> assertions) {
        throw new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
            "replaceAll is not supported by " + getClass().getSimpleName()
        );
    }
}
