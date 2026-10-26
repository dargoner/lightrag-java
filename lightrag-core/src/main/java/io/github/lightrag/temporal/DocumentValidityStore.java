package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Document validity storage. Windows are derived from the append-only event stream.
 */
public interface DocumentValidityStore {

    DocumentValidity upsert(DocumentValidity validity);

    /**
     * Inserts the validity only when no row exists. Implementations must make the check-and-insert
     * atomic so a concurrent manual write is never overwritten.
     *
     * @return {@code true} when the row was inserted, {@code false} when a row already existed
     */
    default boolean insertIfAbsent(DocumentValidity validity) {
        throw new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
            "insertIfAbsent is not supported by " + getClass().getSimpleName()
        );
    }

    Optional<DocumentValidity> find(String workspaceId, String documentId);

    /**
     * Materialized view reconstructed from events visible at {@code knownAsOf}. Implementations that
     * cannot time-travel fall back to the current view.
     */
    default Optional<DocumentValidity> findAsOf(String workspaceId, String documentId, Instant knownAsOf) {
        return find(workspaceId, documentId);
    }

    DocumentPage findByWorkspace(String workspaceId, DocumentStatusFilter filter, Instant knownAsOf, String cursor, int limit);

    DocumentPage findInForceAt(
        String workspaceId,
        java.util.Set<DocumentType> types,
        Instant asOf,
        Instant knownAsOf,
        DocumentScope scope,
        String cursor,
        int limit
    );

    DocumentPage findOverlapping(
        String workspaceId,
        java.util.Set<DocumentType> types,
        TimeInterval overlap,
        Instant knownAsOf,
        DocumentScope scope,
        String cursor,
        int limit
    );

    DocumentPage findLatestInForce(
        String workspaceId,
        java.util.Set<DocumentType> types,
        Instant asOf,
        Instant knownAsOf,
        DocumentScope scope,
        int limit
    );

    List<DocumentProvisionValidity> provisions(String workspaceId, String documentId);

    /**
     * Provision windows reconstructed from events visible at {@code knownAsOf}. Implementations
     * that cannot time-travel fall back to the current view.
     */
    default List<DocumentProvisionValidity> provisionsAsOf(
        String workspaceId,
        String documentId,
        Instant knownAsOf
    ) {
        return provisions(workspaceId, documentId);
    }

    DocumentLifecycleEvent appendEvent(DocumentLifecycleEvent event);

    /**
     * Returns the events visible at {@code knownAsOf} whose {@code sequence} is strictly greater
     * than {@code cursorSequence}, in ascending sequence order, up to {@code limit} items. The
     * first event of a document has sequence 0, so pass {@code -1} to start from the beginning.
     * A page shorter than {@code limit} means the stream is exhausted; a full page means the
     * caller must continue from the last returned sequence.
     */
    List<DocumentLifecycleEvent> events(String workspaceId, String documentId, Instant knownAsOf, long cursorSequence, int limit);

    /**
     * Returns every materialized document validity in the workspace. History lives in
     * {@link #exportEvents(String)}; this list is the current view plus documents that only have
     * metadata.
     */
    default List<DocumentValidity> exportAll(String workspaceId) {
        List<DocumentValidity> result = new java.util.ArrayList<>();
        String cursor = null;
        while (true) {
            DocumentPage page = findByWorkspace(workspaceId, DocumentStatusFilter.ANY, null, cursor, 500);
            result.addAll(page.items());
            if (!page.hasMore() || page.nextCursor() == null) {
                break;
            }
            cursor = page.nextCursor();
        }
        result.sort((left, right) -> left.documentId().compareTo(right.documentId()));
        return List.copyOf(result);
    }

    /**
     * Removes the document's validity together with its lifecycle events and provision rows. This
     * is a business-document deletion primitive: index rebuilds and re-ingestion keep temporal
     * state and must not call it.
     *
     * @return {@code true} when at least one row was removed
     */
    default boolean deleteAll(String workspaceId, String documentId) {
        throw new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
            "deleteAll is not supported by " + getClass().getSimpleName()
        );
    }

    /** Returns the full lifecycle event stream of the workspace, ordered per document. */
    default List<DocumentLifecycleEvent> exportEvents(String workspaceId) {
        List<DocumentLifecycleEvent> result = new java.util.ArrayList<>();
        for (DocumentValidity validity : exportAll(workspaceId)) {
            long cursor = -1L;
            while (true) {
                List<DocumentLifecycleEvent> page = events(workspaceId, validity.documentId(), null, cursor, 500);
                result.addAll(page);
                if (page.size() < 500) {
                    break;
                }
                cursor = page.get(page.size() - 1).sequence();
            }
        }
        result.sort(java.util.Comparator
            .comparing(DocumentLifecycleEvent::documentId)
            .thenComparingLong(DocumentLifecycleEvent::sequence));
        return List.copyOf(result);
    }

    /** Returns the current provision windows of every document in the workspace. */
    default List<DocumentProvisionValidity> exportProvisions(String workspaceId) {
        List<DocumentProvisionValidity> result = new java.util.ArrayList<>();
        for (DocumentValidity validity : exportAll(workspaceId)) {
            result.addAll(provisions(workspaceId, validity.documentId()));
        }
        result.sort(java.util.Comparator
            .comparing(DocumentProvisionValidity::documentId)
            .thenComparing(DocumentProvisionValidity::provisionId));
        return List.copyOf(result);
    }

    /**
     * Replaces the workspace validity state with a captured snapshot. Events are authoritative:
     * implementations must import them with their original sequence and then recompute windows
     * instead of trusting the exported provisioning rows.
     */
    default void replaceAll(
        String workspaceId,
        List<DocumentValidity> validities,
        List<DocumentLifecycleEvent> events,
        List<DocumentProvisionValidity> provisions
    ) {
        throw new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
            "replaceAll is not supported by " + getClass().getSimpleName()
        );
    }

    record DocumentPage(
        List<DocumentValidity> items,
        String nextCursor,
        boolean hasMore,
        int totalIfKnown,
        boolean complete
    ) {
        public DocumentPage {
            items = items == null ? List.of() : List.copyOf(items);
        }

        public static DocumentPage empty() {
            return new DocumentPage(List.of(), null, false, 0, true);
        }
    }
}
