package io.github.lightrag.temporal;

import io.github.lightrag.temporal.assertion.AssertionLinkStore;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Workspace-scoped temporal state carried by snapshot schema v3 and content export v2.
 *
 * <p>Lists are immutable copies sorted by stable identity so two captures of the same state
 * serialize to the same bytes. Materialized windows are included because stores that treat the
 * lifecycle event stream as authoritative rebuild them from the exported events on restore.
 */
public record TemporalSnapshot(
    List<RelationAssertion> assertions,
    List<AssertionLinkStore.SupersedeLink> supersedeLinks,
    List<DocumentValidity> documentValidities,
    List<DocumentLifecycleEvent> documentEvents,
    List<DocumentProvisionValidity> provisionValidities,
    List<RelationEdgeProjection> edgeProjections,
    /**
     * Incident registry entries, independent of live projections: an incident outlives the payload
     * it quarantined (tombstones, clean rebuilds, never-materialized edges).
     */
    List<ProjectionIncident> projectionIncidents,
    List<ProjectionEvent> outboxEvents
) {
    /** Convenience constructor for callers that carry no incident state. */
    public TemporalSnapshot(
        List<RelationAssertion> assertions,
        List<AssertionLinkStore.SupersedeLink> supersedeLinks,
        List<DocumentValidity> documentValidities,
        List<DocumentLifecycleEvent> documentEvents,
        List<DocumentProvisionValidity> provisionValidities,
        List<RelationEdgeProjection> edgeProjections,
        List<ProjectionEvent> outboxEvents
    ) {
        this(
            assertions,
            supersedeLinks,
            documentValidities,
            documentEvents,
            provisionValidities,
            edgeProjections,
            List.of(),
            outboxEvents
        );
    }

    public TemporalSnapshot {
        assertions = sorted(assertions, Comparator
            .comparing(RelationAssertion::factId)
            .thenComparingInt(RelationAssertion::versionNo)
            .thenComparing(RelationAssertion::assertionId));
        supersedeLinks = sorted(supersedeLinks, Comparator
            .comparing(AssertionLinkStore.SupersedeLink::previousAssertionId)
            .thenComparing(AssertionLinkStore.SupersedeLink::nextAssertionId));
        documentValidities = sorted(documentValidities, Comparator.comparing(DocumentValidity::documentId));
        documentEvents = sorted(documentEvents, Comparator
            .comparing(DocumentLifecycleEvent::documentId)
            .thenComparingLong(DocumentLifecycleEvent::sequence)
            .thenComparing(DocumentLifecycleEvent::eventId));
        provisionValidities = sorted(provisionValidities, Comparator
            .comparing(DocumentProvisionValidity::documentId)
            .thenComparing(DocumentProvisionValidity::provisionId));
        edgeProjections = sorted(edgeProjections, Comparator.comparing(RelationEdgeProjection::edgeId));
        projectionIncidents = sorted(projectionIncidents, Comparator
            .comparing(ProjectionIncident::workspaceId)
            .thenComparing(ProjectionIncident::edgeId));
        outboxEvents = sorted(outboxEvents, Comparator.comparing(ProjectionEvent::eventId));
    }

    public static TemporalSnapshot empty() {
        return new TemporalSnapshot(
            List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of()
        );
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isEmpty() {
        return assertions.isEmpty()
            && supersedeLinks.isEmpty()
            && documentValidities.isEmpty()
            && documentEvents.isEmpty()
            && provisionValidities.isEmpty()
            && edgeProjections.isEmpty()
            && projectionIncidents.isEmpty()
            && outboxEvents.isEmpty();
    }

    /** Highest {@code recordedAt} observed in the lifecycle event stream, in epoch millis. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public long documentEventHighWatermark() {
        return documentEvents.stream()
            .map(DocumentLifecycleEvent::recordedAt)
            .filter(Objects::nonNull)
            .mapToLong(java.time.Instant::toEpochMilli)
            .max()
            .orElse(0L);
    }

    /** Highest source watermark observed in the outbox. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public long outboxHighWatermark() {
        return outboxEvents.stream().mapToLong(ProjectionEvent::sourceWatermark).max().orElse(0L);
    }

    /**
     * Every incident the snapshot implies. Payloads restored from snapshots written before the
     * registry existed (or from content exports) carry the dirty flag without an incident entry;
     * deriving them here keeps those projections quarantined instead of letting restore clear a
     * protection the captured payload still requires.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public List<ProjectionIncident> effectiveProjectionIncidents() {
        Map<String, ProjectionIncident> merged = new LinkedHashMap<>();
        for (RelationEdgeProjection projection : edgeProjections) {
            if (projection.projectionDirty()) {
                merged.put(projection.edgeId(), ProjectionIncident.from(projection));
            }
        }
        for (ProjectionIncident incident : projectionIncidents) {
            merged.merge(incident.edgeId(), incident, ProjectionIncident::stricter);
        }
        return sorted(
            List.copyOf(merged.values()),
            Comparator.comparing(ProjectionIncident::workspaceId)
                .thenComparing(ProjectionIncident::edgeId)
        );
    }

    private static <T> List<T> sorted(List<T> values, Comparator<T> comparator) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        return values.stream().sorted(comparator).toList();
    }
}
