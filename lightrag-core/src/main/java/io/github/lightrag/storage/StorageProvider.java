package io.github.lightrag.storage;

import io.github.lightrag.temporal.DocumentValidityStore;
import io.github.lightrag.temporal.RelationAssertionStore;
import io.github.lightrag.temporal.RelationProjectionOutbox;
import io.github.lightrag.temporal.RelationProjectionStore;
import io.github.lightrag.temporal.SourceReplacementStore;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalGraphView;
import io.github.lightrag.temporal.TemporalStateStore;
import io.github.lightrag.temporal.TemporalValidationException;

public interface StorageProvider {
    String DOCUMENT_GRAPH_SNAPSHOT_STORE_UNSUPPORTED_MESSAGE =
        "documentGraphSnapshotStore is not supported by this provider";
    String DOCUMENT_GRAPH_JOURNAL_STORE_UNSUPPORTED_MESSAGE =
        "documentGraphJournalStore is not supported by this provider";
    String TASK_DOCUMENT_STORE_UNSUPPORTED_MESSAGE =
        "taskDocumentStore is not supported by this provider";
    String LLM_CACHE_STORE_UNSUPPORTED_MESSAGE =
        "llmCacheStore is not supported by this provider";
    String EMBEDDING_SPACE_STORE_UNSUPPORTED_MESSAGE =
        "embeddingSpaceStore is not supported by this provider";

    DocumentStore documentStore();

    ChunkStore chunkStore();

    GraphStore graphStore();

    VectorStore vectorStore();

    DocumentStatusStore documentStatusStore();

    TaskStore taskStore();

    TaskStageStore taskStageStore();

    default TaskDocumentStore taskDocumentStore() {
        throw new UnsupportedOperationException(TASK_DOCUMENT_STORE_UNSUPPORTED_MESSAGE);
    }

    default LlmCacheStore llmCacheStore() {
        throw new UnsupportedOperationException(LLM_CACHE_STORE_UNSUPPORTED_MESSAGE);
    }

    SnapshotStore snapshotStore();

    default DocumentGraphSnapshotStore documentGraphSnapshotStore() {
        throw new UnsupportedOperationException(DOCUMENT_GRAPH_SNAPSHOT_STORE_UNSUPPORTED_MESSAGE);
    }

    default DocumentGraphJournalStore documentGraphJournalStore() {
        throw new UnsupportedOperationException(DOCUMENT_GRAPH_JOURNAL_STORE_UNSUPPORTED_MESSAGE);
    }

    default EmbeddingSpaceStore embeddingSpaceStore() {
        throw new UnsupportedOperationException(EMBEDDING_SPACE_STORE_UNSUPPORTED_MESSAGE);
    }

    /**
     * Temporal read surface for one workspace. Providers without assertion persistence must fail
     * loudly instead of letting callers fall back to untimed graph reads.
     */
    default TemporalGraphView temporalGraphView(String workspaceId) {
        throw new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
            "temporalGraphView is not supported by this provider"
        );
    }

    default RelationAssertionStore relationAssertionStore() {
        throw new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
            "relationAssertionStore is not supported by this provider"
        );
    }

    default DocumentValidityStore documentValidityStore() {
        throw new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
            "documentValidityStore is not supported by this provider"
        );
    }

    default RelationProjectionOutbox relationProjectionOutbox() {
        throw new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
            "relationProjectionOutbox is not supported by this provider"
        );
    }

    default RelationProjectionStore relationProjectionStore() {
        throw new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
            "relationProjectionStore is not supported by this provider"
        );
    }

    /**
     * Ledger of source replacements used to converge assertions of chunks removed by a
     * re-extraction. Providers without it cannot retract replaced sources and must fail loudly
     * instead of silently keeping stale facts active.
     */
    default SourceReplacementStore sourceReplacementStore() {
        throw new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
            "sourceReplacementStore is not supported by this provider"
        );
    }

    /**
     * Snapshot/export surface for the complete temporal state of one workspace. Providers that
     * persist assertions must implement this; providers without temporal storage fail loudly so a
     * temporal artifact is never imported with its history silently dropped.
     */
    default TemporalStateStore temporalStateStore() {
        throw new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
            "temporalStateStore is not supported by this provider"
        );
    }

    /**
     * Conditional vector writes for the temporal projection. Providers whose vector backend
     * cannot persist the {@code (sourceWatermark, projectionVersion)} fence atomically must fail
     * loudly here instead of falling back to an unconditional {@link VectorStore#saveAll}.
     */
    default VersionedVectorStore versionedVectorStore() {
        throw new TemporalValidationException(
            TemporalDiagnostics.VECTOR_FENCING_UNSUPPORTED,
            "versionedVectorStore is not supported by this provider; the vector channel must be bypassed or rebuilt"
        );
    }
}
