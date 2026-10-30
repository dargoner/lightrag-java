package io.github.lightrag.temporal.assertion;

import io.github.lightrag.temporal.ReplacementStatus;
import io.github.lightrag.temporal.SourceReplacement;
import io.github.lightrag.temporal.SourceReplacementStore;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Reference in-memory replacement ledger used by deterministic tests.
 */
public final class InMemorySourceReplacementStore implements SourceReplacementStore {

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, Map<String, SourceReplacement>> byWorkspace = new HashMap<>();

    @Override
    public SourceReplacement register(SourceReplacement replacement) {
        var record = Objects.requireNonNull(replacement, "replacement");
        lock.lock();
        try {
            var workspace = byWorkspace.computeIfAbsent(record.workspaceId(), ignored -> new LinkedHashMap<>());
            SourceReplacement existing = workspace.get(record.operationId());
            if (existing == null) {
                workspace.put(record.operationId(), record);
                return record;
            }
            if (existing.status() != ReplacementStatus.REGISTERED) {
                return existing;
            }
            SourceReplacement merged = existing.mergeChunkIds(record.replacedChunkIds());
            workspace.put(record.operationId(), merged);
            return merged;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<SourceReplacement> find(String workspaceId, String operationId) {
        lock.lock();
        try {
            var workspace = byWorkspace.get(workspaceId);
            return workspace == null
                ? Optional.empty()
                : Optional.ofNullable(workspace.get(operationId));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<SourceReplacement> findPending(String workspaceId, String documentId) {
        lock.lock();
        try {
            var workspace = byWorkspace.get(workspaceId);
            if (workspace == null) {
                return List.of();
            }
            List<SourceReplacement> pending = new ArrayList<>();
            for (SourceReplacement replacement : workspace.values()) {
                if (replacement.status() == ReplacementStatus.REGISTERED
                    && replacement.documentId().equals(documentId)) {
                    pending.add(replacement);
                }
            }
            pending.sort(Comparator.comparing(SourceReplacement::registeredAt)
                .thenComparing(SourceReplacement::operationId));
            return List.copyOf(pending);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<SourceReplacement> findByDocument(String workspaceId, String documentId) {
        lock.lock();
        try {
            var workspace = byWorkspace.get(workspaceId);
            if (workspace == null) {
                return List.of();
            }
            List<SourceReplacement> rows = new ArrayList<>();
            for (SourceReplacement replacement : workspace.values()) {
                if (replacement.documentId().equals(documentId)) {
                    rows.add(replacement);
                }
            }
            rows.sort(Comparator.comparing(SourceReplacement::registeredAt)
                .thenComparing(SourceReplacement::operationId));
            return List.copyOf(rows);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<SourceReplacement> findRegistered(String workspaceId) {
        lock.lock();
        try {
            var workspace = byWorkspace.get(workspaceId);
            if (workspace == null) {
                return List.of();
            }
            List<SourceReplacement> rows = new ArrayList<>();
            for (SourceReplacement replacement : workspace.values()) {
                if (replacement.status() == ReplacementStatus.REGISTERED) {
                    rows.add(replacement);
                }
            }
            rows.sort(Comparator.comparing(SourceReplacement::registeredAt)
                .thenComparing(SourceReplacement::operationId));
            return List.copyOf(rows);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<SourceReplacement> findAll(String workspaceId) {
        lock.lock();
        try {
            var workspace = byWorkspace.get(workspaceId);
            if (workspace == null) {
                return List.of();
            }
            List<SourceReplacement> all = new ArrayList<>(workspace.values());
            all.sort(Comparator.comparing(SourceReplacement::registeredAt)
                .thenComparing(SourceReplacement::operationId));
            return List.copyOf(all);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean markApplied(String workspaceId, String operationId, Instant at) {
        return transition(workspaceId, operationId, at, null, ReplacementStatus.APPLIED);
    }

    @Override
    public boolean markFailed(String workspaceId, String operationId, Instant at, String reason) {
        return transition(workspaceId, operationId, at, reason, ReplacementStatus.FAILED);
    }

    @Override
    public boolean reopenFailedForRetry(String workspaceId, String operationId, Instant at) {
        Objects.requireNonNull(at, "at");
        lock.lock();
        try {
            var workspace = byWorkspace.get(workspaceId);
            SourceReplacement existing = workspace == null ? null : workspace.get(operationId);
            if (existing == null || existing.status() != ReplacementStatus.FAILED) {
                return false;
            }
            workspace.put(operationId, existing.reopened());
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public long deleteTerminalBefore(
        String workspaceId,
        Instant cutoff,
        int limit,
        Set<ReplacementStatus> statuses
    ) {
        Objects.requireNonNull(cutoff, "cutoff");
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive");
        }
        Set<ReplacementStatus> removable = Set.copyOf(ReplacementStatus.terminalStatuses(statuses));
        lock.lock();
        try {
            var workspace = byWorkspace.get(workspaceId);
            if (workspace == null) {
                return 0L;
            }
            List<SourceReplacement> expired = new ArrayList<>();
            for (SourceReplacement replacement : workspace.values()) {
                if (removable.contains(replacement.status())
                    && replacement.completedAt() != null
                    && replacement.completedAt().isBefore(cutoff)) {
                    expired.add(replacement);
                }
            }
            expired.sort(Comparator.comparing(SourceReplacement::completedAt)
                .thenComparing(SourceReplacement::operationId));
            long removed = 0L;
            for (SourceReplacement replacement : expired) {
                if (removed >= limit) {
                    break;
                }
                workspace.remove(replacement.operationId());
                removed++;
            }
            return removed;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public long purgeTerminalBefore(
        Instant cutoff,
        int limit,
        Set<ReplacementStatus> statuses
    ) {
        Objects.requireNonNull(cutoff, "cutoff");
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive");
        }
        Set<ReplacementStatus> removable = Set.copyOf(ReplacementStatus.terminalStatuses(statuses));
        lock.lock();
        try {
            List<SourceReplacement> expired = new ArrayList<>();
            for (var workspace : byWorkspace.values()) {
                for (SourceReplacement replacement : workspace.values()) {
                    if (removable.contains(replacement.status())
                        && replacement.completedAt() != null
                        && replacement.completedAt().isBefore(cutoff)) {
                        expired.add(replacement);
                    }
                }
            }
            expired.sort(Comparator.comparing(SourceReplacement::completedAt)
                .thenComparing(SourceReplacement::operationId));
            long removed = 0L;
            for (SourceReplacement replacement : expired) {
                if (removed >= limit) {
                    break;
                }
                var workspace = byWorkspace.get(replacement.workspaceId());
                if (workspace != null && workspace.remove(replacement.operationId()) != null) {
                    removed++;
                }
            }
            return removed;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<String> findRegisteredWorkspaces() {
        lock.lock();
        try {
            List<String> workspaces = new ArrayList<>();
            for (var entry : byWorkspace.entrySet()) {
                boolean hasRegistered = entry.getValue().values().stream()
                    .anyMatch(r -> r.status() == ReplacementStatus.REGISTERED);
                if (hasRegistered) {
                    workspaces.add(entry.getKey());
                }
            }
            workspaces.sort(Comparator.naturalOrder());
            return workspaces;
        } finally {
            lock.unlock();
        }
    }

    private boolean transition(
        String workspaceId,
        String operationId,
        Instant at,
        String failureReason,
        ReplacementStatus target
    ) {
        Objects.requireNonNull(at, "at");
        lock.lock();
        try {
            var workspace = byWorkspace.get(workspaceId);
            SourceReplacement existing = workspace == null ? null : workspace.get(operationId);
            if (existing == null || existing.status() != ReplacementStatus.REGISTERED) {
                return false;
            }
            workspace.put(operationId, target == ReplacementStatus.APPLIED
                ? existing.applied(at)
                : existing.failed(at, failureReason));
            return true;
        } finally {
            lock.unlock();
        }
    }
}
