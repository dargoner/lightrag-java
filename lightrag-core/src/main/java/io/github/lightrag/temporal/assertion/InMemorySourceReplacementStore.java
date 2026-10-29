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
