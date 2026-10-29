package io.github.lightrag.temporal.assertion;

import io.github.lightrag.temporal.AssertionCursor;
import io.github.lightrag.temporal.AssertionPage;
import io.github.lightrag.temporal.AssertionParticipant;
import io.github.lightrag.temporal.AssertionQuery;
import io.github.lightrag.temporal.AssertionStatus;
import io.github.lightrag.temporal.Direction;
import io.github.lightrag.temporal.EndReason;
import io.github.lightrag.temporal.FactBinding;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationAssertionStore;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimeKind;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Reference in-memory implementation used by deterministic tests. One {@link ReentrantLock} guards
 * every write and every read snapshot; it is not intended as a production store.
 *
 * <p>Transaction visibility follows {@code recordedAt <= k && (supersededAt == null || supersededAt > k)
 * && (retractedAt == null || retractedAt > k)} with {@code k = knownAsOf ?? now}. Chain heads are derived
 * from supersede links only, never from {@code versionNo}.
 */
public final class InMemoryRelationAssertionStore implements RelationAssertionStore, AssertionLinkStore {

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, TreeMap<String, RelationAssertion>> assertionsByWorkspace = new HashMap<>();
    private final Map<String, Map<String, String>> idempotencyByWorkspace = new HashMap<>();
    private final Map<String, Map<String, SupersedeLink>> linksByWorkspace = new HashMap<>();
    private final Map<String, Map<String, io.github.lightrag.temporal.AssertionRetraction>> retractionsByWorkspace =
        new HashMap<>();

    @Override
    public RelationAssertion append(RelationAssertion assertion) {
        Objects.requireNonNull(assertion, "assertion");
        lock.lock();
        try {
            TreeMap<String, RelationAssertion> workspace = workspaceForWrite(assertion.workspaceId());
            Map<String, String> idempotency = idempotencyByWorkspace.computeIfAbsent(
                assertion.workspaceId(),
                key -> new HashMap<>()
            );
            String duplicateId = idempotency.get(assertion.idempotencyKey());
            if (duplicateId != null) {
                RelationAssertion existing = workspace.get(duplicateId);
                if (existing != null) {
                    return existing;
                }
            }
            if (workspace.containsKey(assertion.assertionId())) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.CORRECTION_SCOPE_MISMATCH,
                    "assertionId already exists in workspace: " + assertion.assertionId()
                );
            }
            List<String> predecessors = distinctIds(assertion.supersedesAssertionIds());
            if (predecessors.contains(assertion.assertionId())) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.CORRECTION_CYCLE,
                    "assertion must not supersede itself: " + assertion.assertionId()
                );
            }
            for (String predecessorId : predecessors) {
                RelationAssertion predecessor = workspace.get(predecessorId);
                if (predecessor == null) {
                    throw new TemporalValidationException(
                        TemporalDiagnostics.CORRECTION_TARGET_MISSING,
                        "predecessor not found in workspace: " + predecessorId
                    );
                }
                if (!predecessor.factId().equals(assertion.factId())) {
                    throw new TemporalValidationException(
                        TemporalDiagnostics.CORRECTION_SCOPE_MISMATCH,
                        "predecessor " + predecessorId + " belongs to a different fact"
                    );
                }
                if (reaches(assertion.workspaceId(), assertion.assertionId(), predecessorId)) {
                    throw new TemporalValidationException(
                        TemporalDiagnostics.CORRECTION_CYCLE,
                        "supersede link would create a cycle through " + predecessorId
                    );
                }
            }
            RelationAssertion stored = assertion.toBuilder()
                .versionNo(nextVersion(workspace, assertion.factId()))
                .build();
            workspace.put(stored.assertionId(), stored);
            idempotency.put(stored.idempotencyKey(), stored.assertionId());
            for (String predecessorId : predecessors) {
                SupersedeLink link = new SupersedeLink(
                    stored.workspaceId(),
                    predecessorId,
                    stored.assertionId(),
                    stored.recordedAt(),
                    supersedeReason(stored),
                    supersedeOpId(stored.assertionId(), predecessorId)
                );
                recordLink(link);
                applySupersede(workspace, predecessorId, stored.recordedAt());
            }
            return stored;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<RelationAssertion> find(String workspaceId, String assertionId) {
        lock.lock();
        try {
            TreeMap<String, RelationAssertion> workspace = assertionsByWorkspace.get(workspaceId);
            return workspace == null ? Optional.empty() : Optional.ofNullable(workspace.get(assertionId));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public AssertionPage findByFact(
        String workspaceId,
        String factId,
        AssertionQuery query,
        AssertionCursor cursor,
        int limit
    ) {
        lock.lock();
        try {
            Instant knownAsOf = knownInstant(query);
            List<RelationAssertion> matches = new ArrayList<>();
            for (RelationAssertion assertion : workspaceSnapshot(workspaceId)) {
                if (!assertion.factId().equals(factId) || !matches(assertion, query, knownAsOf)) {
                    continue;
                }
                matches.add(assertion);
            }
            return page(matches, cursor, limit);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public AssertionPage findByEdge(
        String workspaceId,
        String edgeId,
        AssertionQuery query,
        AssertionCursor cursor,
        int limit
    ) {
        lock.lock();
        try {
            Instant knownAsOf = knownInstant(query);
            List<RelationAssertion> matches = new ArrayList<>();
            for (RelationAssertion assertion : workspaceSnapshot(workspaceId)) {
                if (edgeId == null || !edgeId.equals(assertion.projectedEdgeId())) {
                    continue;
                }
                if (!matches(assertion, query, knownAsOf)) {
                    continue;
                }
                matches.add(assertion);
            }
            return page(matches, cursor, limit);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public AssertionPage findAdjacent(
        String workspaceId,
        String entityId,
        Direction direction,
        String relationType,
        AssertionQuery query,
        AssertionCursor cursor,
        int limit
    ) {
        lock.lock();
        try {
            Instant knownAsOf = knownInstant(query);
            Direction effectiveDirection = direction == null ? Direction.BOTH : direction;
            List<RelationAssertion> matches = new ArrayList<>();
            for (RelationAssertion assertion : workspaceSnapshot(workspaceId)) {
                if (!adjacent(assertion, entityId, effectiveDirection)) {
                    continue;
                }
                if (relationType != null && !relationType.strip().equalsIgnoreCase(assertion.relationType())) {
                    continue;
                }
                if (!matches(assertion, query, knownAsOf)) {
                    continue;
                }
                matches.add(assertion);
            }
            return page(matches, cursor, limit);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public AssertionPage findAll(String workspaceId, AssertionQuery query, AssertionCursor cursor, int limit) {
        lock.lock();
        try {
            Instant knownAsOf = knownInstant(query);
            List<RelationAssertion> matches = new ArrayList<>();
            for (RelationAssertion assertion : workspaceSnapshot(workspaceId)) {
                if (matches(assertion, query, knownAsOf)) {
                    matches.add(assertion);
                }
            }
            return page(matches, cursor, limit);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<RelationAssertion> exportAll(String workspaceId) {
        lock.lock();
        try {
            return List.copyOf(workspaceSnapshot(workspaceId));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void replaceAll(String workspaceId, List<RelationAssertion> assertions) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(assertions, "assertions");
        lock.lock();
        try {
            TreeMap<String, RelationAssertion> workspace = new TreeMap<>();
            Map<String, String> idempotency = new HashMap<>();
            for (RelationAssertion assertion : assertions) {
                if (!workspaceId.equals(assertion.workspaceId())) {
                    throw new TemporalValidationException(
                        TemporalDiagnostics.CORRECTION_SCOPE_MISMATCH,
                        "assertion " + assertion.assertionId() + " belongs to workspace "
                            + assertion.workspaceId() + " instead of " + workspaceId
                    );
                }
                if (workspace.putIfAbsent(assertion.assertionId(), assertion) != null) {
                    throw new TemporalValidationException(
                        TemporalDiagnostics.CORRECTION_SCOPE_MISMATCH,
                        "duplicate assertionId in snapshot: " + assertion.assertionId()
                    );
                }
                idempotency.put(assertion.idempotencyKey(), assertion.assertionId());
            }
            assertionsByWorkspace.put(workspaceId, workspace);
            idempotencyByWorkspace.put(workspaceId, idempotency);
            linksByWorkspace.remove(workspaceId);
            // The audit describes the retractions of the replaced history; keeping it would let the
            // store claim a retraction the restored state does not carry.
            retractionsByWorkspace.remove(workspaceId);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<FactBinding> findActiveFacts(
        String workspaceId,
        String relationType,
        Map<String, String> keyRoles,
        TimeInterval overlap,
        Instant knownAsOf
    ) {
        lock.lock();
        try {
            Instant knownAt = knownAsOf == null ? Instant.now() : knownAsOf;
            Map<String, String> requested = normalizeKeyRoles(keyRoles);
            Map<String, List<RelationAssertion>> groups = new LinkedHashMap<>();
            for (RelationAssertion assertion : workspaceSnapshot(workspaceId)) {
                if (!assertion.relationType().equalsIgnoreCase(relationType)) {
                    continue;
                }
                if (!visibleAt(assertion, knownAt)) {
                    continue;
                }
                Map<String, String> values = keyRoleValues(assertion, requested);
                if (values == null || !keyValuesMatch(values, requested)) {
                    continue;
                }
                if (overlap != null && !overlapsWindow(assertion, overlap)) {
                    continue;
                }
                groups.computeIfAbsent(assertion.factId(), key -> new ArrayList<>()).add(assertion);
            }
            List<FactBinding> facts = new ArrayList<>(groups.size());
            for (Map.Entry<String, List<RelationAssertion>> group : groups.entrySet()) {
                List<RelationAssertion> versions = group.getValue();
                List<TimeInterval> windows = new ArrayList<>();
                List<String> assertionIds = new ArrayList<>(versions.size());
                for (RelationAssertion version : versions) {
                    assertionIds.add(version.assertionId());
                    if (!version.timeUnknown()
                        && version.timeKind() != TimeKind.TIMELESS
                        && version.validFrom() != null) {
                        windows.add(new TimeInterval(version.validFrom(), version.validTo(), version.timePrecision()));
                    }
                }
                Map<String, String> values = keyRoleValues(versions.get(0), requested);
                facts.add(new FactBinding(group.getKey(), values, windows, assertionIds));
            }
            facts.sort((left, right) -> left.factGroupId().compareTo(right.factGroupId()));
            return List.copyOf(facts);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the versions of one fact that are not targeted by a supersede link effective at
     * {@code knownAsOf}. Multiple heads are expected for concurrent evidence or split windows.
     */
    public List<RelationAssertion> chainHeads(
        String workspaceId,
        String factId,
        Instant knownAsOf,
        boolean includeSuperseded
    ) {
        lock.lock();
        try {
            Instant knownAt = knownAsOf == null ? Instant.now() : knownAsOf;
            Map<String, Instant> earliestLinkInto = new HashMap<>();
            for (SupersedeLink link : links(workspaceId)) {
                earliestLinkInto.merge(link.previousAssertionId(), link.linkedAt(), InMemoryRelationAssertionStore::earlier);
            }
            List<RelationAssertion> heads = new ArrayList<>();
            for (RelationAssertion assertion : workspaceSnapshot(workspaceId)) {
                if (!assertion.factId().equals(factId)) {
                    continue;
                }
                boolean known = !assertion.recordedAt().isAfter(knownAt);
                if (!known || (!includeSuperseded && !visibleAt(assertion, knownAt))) {
                    continue;
                }
                Instant linkedAt = earliestLinkInto.get(assertion.assertionId());
                if (linkedAt != null && !linkedAt.isAfter(knownAt)) {
                    continue;
                }
                heads.add(assertion);
            }
            return List.copyOf(heads);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void linkSupersede(
        String workspaceId,
        String supersedeOpId,
        String previousAssertionId,
        String nextAssertionId,
        Instant at,
        String reason
    ) {
        Objects.requireNonNull(at, "at");
        lock.lock();
        try {
            TreeMap<String, RelationAssertion> workspace = assertionsByWorkspace.get(workspaceId);
            RelationAssertion previous = workspace == null ? null : workspace.get(previousAssertionId);
            RelationAssertion next = workspace == null ? null : workspace.get(nextAssertionId);
            requireValidLink(workspaceId, previous, next, previousAssertionId, nextAssertionId);
            Map<String, SupersedeLink> existing = linksByWorkspace.get(workspaceId);
            if (existing != null && existing.containsKey(pairKey(previousAssertionId, nextAssertionId))) {
                return;
            }
            String opId = supersedeOpId == null || supersedeOpId.isBlank()
                ? supersedeOpId(nextAssertionId, previousAssertionId)
                : supersedeOpId.strip();
            recordLink(new SupersedeLink(workspaceId, previousAssertionId, nextAssertionId, at, reason, opId));
            if (!next.supersedesAssertionIds().contains(previousAssertionId)) {
                List<String> supersedes = new ArrayList<>(next.supersedesAssertionIds());
                supersedes.add(previousAssertionId);
                workspace.put(nextAssertionId, next.toBuilder().supersedesAssertionIds(supersedes).build());
            }
            applySupersede(workspace, previousAssertionId, at);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void markRetracted(String workspaceId, String assertionId, Instant at, String reason) {
        markRetracted(workspaceId, assertionId, at, io.github.lightrag.temporal.RetractionAudit.manual(reason));
    }

    @Override
    public void markRetracted(
        String workspaceId,
        String assertionId,
        Instant at,
        io.github.lightrag.temporal.RetractionAudit audit
    ) {
        Objects.requireNonNull(at, "at");
        var effective = Objects.requireNonNull(audit, "audit");
        lock.lock();
        try {
            TreeMap<String, RelationAssertion> workspace = assertionsByWorkspace.get(workspaceId);
            RelationAssertion current = workspace == null ? null : workspace.get(assertionId);
            if (current == null) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.CORRECTION_TARGET_MISSING,
                    "assertion not found in workspace: " + assertionId
                );
            }
            if (current.status() != AssertionStatus.ACTIVE) {
                // First terminal state wins; the rejected call must not add an audit row.
                return;
            }
            RelationAssertion retracted = current.toBuilder()
                .status(AssertionStatus.RETRACTED)
                .retractedAt(at)
                .endReason(EndReason.RETRACTION)
                .build();
            workspace.put(assertionId, retracted);
            retractionsByWorkspace
                .computeIfAbsent(workspaceId, ignored -> new HashMap<>())
                .put(assertionId, new io.github.lightrag.temporal.AssertionRetraction(
                    workspaceId, assertionId, at, effective
                ));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public java.util.Optional<io.github.lightrag.temporal.AssertionRetraction> findRetraction(
        String workspaceId,
        String assertionId
    ) {
        lock.lock();
        try {
            var workspace = retractionsByWorkspace.get(workspaceId);
            return workspace == null
                ? java.util.Optional.empty()
                : java.util.Optional.ofNullable(workspace.get(assertionId));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void record(SupersedeLink link) {
        Objects.requireNonNull(link, "link");
        lock.lock();
        try {
            TreeMap<String, RelationAssertion> workspace = assertionsByWorkspace.get(link.workspaceId());
            RelationAssertion previous = workspace == null ? null : workspace.get(link.previousAssertionId());
            RelationAssertion next = workspace == null ? null : workspace.get(link.nextAssertionId());
            requireValidLink(
                link.workspaceId(), previous, next, link.previousAssertionId(), link.nextAssertionId()
            );
            recordLink(link);
        } finally {
            lock.unlock();
        }
    }

    private void requireValidLink(
        String workspaceId,
        RelationAssertion previous,
        RelationAssertion next,
        String previousAssertionId,
        String nextAssertionId
    ) {
        if (previous == null || next == null) {
            throw new TemporalValidationException(
                TemporalDiagnostics.CORRECTION_TARGET_MISSING,
                "supersede link endpoints must exist in workspace " + workspaceId
            );
        }
        if (previous.assertionId().equals(next.assertionId())) {
            throw new TemporalValidationException(
                TemporalDiagnostics.CORRECTION_CYCLE,
                "assertion must not supersede itself: " + previousAssertionId
            );
        }
        if (!previous.factId().equals(next.factId())) {
            throw new TemporalValidationException(
                TemporalDiagnostics.CORRECTION_SCOPE_MISMATCH,
                "supersede link must stay within one fact"
            );
        }
        if (reaches(workspaceId, nextAssertionId, previousAssertionId)) {
            throw new TemporalValidationException(
                TemporalDiagnostics.CORRECTION_CYCLE,
                "supersede link would create a cycle through " + previousAssertionId
            );
        }
    }

    @Override
    public boolean isLinked(String workspaceId, String previousAssertionId, String nextAssertionId) {
        lock.lock();
        try {
            Map<String, SupersedeLink> links = linksByWorkspace.get(workspaceId);
            return links != null && links.containsKey(pairKey(previousAssertionId, nextAssertionId));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<SupersedeLink> linksInto(String workspaceId, String previousAssertionId) {
        lock.lock();
        try {
            List<SupersedeLink> result = new ArrayList<>();
            for (SupersedeLink link : links(workspaceId)) {
                if (link.previousAssertionId().equals(previousAssertionId)) {
                    result.add(link);
                }
            }
            result.sort((left, right) -> {
                int byTime = left.linkedAt().compareTo(right.linkedAt());
                return byTime != 0 ? byTime : left.nextAssertionId().compareTo(right.nextAssertionId());
            });
            return List.copyOf(result);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<SupersedeLink> linksOutOf(String workspaceId, String nextAssertionId) {
        lock.lock();
        try {
            List<SupersedeLink> result = new ArrayList<>();
            for (SupersedeLink link : links(workspaceId)) {
                if (link.nextAssertionId().equals(nextAssertionId)) {
                    result.add(link);
                }
            }
            result.sort((left, right) -> left.previousAssertionId().compareTo(right.previousAssertionId()));
            return List.copyOf(result);
        } finally {
            lock.unlock();
        }
    }

    private TreeMap<String, RelationAssertion> workspaceForWrite(String workspaceId) {
        return assertionsByWorkspace.computeIfAbsent(workspaceId, key -> new TreeMap<>());
    }

    private List<RelationAssertion> workspaceSnapshot(String workspaceId) {
        TreeMap<String, RelationAssertion> workspace = assertionsByWorkspace.get(workspaceId);
        return workspace == null ? List.of() : List.copyOf(workspace.values());
    }

    @Override
    public List<SupersedeLink> links(String workspaceId) {
        lock.lock();
        try {
            Map<String, SupersedeLink> links = linksByWorkspace.get(workspaceId);
            return links == null ? List.of() : List.copyOf(links.values());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void replaceLinks(String workspaceId, List<SupersedeLink> links) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(links, "links");
        lock.lock();
        try {
            linksByWorkspace.remove(workspaceId);
            for (SupersedeLink link : links) {
                if (!workspaceId.equals(link.workspaceId())) {
                    throw new TemporalValidationException(
                        TemporalDiagnostics.CORRECTION_SCOPE_MISMATCH,
                        "supersede link belongs to workspace " + link.workspaceId()
                            + " instead of " + workspaceId
                    );
                }
                TreeMap<String, RelationAssertion> workspace = assertionsByWorkspace.get(workspaceId);
                RelationAssertion previous = workspace == null ? null : workspace.get(link.previousAssertionId());
                RelationAssertion next = workspace == null ? null : workspace.get(link.nextAssertionId());
                requireValidLink(
                    workspaceId,
                    previous,
                    next,
                    link.previousAssertionId(),
                    link.nextAssertionId()
                );
                recordLink(link);
            }
        } finally {
            lock.unlock();
        }
    }

    private void recordLink(SupersedeLink link) {
        linksByWorkspace
            .computeIfAbsent(link.workspaceId(), key -> new LinkedHashMap<>())
            .putIfAbsent(pairKey(link.previousAssertionId(), link.nextAssertionId()), link);
    }

    private static void applySupersede(
        TreeMap<String, RelationAssertion> workspace,
        String assertionId,
        Instant at
    ) {
        RelationAssertion current = workspace.get(assertionId);
        if (current == null || current.status() == AssertionStatus.RETRACTED) {
            return;
        }
        Instant supersededAt = current.supersededAt();
        if (supersededAt != null && !at.isBefore(supersededAt)) {
            return;
        }
        workspace.put(assertionId, current.toBuilder()
            .status(AssertionStatus.SUPERSEDED)
            .supersededAt(at)
            .build());
    }

    private static int nextVersion(TreeMap<String, RelationAssertion> workspace, String factId) {
        int max = 0;
        for (RelationAssertion existing : workspace.values()) {
            if (existing.factId().equals(factId)) {
                max = Math.max(max, existing.versionNo());
            }
        }
        return max + 1;
    }

    private static List<String> distinctIds(List<String> ids) {
        List<String> distinct = new ArrayList<>();
        for (String id : ids) {
            if (id != null && !distinct.contains(id)) {
                distinct.add(id.strip());
            }
        }
        return distinct;
    }

    private static String supersedeReason(RelationAssertion successor) {
        return successor.endReason() == null ? "CORRECTION" : successor.endReason().name();
    }

    private static String supersedeOpId(String nextAssertionId, String previousAssertionId) {
        return FactIdentity.sha256(previousAssertionId + "|" + nextAssertionId);
    }

    private static String pairKey(String previousAssertionId, String nextAssertionId) {
        return previousAssertionId + '\u0000' + nextAssertionId;
    }

    private boolean reaches(String workspaceId, String from, String to) {
        Map<String, SupersedeLink> links = linksByWorkspace.get(workspaceId);
        if (links == null) {
            return false;
        }
        Deque<String> pending = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        pending.add(from);
        while (!pending.isEmpty()) {
            String current = pending.poll();
            if (!seen.add(current)) {
                continue;
            }
            for (SupersedeLink link : links.values()) {
                if (!link.previousAssertionId().equals(current)) {
                    continue;
                }
                if (link.nextAssertionId().equals(to)) {
                    return true;
                }
                pending.add(link.nextAssertionId());
            }
        }
        return false;
    }

    private static boolean visibleAt(RelationAssertion assertion, Instant knownAsOf) {
        if (assertion.recordedAt().isAfter(knownAsOf)) {
            return false;
        }
        if (assertion.supersededAt() != null && !assertion.supersededAt().isAfter(knownAsOf)) {
            return false;
        }
        return assertion.retractedAt() == null || assertion.retractedAt().isAfter(knownAsOf);
    }

    private static Instant knownInstant(AssertionQuery query) {
        if (query == null || query.knownAsOf() == null) {
            return Instant.now();
        }
        return query.knownAsOf();
    }

    private static boolean matches(RelationAssertion assertion, AssertionQuery query, Instant knownAsOf) {
        AssertionQuery effective = query == null ? AssertionQuery.current() : query;
        if (effective.includeSuperseded()) {
            if (assertion.recordedAt().isAfter(knownAsOf)) {
                return false;
            }
        } else if (!visibleAt(assertion, knownAsOf)) {
            return false;
        }
        if (effective.relationType() != null && !effective.relationType().equalsIgnoreCase(assertion.relationType())) {
            return false;
        }
        if (!effective.edgeIds().isEmpty()
            && (assertion.projectedEdgeId() == null || !effective.edgeIds().contains(assertion.projectedEdgeId()))) {
            return false;
        }
        if (effective.validFrom() != null
            && effective.validTo() != null
            && !assertion.overlapsValidRange(effective.validFrom(), effective.validTo())) {
            return false;
        }
        return true;
    }

    private static boolean adjacent(RelationAssertion assertion, String entityId, Direction direction) {
        if (entityId == null) {
            return false;
        }
        String needle = entityId.strip();
        boolean subject = needle.equalsIgnoreCase(assertion.subject().entityId());
        boolean object = needle.equalsIgnoreCase(assertion.object().entityId());
        if (direction != null && direction != Direction.BOTH && assertion.directionality().isSymmetric()) {
            // Symmetric predicates have no meaningful orientation; either endpoint satisfies IN and OUT.
            return subject || object;
        }
        return switch (direction == null ? Direction.BOTH : direction) {
            case OUT -> subject;
            case IN -> object;
            case BOTH -> subject || object;
        };
    }

    private static Map<String, String> normalizeKeyRoles(Map<String, String> keyRoles) {
        Map<String, String> normalized = new LinkedHashMap<>();
        if (keyRoles == null) {
            return normalized;
        }
        for (Map.Entry<String, String> entry : keyRoles.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank()) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.ASSERTION_PARTICIPANT_INVALID,
                    "key role must not be blank"
                );
            }
            normalized.put(entry.getKey().strip().toUpperCase(Locale.ROOT), canonical(entry.getValue()));
        }
        return normalized;
    }

    private static Map<String, String> keyRoleValues(RelationAssertion assertion, Map<String, String> requested) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String role : requested.keySet()) {
            AssertionParticipant single = singleParticipant(assertion, role);
            if (single == null) {
                return null;
            }
            values.put(role, canonical(single.entityId()));
        }
        return values;
    }

    private static AssertionParticipant singleParticipant(RelationAssertion assertion, String role) {
        AssertionParticipant found = null;
        for (AssertionParticipant participant : assertion.participants()) {
            if (participant.role().equalsIgnoreCase(role)) {
                if (found != null) {
                    return null;
                }
                found = participant;
            }
        }
        return found;
    }

    private static boolean keyValuesMatch(Map<String, String> values, Map<String, String> requested) {
        for (Map.Entry<String, String> entry : requested.entrySet()) {
            if (entry.getValue() != null && !entry.getValue().equals(values.get(entry.getKey()))) {
                return false;
            }
        }
        return true;
    }

    private static boolean overlapsWindow(RelationAssertion assertion, TimeInterval window) {
        if (assertion.timeUnknown()) {
            return true;
        }
        if (assertion.timeKind() == TimeKind.TIMELESS || assertion.validFrom() == null) {
            return false;
        }
        if (window.to() != null && !assertion.validFrom().isBefore(window.to())) {
            return false;
        }
        return assertion.validTo() == null || assertion.validTo().isAfter(window.from());
    }

    private static AssertionPage page(List<RelationAssertion> sortedMatches, AssertionCursor cursor, int limit) {
        String after = cursor == null ? null : cursor.value();
        int effectiveLimit = Math.max(limit, 0);
        List<RelationAssertion> remaining = new ArrayList<>();
        for (RelationAssertion assertion : sortedMatches) {
            if (after != null && assertion.assertionId().compareTo(after) <= 0) {
                continue;
            }
            remaining.add(assertion);
        }
        List<RelationAssertion> items = remaining.size() <= effectiveLimit
            ? remaining
            : new ArrayList<>(remaining.subList(0, effectiveLimit));
        boolean hasMore = remaining.size() > items.size();
        String nextCursor = hasMore && !items.isEmpty()
            ? items.get(items.size() - 1).assertionId()
            : null;
        return new AssertionPage(items, nextCursor, hasMore, sortedMatches.size());
    }

    private static Instant earlier(Instant left, Instant right) {
        return left.isBefore(right) ? left : right;
    }

    private static String canonical(String value) {
        return value == null ? null : value.strip().toLowerCase(Locale.ROOT);
    }
}
