package io.github.lightrag.temporal;

import io.github.lightrag.temporal.assertion.InMemoryRelationAssertionStore;
import io.github.lightrag.temporal.document.InMemoryDocumentValidityStore;
import io.github.lightrag.temporal.projection.InMemoryRelationProjectionOutbox;
import io.github.lightrag.temporal.projection.InMemoryRelationProjectionStore;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StoreBackedTemporalStateStoreTest {

    private static final String WORKSPACE = "ws-snapshot";
    private static final Instant NOW = Instant.parse("2026-10-24T00:00:00Z");

    @Test
    void captureAndRestoreKeepIncidentsWithoutLiveProjections() {
        var projections = new InMemoryRelationProjectionStore();
        var state = stateStore(projections);
        projections.recordProjectionIncident(
            WORKSPACE, "edge-absent", ProjectionIncident.Reason.LEASE_LOST, 7L, 3L, NOW);

        var captured = state.capture(WORKSPACE);

        assertThat(captured.projectionIncidents()).singleElement().satisfies(incident -> {
            assertThat(incident.edgeId()).isEqualTo("edge-absent");
            assertThat(incident.reason()).isEqualTo(ProjectionIncident.Reason.LEASE_LOST);
            assertThat(incident.sourceWatermark()).isEqualTo(7L);
            assertThat(incident.projectionVersion()).isEqualTo(3L);
        });

        var restored = new InMemoryRelationProjectionStore();
        stateStore(restored).restore(WORKSPACE, captured);

        assertThat(restored.hasProjectionIncident(WORKSPACE, "edge-absent")).isTrue();
        assertThat(restored.projectionIncidents(WORKSPACE)).containsExactlyElementsOf(
            captured.projectionIncidents());
    }

    @Test
    void restoreDropsIncidentsTheSnapshotDoesNotContain() {
        var projections = new InMemoryRelationProjectionStore();
        projections.recordProjectionIncident(
            WORKSPACE, "edge-stale", ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL, 1L, 1L, NOW);

        stateStore(projections).restore(WORKSPACE, TemporalSnapshot.empty());

        assertThat(projections.hasProjectionIncidents(WORKSPACE)).isFalse();
    }

    @Test
    void legacySnapshotWithoutIncidentEntriesKeepsDirtyPayloadsQuarantined() {
        // Snapshots written before the registry existed carry dirty projections but no incident
        // list. Restoring must derive the quarantine instead of clearing it.
        var snapshot = new TemporalSnapshot(
            java.util.List.of(),
            java.util.List.of(),
            java.util.List.of(),
            java.util.List.of(),
            java.util.List.of(),
            java.util.List.of(ProjectionIncident.marker(
                WORKSPACE,
                "edge-dirty",
                ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL,
                2L,
                1L,
                NOW
            )),
            java.util.List.of(),
            java.util.List.of()
        );

        var projections = new InMemoryRelationProjectionStore();
        stateStore(projections).restore(WORKSPACE, snapshot);

        assertThat(projections.hasProjectionIncident(WORKSPACE, "edge-dirty")).isTrue();
        assertThat(projections.projectionIncidents(WORKSPACE)).singleElement()
            .extracting(ProjectionIncident::reason)
            .isEqualTo(ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL);
    }

    @Test
    void restoreReplacesAPopulatedStoreAndDropsStaleIncidents() {
        var source = new InMemoryRelationProjectionStore();
        source.recordProjectionIncident(
            WORKSPACE, "edge-late", ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL, 4L, 2L, NOW);
        var snapshot = stateStore(source).capture(WORKSPACE);

        // The destination already holds a live payload, a stricter incident, and a maximum-fence
        // tombstone for the same edge; a restore must replace all three with the captured state.
        var populated = new InMemoryRelationProjectionStore();
        populated.recordProjectionIncident(
            WORKSPACE, "edge-late", ProjectionIncident.Reason.LEASE_LOST, 4L, 2L, NOW.plusSeconds(5));
        populated.save(ProjectionIncident.marker(
            WORKSPACE, "edge-late", ProjectionIncident.Reason.LEASE_LOST, 4L, 2L, NOW.plusSeconds(5)));
        populated.save(ProjectionIncident.marker(
            WORKSPACE, "edge-extra", ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL, 9L, 9L, NOW));
        assertThat(populated.find(WORKSPACE, "edge-late")).isPresent();
        populated.delete(WORKSPACE, "edge-late", Long.MAX_VALUE, Long.MAX_VALUE, NOW.plusSeconds(9));
        assertThat(populated.storedKey(WORKSPACE, "edge-late"))
            .contains(new RelationProjectionStore.StoredKey(Long.MAX_VALUE, Long.MAX_VALUE));

        stateStore(populated).restore(WORKSPACE, snapshot);

        assertThat(populated.find(WORKSPACE, "edge-late")).isEmpty();
        assertThat(populated.find(WORKSPACE, "edge-extra")).isEmpty();
        assertThat(populated.storedKey(WORKSPACE, "edge-late"))
            .contains(new RelationProjectionStore.StoredKey(4L, 2L));
        assertThat(populated.projectionIncidents(WORKSPACE))
            .containsExactlyElementsOf(snapshot.projectionIncidents());
    }

    @Test
    void restoreKeepsTheCapturedTombstoneFenceForAQuarantinedEdge() {
        var source = new InMemoryRelationProjectionStore();
        // The guard reached (100,10) before the lease loss; the incident token records the
        // observation that triggered the quarantine at the lower (10,3) fence.
        source.recordProjectionIncident(
            WORKSPACE, "edge-quarantined", ProjectionIncident.Reason.LEASE_LOST, 10L, 3L, NOW);
        source.delete(WORKSPACE, "edge-quarantined", 100L, 10L, NOW.plusSeconds(1));

        var captured = stateStore(source).capture(WORKSPACE);
        assertThat(captured.edgeProjections()).singleElement().satisfies(projection -> {
            assertThat(projection.edgeId()).isEqualTo("edge-quarantined");
            assertThat(projection.tombstone()).isTrue();
            assertThat(projection.sourceWatermark()).isEqualTo(100L);
            assertThat(projection.projectionVersion()).isEqualTo(10L);
        });

        var restored = new InMemoryRelationProjectionStore();
        stateStore(restored).restore(WORKSPACE, captured);

        // A marker manufactured from the incident token would restore the guard at (10,3) and let
        // stale intermediate events become acceptable again.
        assertThat(restored.storedKey(WORKSPACE, "edge-quarantined"))
            .contains(new RelationProjectionStore.StoredKey(100L, 10L));
        assertThat(restored.hasProjectionIncident(WORKSPACE, "edge-quarantined")).isTrue();
        assertThat(restored.find(WORKSPACE, "edge-quarantined")).isEmpty();

        // A second cycle must keep the same fence: a restored tombstone is a payload in the live
        // map, not an entry in the deleted-edge index.
        var recaptured = stateStore(restored).capture(WORKSPACE);
        assertThat(recaptured.edgeProjections()).singleElement().satisfies(projection -> {
            assertThat(projection.tombstone()).isTrue();
            assertThat(projection.sourceWatermark()).isEqualTo(100L);
            assertThat(projection.projectionVersion()).isEqualTo(10L);
        });
        var second = new InMemoryRelationProjectionStore();
        stateStore(second).restore(WORKSPACE, recaptured);
        assertThat(second.storedKey(WORKSPACE, "edge-quarantined"))
            .contains(new RelationProjectionStore.StoredKey(100L, 10L));
        assertThat(second.hasProjectionIncident(WORKSPACE, "edge-quarantined")).isTrue();
    }

    @Test
    void captureRetriesWhenAQuarantineCycleStartsAndEndsDuringCapture() {
        var projections = new InMemoryRelationProjectionStore();
        projections.save(projection("edge-cycle", "stale", 1L));
        var raced = new AtomicBoolean();
        var racing = new RacingProjectionStore(projections, () -> {
            if (!raced.compareAndSet(false, true)) {
                return;
            }
            projections.recordProjectionIncident(
                WORKSPACE, "edge-cycle", ProjectionIncident.Reason.LEASE_LOST, 1L, 1L, NOW);
            projections.save(projection("edge-cycle", "rebuilt", 2L));
            projections.clearProjectionIncident(
                WORKSPACE, "edge-cycle", projections.projectionIncidents(WORKSPACE).get(0));
        });

        var captured = stateStore(racing).capture(WORKSPACE);

        // The captured payload must be the post-cycle state: the sequence and kind of transitions
        // in between do not matter, only that the revision proves the read was stable.
        assertThat(captured.edgeProjections()).singleElement()
            .extracting(RelationEdgeProjection::relationType)
            .isEqualTo("rebuilt");
        assertThat(captured.projectionIncidents()).isEmpty();
    }

    @Test
    void captureFailsClosedWhileQuarantineStateKeepsMoving() {
        var projections = new InMemoryRelationProjectionStore();
        projections.save(projection("edge-moving", "stale", 1L));
        var racing = new RacingProjectionStore(projections, () ->
            projections.recordProjectionIncident(
                WORKSPACE, "edge-moving", ProjectionIncident.Reason.LEASE_LOST, 1L, 1L, NOW));

        assertThatThrownBy(() -> stateStore(racing).capture(WORKSPACE))
            .isInstanceOf(TemporalValidationException.class)
            .satisfies(failure -> assertThat(((TemporalValidationException) failure).code())
                .isEqualTo(TemporalDiagnostics.TEMPORAL_SNAPSHOT_UNSTABLE));
    }

    private static StoreBackedTemporalStateStore stateStore(RelationProjectionStore projections) {
        var assertions = new InMemoryRelationAssertionStore();
        return new StoreBackedTemporalStateStore(
            assertions,
            assertions,
            new InMemoryDocumentValidityStore(),
            projections,
            new InMemoryRelationProjectionOutbox(() -> NOW)
        );
    }

    /**
     * Delegates every read but runs a writer right after the tombstone-inclusive payload scan, the
     * first of the three reads that {@code capture} brackets with the revision samples.
     */
    private static final class RacingProjectionStore implements RelationProjectionStore {

        private final InMemoryRelationProjectionStore delegate;
        private final Runnable afterPayloadRead;

        private RacingProjectionStore(
            InMemoryRelationProjectionStore delegate,
            Runnable afterPayloadRead
        ) {
            this.delegate = delegate;
            this.afterPayloadRead = afterPayloadRead;
        }

        @Override
        public void save(RelationEdgeProjection projection) {
            delegate.save(projection);
        }

        @Override
        public void delete(String workspaceId, String edgeId, long projectionVersion, Instant at) {
            delegate.delete(workspaceId, edgeId, projectionVersion, at);
        }

        @Override
        public Optional<RelationEdgeProjection> find(String workspaceId, String edgeId) {
            return delegate.find(workspaceId, edgeId);
        }

        @Override
        public List<RelationEdgeProjection> findAll(String workspaceId) {
            return delegate.findAll(workspaceId);
        }

        @Override
        public List<RelationEdgeProjection> findAllIncludingTombstones(String workspaceId) {
            List<RelationEdgeProjection> batch = delegate.findAllIncludingTombstones(workspaceId);
            afterPayloadRead.run();
            return batch;
        }

        @Override
        public List<ProjectionIncident> projectionIncidents(String workspaceId) {
            return delegate.projectionIncidents(workspaceId);
        }

        @Override
        public boolean hasProjectionIncidents(String workspaceId) {
            return delegate.hasProjectionIncidents(workspaceId);
        }

        @Override
        public boolean hasProjectionIncident(String workspaceId, String edgeId) {
            return delegate.hasProjectionIncident(workspaceId, edgeId);
        }

        @Override
        public boolean clearProjectionIncident(
            String workspaceId,
            String edgeId,
            ProjectionIncident expected
        ) {
            return delegate.clearProjectionIncident(workspaceId, edgeId, expected);
        }

        @Override
        public ProjectionWriteResult saveIfNewer(RelationEdgeProjection projection) {
            return delegate.saveIfNewer(projection);
        }

        @Override
        public Map<String, Long> versions(String workspaceId) {
            return delegate.versions(workspaceId);
        }

        @Override
        public long quarantineRevision(String workspaceId) {
            return delegate.quarantineRevision(workspaceId);
        }
    }

    private static RelationEdgeProjection projection(String edgeId, String relationType, long version) {
        return new RelationEdgeProjection(
            edgeId,
            WORKSPACE,
            relationType,
            Directionality.DIRECTED,
            "A",
            "B",
            List.of(new TimeInterval(NOW, null, TimePrecision.DAY)),
            NOW,
            null,
            TimeKind.STATE,
            Set.of(TimeKind.STATE),
            TimePrecision.DAY,
            false,
            EdgeStatus.ACTIVE,
            List.of("assertion-" + version),
            "ont-v1",
            "contract-1",
            0.9d,
            Map.of(),
            List.of(),
            relationType,
            "",
            1.0d,
            List.of(),
            List.of(),
            version,
            NOW,
            0L,
            false,
            false,
            false,
            List.of()
        );
    }
}
