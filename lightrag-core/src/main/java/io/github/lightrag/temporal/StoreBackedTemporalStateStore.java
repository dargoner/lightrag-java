package io.github.lightrag.temporal;

import io.github.lightrag.temporal.assertion.AssertionLinkStore;

import java.util.Objects;

/**
 * Composes the four temporal stores behind one snapshot-facing interface. The stores share the
 * workspace partition but are not enlisted in one database transaction; callers must restore a
 * workspace that is not being written concurrently.
 */
public final class StoreBackedTemporalStateStore implements TemporalStateStore {

    private final RelationAssertionStore assertionStore;
    private final AssertionLinkStore linkStore;
    private final DocumentValidityStore validityStore;
    private final RelationProjectionStore projectionStore;
    private final RelationProjectionOutbox outbox;

    public StoreBackedTemporalStateStore(
        RelationAssertionStore assertionStore,
        AssertionLinkStore linkStore,
        DocumentValidityStore validityStore,
        RelationProjectionStore projectionStore,
        RelationProjectionOutbox outbox
    ) {
        this.assertionStore = Objects.requireNonNull(assertionStore, "assertionStore");
        this.linkStore = Objects.requireNonNull(linkStore, "linkStore");
        this.validityStore = Objects.requireNonNull(validityStore, "validityStore");
        this.projectionStore = Objects.requireNonNull(projectionStore, "projectionStore");
        this.outbox = Objects.requireNonNull(outbox, "outbox");
    }

    @Override
    public TemporalSnapshot capture(String workspaceId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        ProjectionCapture projectionCapture = captureProjectionState(workspaceId);
        return new TemporalSnapshot(
            assertionStore.exportAll(workspaceId),
            linkStore.links(workspaceId),
            validityStore.exportAll(workspaceId),
            validityStore.exportEvents(workspaceId),
            validityStore.exportProvisions(workspaceId),
            // Tombstones are captured too: an incident-only edge must restore at the fence the
            // store actually reached. Manufacturing a marker from the recovery token can lower a
            // quarantined tombstone's fence and make stale intermediate events acceptable again.
            projectionCapture.projections(),
            projectionCapture.incidents(),
            projectionCapture.events()
        );
    }

    private record ProjectionCapture(
        java.util.List<RelationEdgeProjection> projections,
        java.util.List<ProjectionIncident> incidents,
        java.util.List<ProjectionEvent> events
    ) {
    }

    /**
     * Captures the projection state under the same revision fence the read path uses. A payload
     * captured while an incident or obligation existed, followed by a recovery that clears it
     * before the incidents are read, would otherwise restore an untrusted payload without its
     * quarantine. The revision advances on every such transition, so the capture is retried; if
     * the state never settles the snapshot fails closed instead of persisting a mix that no
     * validation covered.
     */
    private ProjectionCapture captureProjectionState(String workspaceId) {
        for (int attempt = 0; attempt < 3; attempt++) {
            long storeRevisionBefore = projectionStore.quarantineRevision(workspaceId);
            long outboxRevisionBefore = outbox.quarantineRevision(workspaceId);
            java.util.List<RelationEdgeProjection> projections =
                projectionStore.findAllIncludingTombstones(workspaceId);
            java.util.List<ProjectionIncident> incidents = capturedProjectionIncidents(workspaceId);
            java.util.List<ProjectionEvent> events = outbox.list(workspaceId);
            if (storeRevisionBefore == projectionStore.quarantineRevision(workspaceId)
                && outboxRevisionBefore == outbox.quarantineRevision(workspaceId)) {
                return new ProjectionCapture(projections, incidents, events);
            }
        }
        throw new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_SNAPSHOT_UNSTABLE,
            "projection quarantine state changed while capturing workspace '" + workspaceId + "'"
        );
    }

    /**
     * The outbox obligation marker is a durable quarantine source that a snapshot would otherwise
     * lose: the event list carries no uncertainty flag, and a restoring outbox reinserts rows as
     * settled. Materializing an equivalent incident keeps the edge quarantined across a restore even
     * when its incident write never landed.
     */
    private java.util.List<ProjectionIncident> capturedProjectionIncidents(String workspaceId) {
        java.util.List<ProjectionIncident> captured = projectionStore.projectionIncidents(workspaceId);
        if (!projectionStore.capability().requiresSingleWriter()) {
            return captured;
        }
        java.util.Set<String> unsettled = outbox.unsettledProjectionEdges(workspaceId);
        if (unsettled.isEmpty()) {
            return captured;
        }
        java.util.Map<String, ProjectionIncident> merged = new java.util.LinkedHashMap<>();
        for (ProjectionIncident incident : captured) {
            merged.put(incident.edgeId(), incident);
        }
        java.time.Instant at = java.time.Instant.now();
        for (String edgeId : unsettled) {
            java.util.Optional<RelationProjectionStore.StoredKey> stored =
                projectionStore.storedKey(workspaceId, edgeId);
            ProjectionIncident obligation = new ProjectionIncident(
                workspaceId,
                edgeId,
                ProjectionIncident.Reason.LEASE_LOST,
                stored.map(RelationProjectionStore.StoredKey::sourceWatermark).orElse(0L),
                stored.map(RelationProjectionStore.StoredKey::projectionVersion).orElse(0L),
                at
            );
            merged.merge(edgeId, obligation, ProjectionIncident::stricter);
        }
        return java.util.List.copyOf(merged.values());
    }

    @Override
    public void restore(String workspaceId, TemporalSnapshot snapshot) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(snapshot, "snapshot");
        assertionStore.replaceAll(workspaceId, snapshot.assertions());
        linkStore.replaceLinks(workspaceId, snapshot.supersedeLinks());
        validityStore.replaceAll(
            workspaceId,
            snapshot.documentValidities(),
            snapshot.documentEvents(),
            snapshot.provisionValidities()
        );
        java.util.List<ProjectionIncident> incidents = snapshot.effectiveProjectionIncidents();
        // Projections first so the captured fence is in place when the registry is rewritten:
        // a store that keeps observations monotonic must not raise the restored fence.
        projectionStore.replaceAll(workspaceId, withIncidentMarkers(workspaceId, snapshot, incidents));
        projectionStore.replaceIncidents(workspaceId, incidents);
        outbox.replaceAll(workspaceId, snapshot.outboxEvents());
    }

    /**
     * An incident-only edge has no captured payload, so a plain {@code replaceAll} would tombstone
     * it with the maximum fence (making every later rebuild stale) and would keep whatever payload
     * the current store happens to hold. Materializing a payload-free marker at the captured fence
     * restores exactly the state the snapshot describes.
     */
    private static java.util.List<RelationEdgeProjection> withIncidentMarkers(
        String workspaceId,
        TemporalSnapshot snapshot,
        java.util.List<ProjectionIncident> incidents
    ) {
        if (incidents.isEmpty()) {
            return snapshot.edgeProjections();
        }
        java.util.List<RelationEdgeProjection> projections =
            new java.util.ArrayList<>(snapshot.edgeProjections());
        java.util.Set<String> captured = new java.util.HashSet<>();
        for (RelationEdgeProjection projection : projections) {
            captured.add(projection.edgeId());
        }
        for (ProjectionIncident incident : incidents) {
            if (!captured.add(incident.edgeId())) {
                continue;
            }
            projections.add(ProjectionIncident.tombstoneMarker(
                workspaceId,
                incident.edgeId(),
                incident.reason(),
                incident.sourceWatermark(),
                incident.projectionVersion(),
                incident.recordedAt()
            ));
        }
        return java.util.List.copyOf(projections);
    }
}
