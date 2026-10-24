package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Document validity storage. Windows are derived from the append-only event stream.
 */
public interface DocumentValidityStore {

    DocumentValidity upsert(DocumentValidity validity);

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
