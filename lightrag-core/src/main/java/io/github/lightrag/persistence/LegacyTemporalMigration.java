package io.github.lightrag.persistence;

import io.github.lightrag.storage.ChunkStore;
import io.github.lightrag.storage.DocumentStore;
import io.github.lightrag.storage.GraphStore;
import io.github.lightrag.storage.SnapshotStore;
import io.github.lightrag.storage.StorageProvider;
import io.github.lightrag.temporal.AssertionStatus;
import io.github.lightrag.temporal.DocumentLifecycleEvent;
import io.github.lightrag.temporal.DocumentValidity;
import io.github.lightrag.temporal.EndReason;
import io.github.lightrag.temporal.ProjectionEvent;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalSnapshot;
import io.github.lightrag.temporal.TemporalStateStore;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.assertion.AssertionLinkStore;
import io.github.lightrag.temporal.projection.EdgeProjector;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Frozen-write migration for workspaces that predate the temporal model.
 *
 * <p>Two calls implement plan §9.6: {@link #prefill} runs before the freeze to shorten the window,
 * and {@link #reconcile} runs against the final legacy snapshot while writes are frozen. Both are
 * idempotent because identity is the legacy relation id and versions are derived from the existing
 * history, never from a change cursor. Re-running reconcile with the same snapshot adds nothing.</p>
 *
 * <p>Content changes append a new assertion version linked to the closed predecessor; removals set
 * the current assertion to {@code RETRACTED} with {@link EndReason#LEGACY_SOURCE_MISSING} instead of
 * deleting history. The workspace temporal state is replaced atomically through
 * {@link TemporalStateStore#restore}, then the outbox is drained to rebuild edge projections.</p>
 */
public final class LegacyTemporalMigration {

    public static final String SUPERSEDE_OP_PREFIX = "legacy-migration:";
    public static final String OUTBOX_PREFIX = "legacy-migration-outbox:";

    private static final String REVIEW_CONTENT_CHANGED = "LEGACY_CONTENT_CHANGED";
    private static final String REVIEW_SOURCE_MISSING = "LEGACY_SOURCE_MISSING";
    private static final String REVIEW_SOURCE_REAPPEARED = "LEGACY_SOURCE_REAPPEARED";

    private LegacyTemporalMigration() {
    }

    public record MigrationReport(
        int insertedAssertions,
        int supersededAssertions,
        int retractedAssertions,
        int unchangedAssertions,
        int documentRecordsAdded,
        List<String> reviewItems
    ) {
        public MigrationReport {
            reviewItems = reviewItems == null ? List.of() : List.copyOf(reviewItems);
        }

        public int totalManagedAssertions() {
            return insertedAssertions + supersededAssertions + retractedAssertions + unchangedAssertions;
        }
    }

    public record Verification(
        boolean consistent,
        int legacyRelations,
        int activeAssertions,
        int retractedAssertions,
        int documentRecords,
        List<String> issues
    ) {
        public Verification {
            issues = issues == null ? List.of() : List.copyOf(issues);
        }

        public void requireConsistent() {
            if (!consistent) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.LEGACY_MIGRATION_INCONSISTENT,
                    "legacy migration verification failed: " + String.join("; ", issues)
                );
            }
        }
    }

    /** M2: backfill before the freeze. Safe to re-run; it is only an accelerator. */
    public static MigrationReport prefill(
        StorageProvider provider,
        String workspaceId,
        SnapshotStore.Snapshot legacySnapshot
    ) {
        return prefill(provider, workspaceId, legacySnapshot, Instant.now());
    }

    public static MigrationReport prefill(
        StorageProvider provider,
        String workspaceId,
        SnapshotStore.Snapshot legacySnapshot,
        Instant now
    ) {
        return apply(provider, workspaceId, legacySnapshot, now);
    }

    /** M3: reconcile the frozen final legacy snapshot against the current temporal state. */
    public static MigrationReport reconcile(
        StorageProvider provider,
        String workspaceId,
        SnapshotStore.Snapshot finalLegacySnapshot
    ) {
        return reconcile(provider, workspaceId, finalLegacySnapshot, Instant.now());
    }

    public static MigrationReport reconcile(
        StorageProvider provider,
        String workspaceId,
        SnapshotStore.Snapshot finalLegacySnapshot,
        Instant now
    ) {
        return apply(provider, workspaceId, finalLegacySnapshot, now);
    }

    private static MigrationReport apply(
        StorageProvider provider,
        String workspaceId,
        SnapshotStore.Snapshot legacySnapshot,
        Instant now
    ) {
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(workspaceId, "workspaceId");
        var snapshot = Objects.requireNonNull(legacySnapshot, "legacySnapshot");
        var migrationTime = Objects.requireNonNull(now, "now");
        var stateStore = provider.temporalStateStore();
        TemporalSnapshot current = stateStore.capture(workspaceId);

        Set<String> chunkIds = new HashSet<>();
        for (ChunkStore.ChunkRecord chunk : snapshot.chunks()) {
            chunkIds.add(chunk.id());
        }

        List<RelationAssertion> assertions = new ArrayList<>(current.assertions());
        Map<String, Integer> indexById = new LinkedHashMap<>();
        for (int index = 0; index < assertions.size(); index++) {
            indexById.put(assertions.get(index).assertionId(), index);
        }
        Map<String, List<RelationAssertion>> historyByIdentity = historyByIdentity(assertions);
        List<AssertionLinkStore.SupersedeLink> links = new ArrayList<>(current.supersedeLinks());
        Set<String> linkedPairs = new HashSet<>();
        for (AssertionLinkStore.SupersedeLink link : links) {
            linkedPairs.add(pairKey(link.previousAssertionId(), link.nextAssertionId()));
        }
        String supersedeOpId = SUPERSEDE_OP_PREFIX + workspaceId + ":" + migrationTime.toEpochMilli();

        int inserted = 0;
        int superseded = 0;
        int unchanged = 0;
        int retracted = 0;
        int documentsAdded = 0;
        List<String> reviewItems = new ArrayList<>();
        Set<String> seenIdentities = new LinkedHashSet<>();
        Set<String> duplicateWarnings = new HashSet<>();

        for (GraphStore.RelationRecord relation : snapshot.relations()) {
            String identity = relation.relationId();
            if (!seenIdentities.add(identity)) {
                duplicateWarnings.add("LEGACY_DUPLICATE_RELATION_ID " + identity);
                continue;
            }
            List<RelationAssertion> history = historyByIdentity.getOrDefault(identity, List.of());
            RelationAssertion active = latestWithStatus(history, AssertionStatus.ACTIVE);
            RelationAssertion latest = latest(history);
            String fingerprint = LegacyTemporalBackfill.fingerprint(relation);
            if (active == null) {
                RelationAssertion.Builder builder = buildVersion(
                    relation, workspaceId, migrationTime, chunkIds, history, fingerprint, latest
                );
                if (latest != null) {
                    builder.supersedesAssertionIds(List.of(latest.assertionId()));
                }
                RelationAssertion created = builder.build();
                assertions.add(created);
                indexById.put(created.assertionId(), assertions.size() - 1);
                historyByIdentity.computeIfAbsent(identity, key -> new ArrayList<>()).add(created);
                inserted++;
                if (latest != null) {
                    addLink(links, linkedPairs, workspaceId, latest.assertionId(), created.assertionId(),
                        migrationTime, REVIEW_SOURCE_REAPPEARED, supersedeOpId);
                    superseded++;
                    reviewItems.add(REVIEW_SOURCE_REAPPEARED + " " + identity);
                }
                continue;
            }
            if (fingerprint.equals(managedFingerprint(active))) {
                unchanged++;
                continue;
            }
            RelationAssertion next = buildVersion(
                relation, workspaceId, migrationTime, chunkIds, history, fingerprint, active
            )
                .supersedesAssertionIds(List.of(active.assertionId()))
                .build();
            assertions.set(indexById.get(active.assertionId()), active.toBuilder()
                .status(AssertionStatus.SUPERSEDED)
                .supersededAt(migrationTime)
                .build());
            assertions.add(next);
            indexById.put(next.assertionId(), assertions.size() - 1);
            historyByIdentity.get(identity).add(next);
            addLink(links, linkedPairs, workspaceId, active.assertionId(), next.assertionId(),
                migrationTime, REVIEW_CONTENT_CHANGED, supersedeOpId);
            superseded++;
            reviewItems.add(REVIEW_CONTENT_CHANGED + " " + identity);
        }

        for (int index = 0; index < assertions.size(); index++) {
            RelationAssertion assertion = assertions.get(index);
            String identity = managedIdentity(assertion);
            if (identity == null || seenIdentities.contains(identity)
                || assertion.status() != AssertionStatus.ACTIVE) {
                continue;
            }
            assertions.set(index, assertion.toBuilder()
                .status(AssertionStatus.RETRACTED)
                .retractedAt(migrationTime)
                .endReason(EndReason.LEGACY_SOURCE_MISSING)
                .build());
            retracted++;
            reviewItems.add(REVIEW_SOURCE_MISSING + " " + identity);
        }

        List<DocumentValidity> validities = new ArrayList<>(current.documentValidities());
        Set<String> knownDocuments = new HashSet<>();
        for (DocumentValidity validity : validities) {
            knownDocuments.add(validity.documentId());
        }
        for (DocumentStore.DocumentRecord document : snapshot.documents()) {
            if (knownDocuments.add(document.id())) {
                validities.add(LegacyTemporalBackfill.validity(document, workspaceId));
                documentsAdded++;
            }
        }

        long watermark = maxWatermark(current);
        List<ProjectionEvent> outbox = new ArrayList<>(preservedOutbox(current.outboxEvents()));
        Map<String, RelationAssertion> activeByIdentity = new LinkedHashMap<>();
        for (RelationAssertion assertion : assertions) {
            String identity = managedIdentity(assertion);
            if (identity != null && assertion.status() == AssertionStatus.ACTIVE) {
                activeByIdentity.putIfAbsent(identity, assertion);
            }
        }
        for (String identity : new TreeMap<>(activeByIdentity).keySet()) {
            RelationAssertion active = activeByIdentity.get(identity);
            if (active.projectedEdgeId() == null) {
                continue;
            }
            watermark++;
            outbox.add(new ProjectionEvent(
                workspaceId,
                OUTBOX_PREFIX + identity,
                active.projectedEdgeId(),
                active.assertionId(),
                active.factId(),
                ProjectionEvent.UPSERT,
                "legacy-migration-upsert:" + identity,
                1L,
                watermark,
                0,
                null,
                0L,
                1L,
                null,
                false
            ));
        }
        Set<String> managedIdentities = new LinkedHashSet<>(historyByIdentity.keySet());
        managedIdentities.removeAll(activeByIdentity.keySet());
        for (String identity : new java.util.TreeSet<>(managedIdentities)) {
            RelationAssertion latest = latest(historyByIdentity.get(identity));
            if (latest == null || latest.projectedEdgeId() == null) {
                continue;
            }
            watermark++;
            outbox.add(new ProjectionEvent(
                workspaceId,
                OUTBOX_PREFIX + identity,
                latest.projectedEdgeId(),
                latest.assertionId(),
                latest.factId(),
                ProjectionEvent.DELETE,
                "legacy-migration-delete:" + identity,
                1L,
                watermark,
                0,
                null,
                0L,
                1L,
                null,
                true
            ));
        }

        stateStore.restore(workspaceId, new TemporalSnapshot(
            assertions,
            links,
            validities,
            current.documentEvents(),
            current.provisionValidities(),
            current.edgeProjections(),
            current.projectionIncidents(),
            outbox
        ));

        reviewItems.addAll(duplicateWarnings);
        return new MigrationReport(
            inserted, superseded, retracted, unchanged, documentsAdded, reviewItems
        );
    }

    /** M4: drains pending projection events until the outbox is empty or only retries remain. */
    public static int drain(
        StorageProvider provider,
        String workspaceId,
        String owner,
        int batchSize
    ) {
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(workspaceId, "workspaceId");
        var projector = new EdgeProjector(
            workspaceId,
            provider.relationAssertionStore(),
            provider.relationProjectionStore(),
            provider.relationProjectionOutbox()
        );
        int processed = 0;
        while (true) {
            var result = projector.projectPending(owner, batchSize, Instant.now());
            processed += result.processed();
            if (result.claimed() == 0 || result.processed() == 0) {
                break;
            }
        }
        return processed;
    }

    /** Post-switch verification: every legacy identity is reconciled one by one. */
    public static Verification verify(
        StorageProvider provider,
        String workspaceId,
        SnapshotStore.Snapshot legacySnapshot
    ) {
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(workspaceId, "workspaceId");
        var snapshot = Objects.requireNonNull(legacySnapshot, "legacySnapshot");
        TemporalSnapshot state = provider.temporalStateStore().capture(workspaceId);
        List<String> issues = new ArrayList<>();
        Map<String, List<RelationAssertion>> history = historyByIdentity(state.assertions());
        Set<String> expected = new LinkedHashSet<>();

        for (GraphStore.RelationRecord relation : snapshot.relations()) {
            String identity = relation.relationId();
            if (!expected.add(identity)) {
                issues.add("duplicate legacy relation id " + identity);
                continue;
            }
            RelationAssertion active = latestWithStatus(history.getOrDefault(identity, List.of()), AssertionStatus.ACTIVE);
            if (active == null) {
                issues.add("missing ACTIVE assertion for " + identity);
                continue;
            }
            String expectedEdgeId = LegacyTemporalBackfill.projectedEdgeId(relation, workspaceId);
            if (!Objects.equals(expectedEdgeId, active.projectedEdgeId())) {
                issues.add("edge id mismatch for " + identity + ": " + active.projectedEdgeId());
            }
            if (!active.timeUnknown()) {
                issues.add("legacy assertion " + identity + " is not time-unknown");
            }
            if (!LegacyTemporalBackfill.fingerprint(relation).equals(managedFingerprint(active))) {
                issues.add("content fingerprint mismatch for " + identity);
            }
        }

        int activeCount = 0;
        int retractedCount = 0;
        Set<String> linkTargets = new HashSet<>();
        for (AssertionLinkStore.SupersedeLink link : state.supersedeLinks()) {
            linkTargets.add(pairKey(link.previousAssertionId(), link.nextAssertionId()));
            if (!state.assertions().stream().anyMatch(a -> a.assertionId().equals(link.previousAssertionId()))
                || !state.assertions().stream().anyMatch(a -> a.assertionId().equals(link.nextAssertionId()))) {
                issues.add("supersede link references a missing assertion: " + link.previousAssertionId());
            }
        }
        for (RelationAssertion assertion : state.assertions()) {
            String identity = managedIdentity(assertion);
            if (identity == null) {
                continue;
            }
            if (assertion.status() == AssertionStatus.ACTIVE) {
                activeCount++;
                if (!expected.contains(identity)) {
                    issues.add("ACTIVE assertion remains for missing legacy relation " + identity);
                }
            } else if (assertion.status() == AssertionStatus.RETRACTED) {
                retractedCount++;
                if (assertion.endReason() != EndReason.LEGACY_SOURCE_MISSING) {
                    issues.add("retracted assertion " + assertion.assertionId()
                        + " lacks LEGACY_SOURCE_MISSING");
                }
            } else if (assertion.status() == AssertionStatus.SUPERSEDED) {
                boolean linked = state.supersedeLinks().stream()
                    .anyMatch(link -> link.previousAssertionId().equals(assertion.assertionId()));
                if (!linked) {
                    issues.add("superseded assertion " + assertion.assertionId() + " has no supersede link");
                }
            }
        }

        Set<String> documents = new HashSet<>();
        for (DocumentValidity validity : state.documentValidities()) {
            documents.add(validity.documentId());
        }
        for (DocumentStore.DocumentRecord document : snapshot.documents()) {
            if (!documents.contains(document.id())) {
                issues.add("missing document validity for " + document.id());
            }
        }

        return new Verification(
            issues.isEmpty(),
            expected.size(),
            activeCount,
            retractedCount,
            documents.size(),
            issues
        );
    }

    private static RelationAssertion.Builder buildVersion(
        GraphStore.RelationRecord relation,
        String workspaceId,
        Instant recordedAt,
        Set<String> chunkIds,
        List<RelationAssertion> history,
        String fingerprint,
        RelationAssertion predecessor
    ) {
        int version = history.stream().mapToInt(RelationAssertion::versionNo).max().orElse(0) + 1;
        String assertionId = version == 1
            ? relation.relationId()
            : relation.relationId() + "#v" + version;
        return LegacyTemporalBackfill.assertion(relation, workspaceId, recordedAt, chunkIds)
            .toBuilder()
            .assertionId(assertionId)
            .factId(predecessor == null ? relation.relationId() : predecessor.factId())
            .versionNo(version)
            .idempotencyKey(
                LegacyTemporalBackfill.LEGACY_RELATION_PREFIX + relation.relationId()
                    + ":v" + version + ":" + fingerprint.substring(0, 12)
            );
    }

    private static void addLink(
        List<AssertionLinkStore.SupersedeLink> links,
        Set<String> linkedPairs,
        String workspaceId,
        String previousAssertionId,
        String nextAssertionId,
        Instant at,
        String reason,
        String supersedeOpId
    ) {
        if (!linkedPairs.add(pairKey(previousAssertionId, nextAssertionId))) {
            return;
        }
        links.add(new AssertionLinkStore.SupersedeLink(
            workspaceId,
            previousAssertionId,
            nextAssertionId,
            at,
            reason,
            supersedeOpId
        ));
    }

    private static Map<String, List<RelationAssertion>> historyByIdentity(List<RelationAssertion> assertions) {
        Map<String, List<RelationAssertion>> history = new LinkedHashMap<>();
        for (RelationAssertion assertion : assertions) {
            String identity = managedIdentity(assertion);
            if (identity != null) {
                history.computeIfAbsent(identity, key -> new ArrayList<>()).add(assertion);
            }
        }
        return history;
    }

    private static String managedIdentity(RelationAssertion assertion) {
        Object value = assertion.attributes().get(LegacyTemporalBackfill.LEGACY_RELATION_ID);
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    private static String managedFingerprint(RelationAssertion assertion) {
        Object value = assertion.attributes().get(LegacyTemporalBackfill.LEGACY_CONTENT_HASH);
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    private static RelationAssertion latest(List<RelationAssertion> history) {
        return history.stream()
            .max(java.util.Comparator.comparingInt(RelationAssertion::versionNo))
            .orElse(null);
    }

    private static RelationAssertion latestWithStatus(
        List<RelationAssertion> history,
        AssertionStatus status
    ) {
        return history.stream()
            .filter(assertion -> assertion.status() == status)
            .max(java.util.Comparator.comparingInt(RelationAssertion::versionNo))
            .orElse(null);
    }

    private static List<ProjectionEvent> preservedOutbox(List<ProjectionEvent> events) {
        return events.stream()
            .filter(event -> !event.eventId().startsWith(OUTBOX_PREFIX))
            .toList();
    }

    private static long maxWatermark(TemporalSnapshot state) {
        long max = state.outboxHighWatermark();
        for (var projection : state.edgeProjections()) {
            max = Math.max(max, projection.projectionVersion());
            max = Math.max(max, projection.sourceWatermark());
        }
        return max;
    }

    private static String pairKey(String previous, String next) {
        return previous + "\u0000" + next;
    }
}
