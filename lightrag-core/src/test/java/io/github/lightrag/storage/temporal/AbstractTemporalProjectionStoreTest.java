package io.github.lightrag.storage.temporal;

import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.EdgeStatus;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.ProjectionCapability;
import io.github.lightrag.temporal.ProjectionIncident;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.RelationProjectionStore;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Shared-layer contract tests. The fake port records the fencing key exactly as the native
 * backends do, so the tests pin the read-filtering and tombstone rules that every graph/table
 * projection store inherits.
 */
class AbstractTemporalProjectionStoreTest {

    private static final String WORKSPACE = "ws-abstract";
    private static final String OTHER_WORKSPACE = "ws-abstract-other";
    private static final Instant T0 = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant T1 = Instant.parse("2024-02-01T00:00:00Z");
    private static final Instant T2 = Instant.parse("2024-03-01T00:00:00Z");

    private final FakePort port = new FakePort();
    private final TestStore store = new TestStore(port);

    @Test
    void conditionalWriteRejectsOlderWatermarkOrVersion() {
        RelationEdgeProjection current = projection("works_for", "person:alice", "org:acme", 10L, 5L, T1);
        assertThat(store.saveIfNewer(current).accepted()).isTrue();

        RelationProjectionStore.ProjectionWriteResult olderVersion =
            store.saveIfNewer(projection("works_for", "person:alice", "org:acme", 10L, 4L, T2));
        assertThat(olderVersion.accepted()).isFalse();
        assertThat(olderVersion.currentProjectionVersion()).isEqualTo(5L);

        RelationProjectionStore.ProjectionWriteResult olderWatermark =
            store.saveIfNewer(projection("works_for", "person:alice", "org:acme", 9L, 99L, T2));
        assertThat(olderWatermark.accepted()).isFalse();
        assertThat(olderWatermark.currentProjectionVersion()).isEqualTo(5L);

        assertThat(store.saveIfNewer(projection("works_for", "person:alice", "org:acme", 10L, 6L, T2))
            .accepted()).isTrue();
        assertThat(store.find(WORKSPACE, current.edgeId()))
            .get()
            .extracting(RelationEdgeProjection::projectionVersion)
            .isEqualTo(6L);
    }

    @Test
    void tombstoneIsInvisibleToReadsButRetainsTheFencingKey() {
        RelationEdgeProjection initial =
            projection("works_for", "person:alice", "org:acme", 10L, 5L, T0);
        store.save(initial);
        store.delete(WORKSPACE, initial.edgeId(), 10L, 6L, T1);

        assertThat(store.find(WORKSPACE, initial.edgeId())).isEmpty();
        assertThat(store.findAll(WORKSPACE)).isEmpty();
        assertThat(store.versions(WORKSPACE)).containsEntry(initial.edgeId(), 6L);
        assertThat(port.load(WORKSPACE, initial.edgeId()).orElseThrow().tombstone()).isTrue();
    }

    @Test
    void tombstoneBlocksLateUpsertsButAcceptsANewerRevision() {
        RelationEdgeProjection initial =
            projection("works_for", "person:alice", "org:acme", 10L, 5L, T0);
        store.save(initial);
        store.delete(WORKSPACE, initial.edgeId(), 10L, 6L, T1);

        RelationProjectionStore.ProjectionWriteResult late =
            store.saveIfNewer(projection("works_for", "person:alice", "org:acme", 10L, 5L, T2));
        assertThat(late.accepted()).isFalse();
        assertThat(late.currentProjectionVersion()).isEqualTo(6L);
        assertThat(store.find(WORKSPACE, initial.edgeId())).isEmpty();

        assertThat(store.saveIfNewer(
            projection("works_for", "person:alice", "org:acme", 12L, 1L, T2)).accepted()).isTrue();
        assertThat(store.find(WORKSPACE, initial.edgeId())).isPresent();
    }

    @Test
    void deleteIsIdempotentAndOlderDeletesAreIgnored() {
        RelationEdgeProjection initial =
            projection("works_for", "person:alice", "org:acme", 10L, 5L, T0);
        store.save(initial);

        store.delete(WORKSPACE, initial.edgeId(), 10L, 6L, T1);
        assertThatCode(() -> {
            store.delete(WORKSPACE, initial.edgeId(), 10L, 6L, T2);
            store.delete(WORKSPACE, initial.edgeId(), 9L, 99L, T2);
        }).doesNotThrowAnyException();

        assertThat(store.find(WORKSPACE, initial.edgeId())).isEmpty();
        assertThat(store.versions(WORKSPACE)).containsEntry(initial.edgeId(), 6L);
        assertThat(port.load(WORKSPACE, initial.edgeId()).orElseThrow().tombstone()).isTrue();
    }

    @Test
    void findAllFiltersTombstonesAndSortsByEdgeId() {
        RelationEdgeProjection worksFor =
            projection("works_for", "person:alice", "org:acme", 10L, 1L, T0);
        RelationEdgeProjection employedBy =
            projection("employed_by", "person:alice", "org:acme", 10L, 1L, T0);
        store.save(worksFor);
        store.save(employedBy);
        store.delete(WORKSPACE, employedBy.edgeId(), 10L, 2L, T1);

        assertThat(store.findAll(WORKSPACE))
            .extracting(RelationEdgeProjection::edgeId)
            .containsExactly(worksFor.edgeId());
    }

    @Test
    void workspacesAreIsolated() {
        RelationEdgeProjection initial =
            projection("works_for", "person:alice", "org:acme", 10L, 5L, T0);
        store.save(initial);

        assertThat(store.find(OTHER_WORKSPACE, initial.edgeId())).isEmpty();
        assertThat(store.findAll(OTHER_WORKSPACE)).isEmpty();
        assertThat(store.versions(OTHER_WORKSPACE)).isEmpty();

        store.delete(OTHER_WORKSPACE, initial.edgeId(), 99L, 99L, T2);

        assertThat(store.find(WORKSPACE, initial.edgeId())).isPresent();
        assertThat(store.versions(WORKSPACE)).containsEntry(initial.edgeId(), 5L);
    }

    @Test
    void capabilityIsExposedWithoutBackendAccess() {
        assertThat(store.capability()).isEqualTo(TestStore.CAPABILITY);
        assertThat(store.capability().level())
            .isEqualTo(io.github.lightrag.temporal.ProjectionCapabilityLevel.A);
    }

    @Test
    void incidentSurvivesCleanWritesTombstonesAndRebuilds() {
        RelationEdgeProjection initial = projection("works_for", "person:alice", "org:acme", 10L, 5L, T0);
        store.save(initial);
        assertThat(store.recordProjectionIncident(
            WORKSPACE,
            initial.edgeId(),
            ProjectionIncident.Reason.LEASE_LOST,
            10L,
            6L,
            T1
        )).isTrue();
        assertThat(store.hasProjectionIncident(WORKSPACE, initial.edgeId())).isTrue();
        // The payload stays readable only through the store; the incident, not the row, is the guard.
        assertThat(store.find(WORKSPACE, initial.edgeId())).isPresent();

        assertThat(store.saveIfNewer(
            projection("works_for", "person:alice", "org:acme", 10L, 7L, T2)).accepted()).isTrue();
        assertThat(store.hasProjectionIncident(WORKSPACE, initial.edgeId())).isTrue();

        store.delete(WORKSPACE, initial.edgeId(), 10L, 8L, T2);
        assertThat(store.find(WORKSPACE, initial.edgeId())).isEmpty();
        assertThat(store.findAllIncludingTombstones(WORKSPACE)).hasSize(1);
        assertThat(store.hasProjectionIncident(WORKSPACE, initial.edgeId())).isTrue();

        // An unconditional rebuild may replace the payload; only the explicit clear may reopen reads.
        store.save(projection("works_for", "person:alice", "org:acme", 11L, 1L, T2));
        assertThat(store.find(WORKSPACE, initial.edgeId())).isPresent();
        assertThat(store.projectionIncidents(WORKSPACE)).singleElement()
            .extracting(ProjectionIncident::reason)
            .isEqualTo(ProjectionIncident.Reason.LEASE_LOST);

        ProjectionIncident stored = store.projectionIncidents(WORKSPACE).get(0);
        ProjectionIncident stale = new ProjectionIncident(
            WORKSPACE,
            initial.edgeId(),
            stored.reason(),
            stored.sourceWatermark() + 1L,
            stored.projectionVersion(),
            stored.recordedAt()
        );
        assertThat(store.clearProjectionIncident(WORKSPACE, initial.edgeId(), stale)).isFalse();
        assertThat(store.hasProjectionIncident(WORKSPACE, initial.edgeId())).isTrue();

        assertThat(store.clearProjectionIncident(WORKSPACE, initial.edgeId(), stored)).isTrue();
        assertThat(store.hasProjectionIncident(WORKSPACE, initial.edgeId())).isFalse();
        assertThat(store.hasProjectionIncidents(WORKSPACE)).isFalse();
        assertThat(store.projectionIncidents(WORKSPACE)).isEmpty();
    }

    @Test
    void incidentReasonCannotBeRelaxedByALaterObservation() {
        String edgeId = projection("works_for", "person:alice", "org:acme", 10L, 5L, T0).edgeId();
        store.recordProjectionIncident(
            WORKSPACE, edgeId, ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL, 10L, 6L, T0);
        store.recordProjectionIncident(
            WORKSPACE, edgeId, ProjectionIncident.Reason.LEASE_LOST, 10L, 7L, T1);
        assertThat(store.projectionIncidents(WORKSPACE)).singleElement()
            .extracting(ProjectionIncident::reason)
            .isEqualTo(ProjectionIncident.Reason.LEASE_LOST);

        store.recordProjectionIncident(
            WORKSPACE, edgeId, ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL, 11L, 8L, T2);
        assertThat(store.projectionIncidents(WORKSPACE)).singleElement()
            .extracting(ProjectionIncident::reason)
            .isEqualTo(ProjectionIncident.Reason.LEASE_LOST);
        assertThat(store.projectionIncidents(OTHER_WORKSPACE)).isEmpty();
    }

    private static RelationEdgeProjection projection(
        String relationType,
        String srcId,
        String tgtId,
        long sourceWatermark,
        long projectionVersion,
        Instant updatedAt
    ) {
        return new RelationEdgeProjection(
            FactIdentity.edgeId(WORKSPACE, relationType, Directionality.DIRECTED, srcId, tgtId),
            WORKSPACE,
            relationType,
            Directionality.DIRECTED,
            srcId,
            tgtId,
            List.of(new TimeInterval(T0, null, TimePrecision.DAY)),
            T0,
            null,
            TimeKind.STATE,
            Set.of(TimeKind.STATE),
            TimePrecision.DAY,
            false,
            EdgeStatus.ACTIVE,
            List.of("assert-1"),
            "ontology-v1",
            "contract-abc",
            0.9d,
            Map.of("role", "engineer"),
            List.of(),
            "edge",
            "keyword",
            1.0d,
            List.of("chunk-1"),
            List.of("docs/source.md"),
            projectionVersion,
            updatedAt,
            sourceWatermark,
            false,
            false,
            false,
            List.of()
        );
    }

    private static String mapKey(String workspaceId, String edgeId) {
        return workspaceId + '\u0000' + edgeId;
    }

    private static final class TestStore extends AbstractTemporalProjectionStore {

        private static final ProjectionCapability CAPABILITY = ProjectionCapability.levelA(
            "fake-port",
            "test double"
        );

        private final TemporalProjectionGraphPort port;

        private TestStore(TemporalProjectionGraphPort port) {
            super(CAPABILITY);
            this.port = port;
        }

        @Override
        protected TemporalProjectionGraphPort port() {
            return port;
        }
    }

    private static final class FakePort implements TemporalProjectionGraphPort {

        private final Map<String, StoredProjection> entries = new LinkedHashMap<>();
        private final Map<String, ProjectionIncident> incidents = new LinkedHashMap<>();
        private final Map<String, Long> revisions = new LinkedHashMap<>();

        @Override
        public Optional<StoredProjection> load(String workspaceId, String edgeId) {
            return Optional.ofNullable(entries.get(mapKey(workspaceId, edgeId)));
        }

        @Override
        public List<StoredProjection> loadAll(String workspaceId) {
            List<StoredProjection> result = new ArrayList<>();
            for (StoredProjection stored : entries.values()) {
                if (stored.workspaceId().equals(workspaceId)) {
                    result.add(stored);
                }
            }
            result.sort(Comparator.comparing(StoredProjection::edgeId));
            return List.copyOf(result);
        }

        @Override
        public void write(RelationEdgeProjection projection) {
            entries.put(mapKey(projection.workspaceId(), projection.edgeId()), StoredProjection.live(projection));
        }

        @Override
        public RelationProjectionStore.ProjectionWriteResult writeIfNewer(RelationEdgeProjection projection) {
            Optional<StoredProjection> current = load(projection.workspaceId(), projection.edgeId());
            ProjectionVersionKey incoming = new ProjectionVersionKey(
                projection.sourceWatermark(),
                projection.projectionVersion()
            );
            if (current.isPresent() && !incoming.isNewerThan(current.get().key())) {
                return new RelationProjectionStore.ProjectionWriteResult(
                    false,
                    current.get().key().projectionVersion()
                );
            }
            write(projection);
            return new RelationProjectionStore.ProjectionWriteResult(true, projection.projectionVersion());
        }

        @Override
        public boolean tombstoneIfNewer(
            String workspaceId,
            String edgeId,
            ProjectionVersionKey key,
            Instant at
        ) {
            Optional<StoredProjection> current = load(workspaceId, edgeId);
            if (current.isPresent() && !key.isNewerThan(current.get().key())) {
                return false;
            }
            entries.put(mapKey(workspaceId, edgeId), StoredProjection.tombstone(workspaceId, edgeId, key, at));
            return true;
        }

        @Override
        public void writeIncident(ProjectionIncident incident) {
            revisions.merge(incident.workspaceId(), 1L, Long::sum);
            incidents.merge(
                mapKey(incident.workspaceId(), incident.edgeId()),
                incident,
                ProjectionIncident::stricter
            );
        }

        @Override
        public List<ProjectionIncident> loadIncidents(String workspaceId) {
            List<ProjectionIncident> result = new ArrayList<>();
            for (ProjectionIncident incident : incidents.values()) {
                if (incident.workspaceId().equals(workspaceId)) {
                    result.add(incident);
                }
            }
            return List.copyOf(result);
        }

        @Override
        public boolean hasIncident(String workspaceId) {
            return !loadIncidents(workspaceId).isEmpty();
        }

        @Override
        public boolean hasIncident(String workspaceId, String edgeId) {
            return incidents.containsKey(mapKey(workspaceId, edgeId));
        }

        @Override
        public boolean clearIncident(String workspaceId, String edgeId, ProjectionIncident expected) {
            String key = mapKey(workspaceId, edgeId);
            if (!ProjectionIncident.matches(incidents.get(key), expected)) {
                return false;
            }
            incidents.remove(key);
            revisions.merge(workspaceId, 1L, Long::sum);
            return true;
        }

        @Override
        public long quarantineRevision(String workspaceId) {
            return revisions.getOrDefault(workspaceId, 0L);
        }
    }
}
