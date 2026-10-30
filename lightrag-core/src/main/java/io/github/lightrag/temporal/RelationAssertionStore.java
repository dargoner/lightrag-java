package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
     * Deletes at most {@code limit} <em>source-replacement</em> retraction audits that are older
     * than {@code cutoff} and whose replacement operation is no longer present in the ledger.
     *
     * <p>Audits of manual retractions carry no operation id and are governance history: they are
     * retained regardless of age. An audit whose ledger row still exists is also retained so the
     * replacement and its retraction evidence remain traceable together.</p>
     *
     * @return number of audit rows deleted; stores without an audit table return {@code 0}
     */
    default long deleteSourceReplacementAuditsBefore(
        String workspaceId,
        Instant cutoff,
        int limit
    ) {
        return 0L;
    }

    /**
     * Deletes at most {@code limit} expired source-replacement audits across every workspace.
     *
     * <p>Same retention rule as {@link #deleteSourceReplacementAuditsBefore(String, Instant, int)},
     * applied to the whole table: audits of a workspace whose knowledge base no longer exists must
     * expire too, even though that workspace is no longer enumerable by the caller.</p>
     *
     * @return number of audit rows deleted; stores without an audit table return {@code 0}
     */
    default long purgeSourceReplacementAuditsBefore(Instant cutoff, int limit) {
        return 0L;
    }

    /**
     * Retracts {@code assertionId} and persists {@code audit} as the durable retraction record.
     *
     * <p>Implementations that own a retraction audit table must perform both writes in one
     * transaction: a state change without its audit row, or an audit row for a rejected state
     * change, is a defect. The default keeps reference stores working by delegating the state
     * change and recording the audit separately.</p>
     */
    default void markRetracted(String workspaceId, String assertionId, Instant at, RetractionAudit audit) {
        var effective = Objects.requireNonNull(audit, "audit");
        markRetracted(workspaceId, assertionId, at, effective.reason());
        recordRetraction(new AssertionRetraction(workspaceId, assertionId, at, effective));
    }

    /**
     * Persists {@code retraction} without changing assertion state. Stores without an audit table
     * accept the call and keep the reason only in {@code markRetracted} arguments.
     */
    default void recordRetraction(AssertionRetraction retraction) {
        Objects.requireNonNull(retraction, "retraction");
    }

    /**
     * Returns the persisted retraction audit of {@code assertionId}, when the store retains one.
     */
    default Optional<AssertionRetraction> findRetraction(String workspaceId, String assertionId) {
        return Optional.empty();
    }

    /**
     * Returns every assertion, <em>in any status</em>, whose direct source chunk or evidence chunk
     * belongs to {@code chunkIds}. This is the candidate set for converging a replaced source, and
     * the edge set that must be re-projected; it never widens to the document or the workspace.
     *
     * <p>The default scans {@link #exportAll} because a reference store holds no chunk index.
     * Production stores override it with a chunk-scoped query.</p>
     */
    default List<RelationAssertion> findBySourceChunks(String workspaceId, java.util.Collection<String> chunkIds) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        if (chunkIds == null || chunkIds.isEmpty()) {
            return List.of();
        }
        var wanted = new java.util.HashSet<String>();
        for (String chunkId : chunkIds) {
            if (chunkId != null && !chunkId.isBlank()) {
                wanted.add(chunkId.strip());
            }
        }
        if (wanted.isEmpty()) {
            return List.of();
        }
        List<RelationAssertion> matches = new ArrayList<>();
        for (RelationAssertion assertion : exportAll(workspaceId)) {
            if (isSourcedFrom(assertion, wanted)) {
                matches.add(assertion);
            }
        }
        return List.copyOf(matches);
    }

    private static boolean isSourcedFrom(RelationAssertion assertion, java.util.Set<String> chunkIds) {
        if (assertion.sourceChunkId() != null && chunkIds.contains(assertion.sourceChunkId())) {
            return true;
        }
        for (AssertionEvidence evidence : assertion.evidence()) {
            if (evidence.chunkId() != null && chunkIds.contains(evidence.chunkId())) {
                return true;
            }
        }
        return false;
    }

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
