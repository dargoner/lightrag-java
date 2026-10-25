package io.github.lightrag.storage;

import io.github.lightrag.storage.memory.InMemoryVectorStore;
import io.github.lightrag.storage.memory.InMemoryVersionedVectorStore;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalValidationException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VersionedVectorStoreTest {

    private static final String WORKSPACE = "ws-1";
    private static final String NAMESPACE = "relations";

    private final InMemoryVectorStore vectors = new InMemoryVectorStore();
    private final InMemoryVersionedVectorStore store = new InMemoryVersionedVectorStore(vectors);

    @Test
    void writesLiveRecordsAndReportsAcceptedCount() {
        int accepted = store.saveIfNewer(
            WORKSPACE,
            NAMESPACE,
            List.of(live("edge-1", "fact-1", 1.0f)),
            new VectorVersionKey(10, 1)
        );

        assertThat(accepted).isEqualTo(1);
        assertThat(vectors.list(NAMESPACE)).extracting(VectorStore.VectorRecord::id).containsExactly("edge-1");
        assertThat(store.storedVersion(WORKSPACE, NAMESPACE, "edge-1"))
            .contains(new VectorVersionKey(10, 1));
    }

    @Test
    void rejectsStrictlyOlderAndEqualVersions() {
        store.saveIfNewer(WORKSPACE, NAMESPACE, List.of(live("edge-1", "fact-1", 1.0f)), new VectorVersionKey(10, 2));

        int older = store.saveIfNewer(
            WORKSPACE, NAMESPACE, List.of(live("edge-1", "fact-old", 9.0f)), new VectorVersionKey(10, 1)
        );
        int equal = store.saveIfNewer(
            WORKSPACE, NAMESPACE, List.of(live("edge-1", "fact-equal", 8.0f)), new VectorVersionKey(10, 2)
        );

        assertThat(older).isZero();
        assertThat(equal).isZero();
        assertThat(store.storedVersion(WORKSPACE, NAMESPACE, "edge-1"))
            .contains(new VectorVersionKey(10, 2));
    }

    @Test
    void acceptsNewerWatermarkEvenWhenProjectionVersionRestarts() {
        store.saveIfNewer(WORKSPACE, NAMESPACE, List.of(live("edge-1", "fact-1", 1.0f)), new VectorVersionKey(10, 9));

        int accepted = store.saveIfNewer(
            WORKSPACE, NAMESPACE, List.of(live("edge-1", "fact-2", 2.0f)), new VectorVersionKey(11, 1)
        );

        assertThat(accepted).isEqualTo(1);
        assertThat(store.storedVersion(WORKSPACE, NAMESPACE, "edge-1"))
            .contains(new VectorVersionKey(11, 1));
    }

    @Test
    void tombstoneDeletesVectorButKeepsFenceAgainstLateUpserts() {
        store.saveIfNewer(WORKSPACE, NAMESPACE, List.of(live("edge-1", "fact-1", 1.0f)), new VectorVersionKey(10, 2));

        int deleted = store.saveIfNewer(
            WORKSPACE, NAMESPACE, List.of(tombstone("edge-1")), new VectorVersionKey(10, 3)
        );
        assertThat(deleted).isEqualTo(1);
        assertThat(vectors.list(NAMESPACE)).isEmpty();
        assertThat(store.storedVersion(WORKSPACE, NAMESPACE, "edge-1"))
            .contains(new VectorVersionKey(10, 3));

        int resurrected = store.saveIfNewer(
            WORKSPACE, NAMESPACE, List.of(live("edge-1", "fact-2", 2.0f)), new VectorVersionKey(10, 2)
        );
        assertThat(resurrected).isZero();
        assertThat(vectors.list(NAMESPACE)).isEmpty();
    }

    @Test
    void versionKeysAreScopedByWorkspaceAndNamespace() {
        store.saveIfNewer(WORKSPACE, NAMESPACE, List.of(live("edge-1", "fact-1", 1.0f)), new VectorVersionKey(10, 2));

        assertThat(store.storedVersion("ws-2", NAMESPACE, "edge-1")).isEmpty();
        assertThat(store.storedVersion(WORKSPACE, "chunks", "edge-1")).isEmpty();
        assertThat(store.saveIfNewer(
            "ws-2", NAMESPACE, List.of(live("edge-1", "fact-2", 2.0f)), new VectorVersionKey(1, 1)
        )).isEqualTo(1);
    }

    @Test
    void enrichedRecordsKeepStructuredMetadataWithoutDocumentStatus() {
        var target = new CapturingHybridStore();
        var enrichedStore = new InMemoryVersionedVectorStore(target);

        enrichedStore.saveIfNewer(
            WORKSPACE,
            NAMESPACE,
            List.of(new VectorProjectionRecord(
                "edge-1",
                "edge-1",
                "fact-1",
                Map.of(
                    "workspaceId", WORKSPACE,
                    "documentIds", List.of("doc-1", "doc-2"),
                    "sourceWatermark", 10L,
                    "tombstone", false
                ),
                new float[] {0.1f, 0.2f},
                false
            )),
            new VectorVersionKey(10, 1)
        );

        assertThat(target.saved).hasSize(1);
        assertThat(target.saved.get(0).metadata())
            .containsEntry("workspaceId", WORKSPACE)
            .containsEntry("documentIds", "[\"doc-1\",\"doc-2\"]")
            .containsEntry("sourceWatermark", "10")
            .containsEntry("tombstone", "false")
            .doesNotContainKey("documentStatus");
    }

    @Test
    void providersWithoutFencingFailLoudly() {
        StorageProvider provider = new UnsupportedProvider();

        assertThatThrownBy(provider::versionedVectorStore)
            .isInstanceOfSatisfying(TemporalValidationException.class, failure ->
                assertThat(failure.code()).isEqualTo(TemporalDiagnostics.VECTOR_FENCING_UNSUPPORTED));
    }

    private static VectorProjectionRecord live(String edgeId, String assertionId, float embedding) {
        return new VectorProjectionRecord(
            edgeId,
            edgeId,
            assertionId,
            Map.of("workspaceId", WORKSPACE, "edgeId", edgeId),
            new float[] {embedding, embedding},
            false
        );
    }

    private static VectorProjectionRecord tombstone(String edgeId) {
        return new VectorProjectionRecord(
            edgeId,
            edgeId,
            null,
            Map.of("workspaceId", WORKSPACE, "tombstone", true),
            new float[0],
            true
        );
    }

    private static final class CapturingHybridStore implements HybridVectorStore {
        private final List<EnrichedVectorRecord> saved = new java.util.ArrayList<>();

        @Override
        public void saveAll(String namespace, List<VectorRecord> vectors) {
            throw new AssertionError("versioned writes must go through saveAllEnriched");
        }

        @Override
        public void saveAllEnriched(String namespace, List<EnrichedVectorRecord> records) {
            saved.addAll(records);
        }

        @Override
        public List<VectorMatch> search(String namespace, SearchRequest request) {
            return List.of();
        }

        @Override
        public List<VectorMatch> search(String namespace, List<Double> queryVector, int topK) {
            return List.of();
        }

        @Override
        public List<VectorRecord> list(String namespace) {
            return List.of();
        }

        @Override
        public void deleteIds(String namespace, List<String> ids) {
        }
    }

    private static final class UnsupportedProvider implements StorageProvider {
        @Override
        public DocumentStore documentStore() {
            throw new UnsupportedOperationException();
        }

        @Override
        public ChunkStore chunkStore() {
            throw new UnsupportedOperationException();
        }

        @Override
        public GraphStore graphStore() {
            throw new UnsupportedOperationException();
        }

        @Override
        public VectorStore vectorStore() {
            throw new UnsupportedOperationException();
        }

        @Override
        public DocumentStatusStore documentStatusStore() {
            throw new UnsupportedOperationException();
        }

        @Override
        public TaskStore taskStore() {
            throw new UnsupportedOperationException();
        }

        @Override
        public TaskStageStore taskStageStore() {
            throw new UnsupportedOperationException();
        }

        @Override
        public SnapshotStore snapshotStore() {
            throw new UnsupportedOperationException();
        }
    }
}
