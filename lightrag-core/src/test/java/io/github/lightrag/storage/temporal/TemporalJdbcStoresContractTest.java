package io.github.lightrag.storage.temporal;

import io.github.lightrag.temporal.AssertionCursor;
import io.github.lightrag.temporal.AssertionParticipant;
import io.github.lightrag.temporal.AssertionQuery;
import io.github.lightrag.temporal.AssertionStatus;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.DocumentEventType;
import io.github.lightrag.temporal.DocumentLifecycleEvent;
import io.github.lightrag.temporal.DocumentScope;
import io.github.lightrag.temporal.DocumentStatusFilter;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.DocumentValidity;
import io.github.lightrag.temporal.DocumentValidityStore;
import io.github.lightrag.temporal.EdgeStatus;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.ProjectionEvent;
import io.github.lightrag.temporal.ProjectionIncident;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationAssertionStore;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.RelationProjectionOutbox;
import io.github.lightrag.temporal.RelationProjectionStore;
import io.github.lightrag.temporal.ReplacementStatus;
import io.github.lightrag.temporal.SourceReplacement;
import io.github.lightrag.temporal.SourceReplacementStore;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Shared contract for the MySQL and PostgreSQL bitemporal stores. Subclasses only supply stores
 * bootstrapped against a live database.
 */
public abstract class TemporalJdbcStoresContractTest {

    private static final Instant T0 = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant T1 = Instant.parse("2024-02-01T00:00:00Z");
    private static final Instant T2 = Instant.parse("2024-03-01T00:00:00Z");
    private static final Instant T3 = Instant.parse("2024-04-01T00:00:00Z");
    /**
     * Workspace-wide purges are destructive for every workspace in the shared test database, so the
     * tests that exercise them stamp their rows far before any other test's timestamps and cut in
     * disjoint windows that also exclude each other's leftovers; otherwise one purge deletes
     * another test's fixtures and the exact purge counts depend on execution order.
     */
    private static final Instant PURGE_ALL_AT = Instant.parse("2000-01-01T00:00:00Z");

    private static final Instant PURGE_ALL_CUTOFF = Instant.parse("2000-06-01T00:00:00Z");

    private static final Instant PURGE_STATUS_AT = Instant.parse("2001-01-01T00:00:00Z");

    private static final Instant PURGE_STATUS_CUTOFF = Instant.parse("2001-06-01T00:00:00Z");

    private static final Instant PURGE_AUDIT_AT = Instant.parse("2002-01-01T00:00:00Z");

    private static final Instant PURGE_AUDIT_CUTOFF = Instant.parse("2002-06-01T00:00:00Z");
    private static final String RELATION = "works_for";

    protected abstract Stores stores();

    @Test
    void assertionAppendIsIdempotentAndWorkspaceScoped() {
        var workspace = newWorkspace();
        var store = stores().assertionStore();

        var first = store.append(assertion("a1", "k1", workspace, "alice", "acme", T0, null, T0));
        var duplicate = store.append(assertion("a2", "k1", workspace, "alice", "acme", T0, T2, T1));

        assertThat(duplicate.assertionId()).isEqualTo(first.assertionId());
        assertThat(duplicate.versionNo()).isEqualTo(1);
        assertThat(store.find(workspace, "a1")).isPresent();
        assertThat(store.find(workspace, "a2")).isEmpty();
        assertThat(store.findAll(workspace, AssertionQuery.current(), AssertionCursor.start(), 10).items())
            .extracting(RelationAssertion::assertionId)
            .containsExactly("a1");
        assertThat(store.findAll(newWorkspace(), AssertionQuery.current(), AssertionCursor.start(), 10).items())
            .isEmpty();
    }

    @Test
    void assertionVisibilityHonorsKnownAsOfAndRetraction() {
        var workspace = newWorkspace();
        var store = stores().assertionStore();
        store.append(assertion("a1", "k1", workspace, "alice", "acme", T0, null, T0));

        store.markRetracted(workspace, "a1", T2, "source removed");

        assertThat(store.findAll(workspace, AssertionQuery.current().withKnownAsOf(T1),
            AssertionCursor.start(), 10).items()).hasSize(1);
        assertThat(store.findAll(workspace, AssertionQuery.current().withKnownAsOf(T3),
            AssertionCursor.start(), 10).items()).isEmpty();
        var audit = store.findAll(
            workspace,
            new AssertionQuery(T3, true, null, Set.of(), null, null, true),
            AssertionCursor.start(),
            10
        );
        assertThat(audit.items()).extracting(RelationAssertion::assertionId).containsExactly("a1");
        assertThat(audit.items().get(0).status()).isEqualTo(AssertionStatus.RETRACTED);
    }

    @Test
    void assertionPagesWithKeysetCursor() {
        var workspace = newWorkspace();
        var store = stores().assertionStore();
        store.append(assertion("a1", "k1", workspace, "alice", "acme", T0, null, T0));
        store.append(assertion("a2", "k2", workspace, "bob", "acme", T0, null, T1));

        var firstPage = store.findAll(workspace, AssertionQuery.current(), AssertionCursor.start(), 1);
        assertThat(firstPage.items()).hasSize(1);
        assertThat(firstPage.hasMore()).isTrue();
        var secondPage = store.findAll(
            workspace, AssertionQuery.current(), new AssertionCursor(firstPage.nextCursor()), 1
        );
        assertThat(secondPage.items()).extracting(RelationAssertion::assertionId).containsExactly("a2");
        assertThat(secondPage.hasMore()).isFalse();
    }

    @Test
    void documentEventsReplayAndExposeInForceWindows() {
        var workspace = newWorkspace();
        var validity = stores().validityStore();
        validity.upsert(metadata(workspace, "doc-1", "family-1"));
        validity.appendEvent(event(workspace, "doc-1", "e1", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", null, "2024-01-01T00:00:00Z"));
        validity.appendEvent(event(workspace, "doc-1", "e2", 1, DocumentEventType.REPEAL,
            "2025-01-01T00:00:00Z", null, "2024-02-01T00:00:00Z"));

        assertThat(validity.events(workspace, "doc-1", T1.minusSeconds(1), -1, 10))
            .extracting(DocumentLifecycleEvent::eventId)
            .containsExactly("e1");
        assertThat(validity.events(workspace, "doc-1", null, -1, 10)).hasSize(2);
        assertThat(validity.findAsOf(workspace, "doc-1", T1).orElseThrow().inForceAt(Instant.parse("2024-06-01T00:00:00Z")))
            .isTrue();
        assertThat(validity.find(workspace, "doc-1").orElseThrow().inForceAt(Instant.parse("2026-01-01T00:00:00Z")))
            .isFalse();

        assertThat(validity.findByWorkspace(
            workspace, DocumentStatusFilter.IN_FORCE, Instant.parse("2024-01-15T00:00:00Z"), null, 10
        ).items()).hasSize(1);
        var inForce = validity.findInForceAt(
            workspace,
            Set.of(DocumentType.POLICY),
            Instant.parse("2024-06-01T00:00:00Z"),
            null,
            null,
            null,
            10
        );
        assertThat(inForce.items()).extracting(DocumentValidity::documentId).containsExactly("doc-1");
    }

    @Test
    void latestInForceRequiresAnExplicitScope() {
        var workspace = newWorkspace();
        var validity = stores().validityStore();
        validity.upsert(metadata(workspace, "doc-1", "family-1"));
        validity.appendEvent(event(workspace, "doc-1", "e1", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", null, "2024-01-01T00:00:00Z"));

        assertThatThrownBy(() -> validity.findLatestInForce(
            workspace,
            Set.of(DocumentType.POLICY),
            Instant.parse("2024-06-01T00:00:00Z"),
            null,
            null,
            10
        )).hasMessageContaining("SCOPE_REQUIRED");
        assertThat(validity.findLatestInForce(
            workspace,
            Set.of(DocumentType.POLICY),
            Instant.parse("2024-06-01T00:00:00Z"),
            null,
            DocumentScope.family("family-1"),
            10
        ).items()).extracting(DocumentValidity::documentId).containsExactly("doc-1");
    }

    @Test
    void outboxClaimGrantsLeaseAndRejectsStaleGeneration() {
        var workspace = newWorkspace();
        var outbox = stores().outbox();
        outbox.enqueue(projectionEvent(workspace, "ev-1", "edge-1", 1));

        var leaseUntil = Instant.now().plusSeconds(60);
        var claimed = outbox.claim(workspace, 10, "owner-a", leaseUntil);
        assertThat(claimed).hasSize(1);
        var lease = claimed.get(0);
        assertThat(lease.leaseOwner()).isEqualTo("owner-a");
        assertThat(lease.leaseGeneration()).isPositive();
        assertThat(outbox.isLeaseValid(workspace, "ev-1", "owner-a", lease.leaseGeneration())).isTrue();
        assertThat(outbox.withLease(workspace, "ev-1", "owner-a", lease.leaseGeneration(), () -> "ok"))
            .contains("ok");
        assertThat(outbox.claim(workspace, 10, "owner-b", leaseUntil)).isEmpty();

        assertThat(outbox.markProcessed(workspace, "ev-1", "owner-a", lease.leaseGeneration() + 1, T3)).isFalse();
        assertThat(outbox.markProcessed(workspace, "ev-1", "owner-a", lease.leaseGeneration(), T3)).isTrue();
        assertThat(outbox.lag(workspace)).isZero();
        assertThat(outbox.withLease(workspace, "ev-1", "owner-a", lease.leaseGeneration(), () -> "late"))
            .isEmpty();
    }

    @Test
    void projectionObligationKeepsTheEdgeUnsettledUntilTheEventIsAcknowledged() {
        var workspace = newWorkspace();
        var outbox = stores().outbox();
        outbox.enqueue(projectionEvent(workspace, "ev-1", "edge-1", 1));
        outbox.enqueue(projectionEvent(workspace, "ev-2", "edge-1", 2));
        outbox.enqueue(projectionEvent(workspace, "ev-3", "edge-2", 1));
        assertThat(outbox.unsettledProjectionEdges(workspace)).isEmpty();

        var claimed = outbox.claim(workspace, 10, "owner-a", Instant.now().plusSeconds(60));
        assertThat(claimed).hasSize(3);

        // The obligation is independent of the lease so a restarted process can find it.
        assertThat(outbox.markProjectionUncertain(workspace, "ev-1")).isTrue();
        assertThat(outbox.markProjectionUncertain(workspace, "ev-2")).isTrue();
        assertThat(outbox.markProjectionUncertain(workspace, "ev-3")).isTrue();
        assertThat(outbox.unsettledProjectionEdges(workspace))
            .containsExactlyInAnyOrder("edge-1", "edge-2");
        assertThat(outbox.markProjectionUncertain(workspace, "ev-missing")).isFalse();

        // Acknowledging one event clears only its own obligation; the edge stays unsettled while
        // another event for the same edge is still in flight.
        assertThat(outbox.markProcessed(
            workspace, "ev-1", "owner-a", generationOf(claimed, "ev-1"), T3)).isTrue();
        assertThat(outbox.unsettledProjectionEdges(workspace))
            .containsExactlyInAnyOrder("edge-1", "edge-2");
        assertThat(outbox.markProcessed(
            workspace, "ev-2", "owner-a", generationOf(claimed, "ev-2"), T3)).isTrue();
        assertThat(outbox.unsettledProjectionEdges(workspace)).containsExactly("edge-2");

        // A verified rebuild clears the remaining obligation without an acknowledgement.
        assertThat(outbox.clearProjectionUncertain(workspace, "edge-2")).isTrue();
        assertThat(outbox.unsettledProjectionEdges(workspace)).isEmpty();
    }

    @Test
    void projectionWritesAreConditionalAndDeletionLeavesATombstoneVersion() {
        var workspace = newWorkspace();
        var store = stores().projectionStore();
        var first = projection(workspace, "edge-1", 1, 10, false);

        assertThat(store.saveIfNewer(first)).isEqualTo(new RelationProjectionStore.ProjectionWriteResult(true, 1));
        assertThat(store.saveIfNewer(projection(workspace, "edge-1", 1, 10, false)))
            .isEqualTo(new RelationProjectionStore.ProjectionWriteResult(false, 1));
        assertThat(store.saveIfNewer(projection(workspace, "edge-1", 2, 11, false)).accepted()).isTrue();
        assertThat(store.find(workspace, "edge-1")).isPresent();

        store.delete(workspace, "edge-1", 3, T3);

        assertThat(store.find(workspace, "edge-1")).isEmpty();
        assertThat(store.findAll(workspace)).isEmpty();
        assertThat(store.versions(workspace)).containsEntry("edge-1", 3L);
        assertThat(store.saveIfNewer(projection(workspace, "edge-1", 2, 11, false)).accepted()).isFalse();
        assertThat(store.find(workspace, "edge-1")).isEmpty();
    }

    @Test
    void tombstoneOnAnAbsentEdgeKeepsRejectingOlderProjections() {
        var workspace = newWorkspace();
        var store = stores().projectionStore();

        store.delete(workspace, "edge-new", 5, T3);

        assertThat(store.versions(workspace)).containsEntry("edge-new", 5L);
        assertThat(store.saveIfNewer(projection(workspace, "edge-new", 1, 0, false)).accepted())
            .isFalse();
        assertThat(store.find(workspace, "edge-new")).isEmpty();
    }

    @Test
    void projectionIncidentsStayIndependentAndMergeTheStricterReason() {
        var workspace = newWorkspace();
        var store = stores().projectionStore();
        store.save(projection(workspace, "edge-1", 1, 10, false));

        // A dirty observation quarantines the edge even though its payload is replaced in place.
        store.save(ProjectionIncident.dirtyCopy(
            projection(workspace, "edge-1", 2, 11, false),
            ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL,
            11L,
            2L
        ));
        assertThat(store.projectionIncidents(workspace)).singleElement()
            .extracting(ProjectionIncident::reason)
            .isEqualTo(ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL);

        // A stricter observation wins, and a later weaker one cannot relax it.
        store.recordProjectionIncident(
            workspace, "edge-1", ProjectionIncident.Reason.LEASE_LOST, 12L, 3L, T1);
        store.recordProjectionIncident(
            workspace, "edge-1", ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL, 13L, 4L, T2);
        assertThat(store.projectionIncidents(workspace)).singleElement()
            .extracting(ProjectionIncident::reason)
            .isEqualTo(ProjectionIncident.Reason.LEASE_LOST);

        // A clean rebuild installs its own business attributes but keeps the incident and reason.
        var rebuilt = withAttributes(
            projection(workspace, "edge-1", 4, 13, false), Map.of("fresh", "yes"));
        store.save(rebuilt);
        assertThat(store.find(workspace, "edge-1").orElseThrow().attributes())
            .containsEntry("fresh", "yes");
        var stored = store.projectionIncidents(workspace).get(0);
        assertThat(stored.reason()).isEqualTo(ProjectionIncident.Reason.LEASE_LOST);

        // Clearing requires the validated identity; a mismatching fence leaves the incident.
        var mismatched = new ProjectionIncident(
            workspace,
            "edge-1",
            stored.reason(),
            stored.sourceWatermark() + 1L,
            stored.projectionVersion(),
            stored.recordedAt()
        );
        assertThat(store.clearProjectionIncident(workspace, "edge-1", mismatched)).isFalse();
        assertThat(store.hasProjectionIncident(workspace, "edge-1")).isTrue();

        assertThat(store.clearProjectionIncident(workspace, "edge-1", stored)).isTrue();
        assertThat(store.hasProjectionIncident(workspace, "edge-1")).isFalse();
        assertThat(store.projectionIncidents(workspace)).isEmpty();
    }

    @Test
    void unrecognizedAndMissingReasonsStayAtTheStricterRequirement() {
        var workspace = newWorkspace();
        var store = stores().projectionStore();

        // A marker value that is neither known reason is a lost lease, matching reasonOf.
        store.save(withAttributes(
            ProjectionIncident.dirtyCopy(
                projection(workspace, "edge-unknown", 1, 40, false),
                ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL, 40L, 1L),
            Map.of(ProjectionIncident.REASON_ATTRIBUTE, "UNKNOWN")));
        assertThat(store.projectionIncidents(workspace)).singleElement()
            .extracting(ProjectionIncident::reason)
            .isEqualTo(ProjectionIncident.Reason.LEASE_LOST);

        // A clean rebuild must not turn that corrupted marker into the weaker delete reason.
        store.save(projection(workspace, "edge-unknown", 2, 41, false));
        assertThat(store.projectionIncidents(workspace)).singleElement()
            .extracting(ProjectionIncident::reason)
            .isEqualTo(ProjectionIncident.Reason.LEASE_LOST);

        // A stored delete incident plus an incoming dirty observation without a reason is a lost
        // lease as well; the merged row must record the stricter requirement.
        store.recordProjectionIncident(
            workspace, "edge-reasonless", ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL, 50L, 1L, T1);
        store.save(withAttributes(
            ProjectionIncident.dirtyCopy(
                projection(workspace, "edge-reasonless", 2, 51, false),
                ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL, 51L, 2L),
            Map.of("note", "no-reason")));
        assertThat(store.find(workspace, "edge-reasonless").orElseThrow().attributes())
            .containsEntry(ProjectionIncident.REASON_ATTRIBUTE,
                ProjectionIncident.Reason.LEASE_LOST.name());

        // A trailing space is not the delete marker. Java compares the value exactly, so a PAD
        // SPACE collation must not let a clean rebuild canonicalize it into the weaker reason.
        store.save(withAttributes(
            ProjectionIncident.dirtyCopy(
                projection(workspace, "edge-spaced", 1, 60, false),
                ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL, 60L, 1L),
            Map.of(ProjectionIncident.REASON_ATTRIBUTE,
                ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL.name() + " ")));
        assertThat(store.projectionIncidents(workspace))
            .filteredOn(incident -> incident.edgeId().equals("edge-spaced"))
            .singleElement()
            .extracting(ProjectionIncident::reason)
            .isEqualTo(ProjectionIncident.Reason.LEASE_LOST);
        store.save(projection(workspace, "edge-spaced", 2, 61, false));
        assertThat(store.find(workspace, "edge-spaced").orElseThrow().attributes())
            .containsEntry(ProjectionIncident.REASON_ATTRIBUTE,
                ProjectionIncident.Reason.LEASE_LOST.name());
    }

    @Test
    void restoringASnapshotKeepsAnIncidentOnlyEdgeRecoverable() {
        var workspace = newWorkspace();
        var stores = stores();
        var projectionStore = stores.projectionStore();
        projectionStore.recordProjectionIncident(
            workspace, "edge-restore", ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL, 8L, 5L, T1);
        var state = new io.github.lightrag.temporal.StoreBackedTemporalStateStore(
            stores.assertionStore(),
            (io.github.lightrag.temporal.assertion.AssertionLinkStore) stores.assertionStore(),
            stores.validityStore(),
            projectionStore,
            stores.outbox()
        );

        var snapshot = state.capture(workspace);

        // A maximum-fence tombstone that lands between capture and restore must be healed: keeping
        // it would make every later rebuild of the incident-only edge stale.
        projectionStore.delete(workspace, "edge-restore", Long.MAX_VALUE, Long.MAX_VALUE, T2);
        assertThat(projectionStore.storedKey(workspace, "edge-restore"))
            .contains(new RelationProjectionStore.StoredKey(Long.MAX_VALUE, Long.MAX_VALUE));

        state.restore(workspace, snapshot);

        // The captured fence has to survive the restore.
        assertThat(projectionStore.storedKey(workspace, "edge-restore"))
            .contains(new RelationProjectionStore.StoredKey(8L, 5L));
        assertThat(projectionStore.hasProjectionIncident(workspace, "edge-restore")).isTrue();

        var stored = projectionStore.projectionIncidents(workspace).get(0);
        assertThat(projectionStore.clearProjectionIncident(workspace, "edge-restore", stored)).isTrue();
        assertThat(projectionStore.saveIfNewer(
            projection(workspace, "edge-restore", 6, 8, false)).accepted()).isTrue();

        // A live row written for an incident-only edge after the capture must not survive either:
        // the snapshot says the edge is quarantined without a payload.
        projectionStore.recordProjectionIncident(
            workspace, "edge-restore-late", ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL, 4L, 2L, T1);
        var quarantined = state.capture(workspace);
        projectionStore.save(projection(workspace, "edge-restore-late", 9, 9, false));

        state.restore(workspace, quarantined);

        assertThat(projectionStore.find(workspace, "edge-restore-late")).isEmpty();
        assertThat(projectionStore.storedKey(workspace, "edge-restore-late"))
            .contains(new RelationProjectionStore.StoredKey(4L, 2L));
        assertThat(projectionStore.projectionIncidents(workspace))
            .filteredOn(incident -> incident.edgeId().equals("edge-restore-late"))
            .singleElement()
            .extracting(ProjectionIncident::reason)
            .isEqualTo(ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL);
    }

    @Test
    void incidentOnlyMarkerDoesNotResurfaceAsLiveProjection() {
        var workspace = newWorkspace();
        var store = stores().projectionStore();
        store.recordProjectionIncident(
            workspace, "edge-orphan", ProjectionIncident.Reason.DELETE_ON_UNSAFE_LEVEL, 21L, 7L, T1);

        // The registry outlives the payload: no row, but the incident must be visible.
        assertThat(store.find(workspace, "edge-orphan")).isEmpty();
        assertThat(store.findAll(workspace)).isEmpty();
        var stored = store.projectionIncidents(workspace).get(0);
        assertThat(stored.edgeId()).isEqualTo("edge-orphan");

        // Clearing removes the quarantine without resurrecting an empty live projection.
        assertThat(store.clearProjectionIncident(workspace, "edge-orphan", stored)).isTrue();
        assertThat(store.hasProjectionIncident(workspace, "edge-orphan")).isFalse();
        assertThat(store.find(workspace, "edge-orphan")).isEmpty();
        assertThat(store.findAll(workspace)).isEmpty();
    }

    @Test
    void replaceAllRoundTripsAssertionHistoryAndLinks() {
        var workspace = newWorkspace();
        var store = stores().assertionStore();
        store.append(assertion("a1", "k1", workspace, "alice", "acme", T0, null, T0));
        store.append(assertion("a2", "k2", workspace, "alice", "acme", T0, null, T1)
            .toBuilder().supersedesAssertionIds(List.of("a1")).build());
        var linkStore = (io.github.lightrag.temporal.assertion.AssertionLinkStore) store;
        var exported = store.exportAll(workspace);
        var links = linkStore.links(workspace);
        assertThat(exported).extracting(RelationAssertion::assertionId).containsExactly("a1", "a2");
        assertThat(links).singleElement().satisfies(link -> {
            assertThat(link.previousAssertionId()).isEqualTo("a1");
            assertThat(link.nextAssertionId()).isEqualTo("a2");
            assertThat(link.supersedeOpId()).isNotBlank();
        });

        var retracted = exported.stream()
            .map(item -> item.assertionId().equals("a2")
                ? item.toBuilder()
                    .status(AssertionStatus.RETRACTED)
                    .retractedAt(T2)
                    .endReason(io.github.lightrag.temporal.EndReason.LEGACY_SOURCE_MISSING)
                    .build()
                : item)
            .toList();
        store.replaceAll(workspace, retracted);
        linkStore.replaceLinks(workspace, links);

        assertThat(store.find(workspace, "a2").orElseThrow().status()).isEqualTo(AssertionStatus.RETRACTED);
        assertThat(store.find(workspace, "a1").orElseThrow().status()).isEqualTo(AssertionStatus.SUPERSEDED);
        assertThat(store.exportAll(workspace)).hasSize(2);
        assertThat(linkStore.links(workspace)).hasSize(1);

        var otherWorkspace = newWorkspace();
        assertThatThrownBy(() -> store.replaceAll(
            workspace,
            List.of(assertion("x1", "kx", otherWorkspace, "alice", "acme", T0, null, T0))
        ))
            .isInstanceOf(io.github.lightrag.temporal.TemporalValidationException.class)
            .hasMessageContaining("instead of");
        assertThat(store.exportAll(workspace)).hasSize(2);
    }

    @Test
    void validityReplaceAllRestoresEventStreamAndRecomputesWindows() {
        var workspace = newWorkspace();
        var validity = stores().validityStore();
        validity.upsert(metadata(workspace, "doc-1", "family-1"));
        validity.appendEvent(event(workspace, "doc-1", "e1", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", null, "2024-01-01T00:00:00Z"));
        var exported = validity.exportAll(workspace);
        var events = validity.exportEvents(workspace);
        var before = validity.find(workspace, "doc-1").orElseThrow();

        validity.replaceAll(workspace, exported, events, List.of());

        var after = validity.find(workspace, "doc-1").orElseThrow();
        assertThat(after.inForceWindows()).isEqualTo(before.inForceWindows());
        assertThat(after.status()).isEqualTo(before.status());
        assertThat(validity.events(workspace, "doc-1", null, -1, 10)).hasSize(1);

        var otherWorkspace = newWorkspace();
        assertThatThrownBy(() -> validity.replaceAll(
            workspace,
            List.of(metadata(otherWorkspace, "doc-2", "family-2")),
            List.of(),
            List.of()
        ))
            .isInstanceOf(io.github.lightrag.temporal.TemporalValidationException.class)
            .hasMessageContaining("instead of");
        assertThat(validity.find(workspace, "doc-1")).isPresent();
    }

    @Test
    void outboxListAndReplaceAllRoundTripResetsLeases() {
        var workspace = newWorkspace();
        var outbox = stores().outbox();
        outbox.enqueue(projectionEvent(workspace, "ev-1", "edge-1", 1));
        var listed = outbox.list(workspace);
        assertThat(listed).extracting(ProjectionEvent::eventId).containsExactly("ev-1");
        var leaseUntil = Instant.now().plusSeconds(60);
        assertThat(outbox.claim(workspace, 10, "owner-a", leaseUntil)).hasSize(1);

        outbox.replaceAll(workspace, listed);

        assertThat(outbox.list(workspace)).hasSize(1);
        assertThat(outbox.lag(workspace)).isEqualTo(1);
        assertThat(outbox.claim(workspace, 10, "owner-b", leaseUntil)).singleElement()
            .satisfies(event -> assertThat(event.leaseOwner()).isEqualTo("owner-b"));
        assertThatThrownBy(() -> outbox.replaceAll(
            workspace,
            List.of(projectionEvent(newWorkspace(), "ev-2", "edge-2", 1))
        ))
            .isInstanceOf(io.github.lightrag.temporal.TemporalValidationException.class)
            .hasMessageContaining("instead of");
        assertThat(outbox.list(workspace)).hasSize(1);
    }

    @Test
    void sourceReplacementRegisterMergesChunkIdsAndKeepsTerminalRowsImmutable() {
        var workspace = newWorkspace();
        var store = stores().sourceReplacementStore();
        var replacement = sourceReplacement(workspace, "doc-1", "op-1", List.of("c1"), "task-1");

        var first = store.register(replacement);
        assertThat(first.status()).isEqualTo(ReplacementStatus.REGISTERED);

        var second = store.register(sourceReplacement(workspace, "doc-1", "op-1", List.of("c2"), "task-1"));
        assertThat(second.replacedChunkIds()).containsExactly("c1", "c2");

        store.markApplied(workspace, "op-1", T1);
        var applied = store.find(workspace, "op-1").orElseThrow();
        assertThat(applied.status()).isEqualTo(ReplacementStatus.APPLIED);

        var afterTerminal = store.register(sourceReplacement(workspace, "doc-1", "op-1", List.of("c3"), "task-1"));
        assertThat(afterTerminal.replacedChunkIds()).isEqualTo(applied.replacedChunkIds());
    }

    @Test
    void sourceReplacementDeleteTerminalBeforeOnlyRemovesExpiredTerminalRows() {
        var workspace = newWorkspace();
        var store = stores().sourceReplacementStore();
        store.register(sourceReplacement(workspace, "doc-1", "op-1", List.of("c1"), "task-1"));
        store.markApplied(workspace, "op-1", T0);
        store.register(sourceReplacement(workspace, "doc-1", "op-2", List.of("c2"), "task-1"));
        store.markFailed(workspace, "op-2", T0, "failed");
        store.register(sourceReplacement(workspace, "doc-1", "op-3", List.of("c3"), "task-1"));

        assertThat(store.deleteTerminalBefore(workspace, T1)).isEqualTo(2L);
        assertThat(store.find(workspace, "op-1")).isEmpty();
        assertThat(store.find(workspace, "op-2")).isEmpty();
        assertThat(store.find(workspace, "op-3"))
            .isPresent()
            .hasValueSatisfying(r -> assertThat(r.status()).isEqualTo(ReplacementStatus.REGISTERED));
    }

    @Test
    void sourceReplacementReopenFailedForRetryKeepsOriginalChunkSet() {
        var workspace = newWorkspace();
        var store = stores().sourceReplacementStore();
        var first = store.register(sourceReplacement(workspace, "doc-1", "op-1", List.of("c1"), "task-1"));
        store.markFailed(workspace, "op-1", T0, "ingest failed");

        // Terminal rows stay immutable, so a retry cannot re-register the new chunk set.
        store.register(sourceReplacement(workspace, "doc-1", "op-1", List.of("c2"), "task-1"));
        assertThat(store.find(workspace, "op-1").orElseThrow().replacedChunkIds())
            .containsExactly("c1");

        assertThat(store.reopenFailedForRetry(workspace, "op-1", T2)).isTrue();
        var reopened = store.find(workspace, "op-1").orElseThrow();
        assertThat(reopened.status()).isEqualTo(ReplacementStatus.REGISTERED);
        assertThat(reopened.replacedChunkIds()).containsExactly("c1");
        assertThat(reopened.registeredAt()).isEqualTo(first.registeredAt());
        assertThat(reopened.completedAt()).isNull();
        assertThat(reopened.failureReason()).isNull();

        // A converged operation must not be reopened by a later retry request.
        store.markApplied(workspace, "op-1", T3);
        assertThat(store.reopenFailedForRetry(workspace, "op-1", T3)).isFalse();
        assertThat(store.find(workspace, "op-1").orElseThrow().status())
            .isEqualTo(ReplacementStatus.APPLIED);
    }

    @Test
    void sourceReplacementLookupsExposeRegisteredAndAllStatuses() {
        var workspace = newWorkspace();
        var store = stores().sourceReplacementStore();
        store.register(sourceReplacement(workspace, "doc-1", "op-1", List.of("c1"), "task-1"));
        store.register(sourceReplacement(workspace, "doc-1", "op-2", List.of("c2"), "task-1"));
        store.register(sourceReplacement(workspace, "doc-2", "op-3", List.of("c3"), "task-1"));
        store.markApplied(workspace, "op-1", T1);
        store.markFailed(workspace, "op-2", T1, "failed");

        assertThat(store.findByDocument(workspace, "doc-1"))
            .extracting(SourceReplacement::operationId)
            .containsExactly("op-1", "op-2");
        assertThat(store.findRegistered(workspace))
            .extracting(SourceReplacement::operationId)
            .containsExactly("op-3");

        store.reopenFailedForRetry(workspace, "op-2", T2);
        assertThat(store.findRegistered(workspace))
            .extracting(SourceReplacement::operationId)
            .containsExactlyInAnyOrder("op-2", "op-3");
        assertThat(store.findByDocument(newWorkspace(), "doc-1")).isEmpty();
    }

    @Test
    void sourceReplacementDeleteTerminalBeforeHonorsBatchLimit() {
        var workspace = newWorkspace();
        var store = stores().sourceReplacementStore();
        store.register(sourceReplacement(workspace, "doc-1", "op-1", List.of("c1"), "task-1"));
        store.markApplied(workspace, "op-1", T0);
        store.register(sourceReplacement(workspace, "doc-1", "op-2", List.of("c2"), "task-1"));
        store.markFailed(workspace, "op-2", T0, "failed");
        store.register(sourceReplacement(workspace, "doc-1", "op-3", List.of("c3"), "task-1"));
        store.markApplied(workspace, "op-3", T0);

        assertThat(store.deleteTerminalBefore(workspace, T1, 2)).isEqualTo(2L);
        assertThat(store.find(workspace, "op-1")).isEmpty();
        assertThat(store.find(workspace, "op-2")).isEmpty();
        assertThat(store.find(workspace, "op-3")).isPresent();

        assertThat(store.deleteTerminalBefore(workspace, T1, 2)).isEqualTo(1L);
        assertThat(store.find(workspace, "op-3")).isEmpty();
    }

    @Test
    void sourceReplacementDeleteTerminalBeforeCanKeepFailedRecoveryRows() {
        var workspace = newWorkspace();
        var store = stores().sourceReplacementStore();
        store.register(sourceReplacement(workspace, "doc-1", "op-1", List.of("c1"), "task-1"));
        store.markApplied(workspace, "op-1", T0);
        store.register(sourceReplacement(workspace, "doc-1", "op-2", List.of("c2"), "task-1"));
        store.markFailed(workspace, "op-2", T0, "failed");

        assertThat(store.deleteTerminalBefore(
            workspace, T1, 10, Set.of(ReplacementStatus.APPLIED)
        )).isEqualTo(1L);
        assertThat(store.find(workspace, "op-1")).isEmpty();
        assertThat(store.find(workspace, "op-2")).isPresent();

        assertThatThrownBy(() -> store.deleteTerminalBefore(
            workspace, T1, 10, Set.of(ReplacementStatus.REGISTERED)
        ))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sourceReplacementAuditCleanupKeepsLiveLedgerAndManualAudits() {
        var workspace = newWorkspace();
        var assertions = stores().assertionStore();
        var replacements = stores().sourceReplacementStore();
        assertions.append(assertion("a-live", "k-live", workspace, "alice", "acme", T0, null, T0));
        assertions.recordRetraction(new io.github.lightrag.temporal.AssertionRetraction(
            workspace,
            "a-live",
            T0,
            new io.github.lightrag.temporal.RetractionAudit(
                "SOURCE_REPLACED", "test", "task-1", "op-live"
            )
        ));
        replacements.register(sourceReplacement(workspace, "doc-1", "op-live", List.of("c1"), "task-1"));

        assertions.append(assertion("a-gone", "k-gone", workspace, "bob", "acme", T0, null, T0));
        assertions.recordRetraction(new io.github.lightrag.temporal.AssertionRetraction(
            workspace,
            "a-gone",
            T0,
            new io.github.lightrag.temporal.RetractionAudit(
                "SOURCE_REPLACED", "test", "task-1", "op-gone"
            )
        ));

        assertions.append(assertion("a-manual", "k-manual", workspace, "carol", "acme", T0, null, T0));
        assertions.recordRetraction(new io.github.lightrag.temporal.AssertionRetraction(
            workspace,
            "a-manual",
            T0,
            io.github.lightrag.temporal.RetractionAudit.manual("治理人工撤回")
        ));

        assertThat(assertions.deleteSourceReplacementAuditsBefore(workspace, T1, 10)).isEqualTo(1L);
        assertThat(assertions.findRetraction(workspace, "a-gone")).isEmpty();
        assertThat(assertions.findRetraction(workspace, "a-live")).isPresent();
        assertThat(assertions.findRetraction(workspace, "a-manual")).isPresent();
    }

    @Test
    void sourceReplacementPurgeTerminalBeforeSpansWorkspacesAndKeepsOpenRows() {
        var workspace = newWorkspace();
        var otherWorkspace = newWorkspace();
        var store = stores().sourceReplacementStore();
        store.register(sourceReplacement(workspace, "doc-1", "op-1", List.of("c1"), "task-1"));
        store.markApplied(workspace, "op-1", PURGE_ALL_AT);
        store.register(sourceReplacement(workspace, "doc-1", "op-open", List.of("c2"), "task-1"));
        store.register(sourceReplacement(otherWorkspace, "doc-2", "op-2", List.of("c3"), "task-2"));
        store.markFailed(otherWorkspace, "op-2", PURGE_ALL_AT, "failed");

        assertThat(store.purgeTerminalBefore(PURGE_ALL_CUTOFF, 10)).isEqualTo(2L);
        assertThat(store.find(workspace, "op-1")).isEmpty();
        assertThat(store.find(otherWorkspace, "op-2")).isEmpty();
        assertThat(store.find(workspace, "op-open"))
            .isPresent()
            .hasValueSatisfying(r -> assertThat(r.status()).isEqualTo(ReplacementStatus.REGISTERED));
    }

    @Test
    void sourceReplacementPurgeTerminalBeforeKeepsFailedRowsAtTheirLongerWindow() {
        var workspace = newWorkspace();
        var store = stores().sourceReplacementStore();
        store.register(sourceReplacement(workspace, "doc-1", "op-1", List.of("c1"), "task-1"));
        store.markApplied(workspace, "op-1", PURGE_STATUS_AT);
        store.register(sourceReplacement(workspace, "doc-1", "op-2", List.of("c2"), "task-1"));
        store.markFailed(workspace, "op-2", PURGE_STATUS_AT, "failed");

        assertThat(store.purgeTerminalBefore(
            PURGE_STATUS_CUTOFF, 10, Set.of(ReplacementStatus.APPLIED)
        )).isEqualTo(1L);
        assertThat(store.find(workspace, "op-1")).isEmpty();
        assertThat(store.find(workspace, "op-2")).isPresent();
    }

    @Test
    void sourceReplacementFindRegisteredWorkspacesCoversEveryWorkspace() {
        var registered = newWorkspace();
        var converged = newWorkspace();
        var store = stores().sourceReplacementStore();
        store.register(sourceReplacement(registered, "doc-1", "op-1", List.of("c1"), "task-1"));
        store.register(sourceReplacement(converged, "doc-2", "op-2", List.of("c2"), "task-2"));
        store.markApplied(converged, "op-2", T0);

        assertThat(store.findRegisteredWorkspaces())
            .contains(registered)
            .doesNotContain(converged);
    }

    @Test
    void sourceReplacementAuditPurgeSpansWorkspacesAndKeepsLiveLedger() {
        var workspace = newWorkspace();
        var otherWorkspace = newWorkspace();
        var assertions = stores().assertionStore();
        var replacements = stores().sourceReplacementStore();
        assertions.append(assertion("a-live", "k-live", workspace, "alice", "acme", T0, null, T0));
        assertions.recordRetraction(new io.github.lightrag.temporal.AssertionRetraction(
            workspace,
            "a-live",
            PURGE_AUDIT_AT,
            new io.github.lightrag.temporal.RetractionAudit(
                "SOURCE_REPLACED", "test", "task-1", "op-live"
            )
        ));
        replacements.register(sourceReplacement(workspace, "doc-1", "op-live", List.of("c1"), "task-1"));

        assertions.append(assertion("a-orphan", "k-orphan", otherWorkspace, "bob", "acme", T0, null, T0));
        assertions.recordRetraction(new io.github.lightrag.temporal.AssertionRetraction(
            otherWorkspace,
            "a-orphan",
            PURGE_AUDIT_AT,
            new io.github.lightrag.temporal.RetractionAudit(
                "SOURCE_REPLACED", "test", "task-2", "op-orphan"
            )
        ));

        assertThat(assertions.purgeSourceReplacementAuditsBefore(PURGE_AUDIT_CUTOFF, 10)).isEqualTo(1L);
        assertThat(assertions.findRetraction(otherWorkspace, "a-orphan")).isEmpty();
        assertThat(assertions.findRetraction(workspace, "a-live")).isPresent();
    }

    private static long generationOf(List<ProjectionEvent> claimed, String eventId) {
        return claimed.stream()
            .filter(event -> event.eventId().equals(eventId))
            .findFirst()
            .orElseThrow()
            .leaseGeneration();
    }

    private static String newWorkspace() {
        return "ws-" + UUID.randomUUID().toString().replace("-", "");
    }

    private static RelationAssertion assertion(
        String assertionId,
        String idempotencyKey,
        String workspaceId,
        String subject,
        String object,
        Instant validFrom,
        Instant validTo,
        Instant recordedAt
    ) {
        List<AssertionParticipant> participants = List.of(
            new AssertionParticipant(AssertionParticipant.SUBJECT, subject, 0, "Person"),
            new AssertionParticipant(AssertionParticipant.OBJECT, object, 0, "Company")
        );
        return RelationAssertion.builder()
            .assertionId(assertionId)
            .factId(FactIdentity.factId(workspaceId, RELATION, Directionality.DIRECTED, participants))
            .idempotencyKey(idempotencyKey)
            .workspaceId(workspaceId)
            .relationType(RELATION)
            .directionality(Directionality.DIRECTED)
            .participants(participants)
            .validFrom(validFrom)
            .validTo(validTo)
            .recordedAt(recordedAt)
            .build();
    }

    private static DocumentValidity metadata(String workspaceId, String documentId, String familyId) {
        return new DocumentValidity(
            workspaceId,
            documentId,
            familyId,
            "topic-1",
            DocumentType.POLICY,
            "Title",
            "issuer",
            "CN",
            "no-1",
            "v1",
            T0,
            List.of(),
            TimePrecision.DAY,
            "Asia/Shanghai",
            false,
            io.github.lightrag.temporal.DocumentStatus.DRAFT,
            0,
            null,
            null,
            List.of(),
            null
        );
    }

    private static DocumentLifecycleEvent event(
        String workspaceId,
        String documentId,
        String eventId,
        long sequence,
        DocumentEventType type,
        String effectiveAt,
        String effectiveTo,
        String recordedAt
    ) {
        return new DocumentLifecycleEvent(
            eventId,
            workspaceId,
            documentId,
            sequence,
            "key-" + documentId + "-" + eventId,
            type,
            Instant.parse(effectiveAt),
            effectiveTo == null ? null : Instant.parse(effectiveTo),
            Instant.parse(recordedAt),
            TimePrecision.DAY,
            null,
            null,
            false,
            null,
            List.of(),
            false,
            null,
            null
        );
    }

    private static ProjectionEvent projectionEvent(
        String workspaceId,
        String eventId,
        String edgeId,
        long version
    ) {
        return new ProjectionEvent(
            workspaceId,
            eventId,
            edgeId,
            "assertion-1",
            "fact-1",
            ProjectionEvent.UPSERT,
            "key-" + eventId,
            version,
            version,
            0,
            null,
            0,
            version,
            null,
            false
        );
    }

    private static SourceReplacement sourceReplacement(
        String workspaceId,
        String documentId,
        String operationId,
        List<String> chunkIds,
        String taskId
    ) {
        return SourceReplacement.registered(
            workspaceId,
            operationId,
            documentId,
            chunkIds,
            "REPROCESS",
            "test",
            taskId,
            T0
        );
    }

    private static RelationEdgeProjection projection(
        String workspaceId,
        String edgeId,
        long projectionVersion,
        long sourceWatermark,
        boolean tombstone
    ) {
        return new RelationEdgeProjection(
            edgeId,
            workspaceId,
            RELATION,
            Directionality.DIRECTED,
            "alice",
            "acme",
            List.of(new TimeInterval(T0, null, TimePrecision.DAY)),
            T0,
            null,
            TimeKind.STATE,
            Set.of(TimeKind.STATE),
            TimePrecision.DAY,
            false,
            EdgeStatus.ACTIVE,
            List.of("assertion-1"),
            "ont-v1",
            "contract-1",
            0.9d,
            Map.of(),
            List.of(),
            "alice works for acme",
            "employment",
            1.0d,
            List.of("chunk-1"),
            List.of("doc-1"),
            projectionVersion,
            T3,
            sourceWatermark,
            tombstone,
            false,
            false,
            List.of()
        );
    }

    private static RelationEdgeProjection withAttributes(
        RelationEdgeProjection source,
        Map<String, Object> attributes
    ) {
        return new RelationEdgeProjection(
            source.edgeId(),
            source.workspaceId(),
            source.relationType(),
            source.directionality(),
            source.srcId(),
            source.tgtId(),
            source.validityWindows(),
            source.validFrom(),
            source.validTo(),
            source.primaryTimeKind(),
            source.timeKinds(),
            source.timePrecision(),
            source.timeUnknown(),
            source.status(),
            source.assertionIds(),
            source.ontologyVersion(),
            source.contractHash(),
            source.confidence(),
            attributes,
            source.attributeConflicts(),
            source.description(),
            source.keywords(),
            source.weight(),
            source.sourceChunkIds(),
            source.filePaths(),
            source.projectionVersion(),
            source.updatedAt(),
            source.sourceWatermark(),
            source.tombstone(),
            source.projectionDirty(),
            source.documentScoped(),
            source.documentIds()
        );
    }

    public static record Stores(
        RelationAssertionStore assertionStore,
        DocumentValidityStore validityStore,
        RelationProjectionOutbox outbox,
        RelationProjectionStore projectionStore,
        SourceReplacementStore sourceReplacementStore
    ) {
    }
}
