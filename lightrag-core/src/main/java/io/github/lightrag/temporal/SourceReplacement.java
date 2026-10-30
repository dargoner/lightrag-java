package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/**
 * Durable record of one source replacement: the chunks a re-extraction removed from a document,
 * plus the identity of the operation that removed them.
 *
 * <p>The record is written <em>before</em> the chunks are deleted and survives process restarts,
 * so a crashed or retried ingest can still converge the assertions those chunks produced. Retraction
 * itself is derived from the chunk set: only assertions whose direct source chunk or evidence chunk
 * belongs to {@link #replacedChunkIds()} are candidates, never the whole document or workspace.</p>
 *
 * @param workspaceId    workspace scope
 * @param operationId    caller-supplied idempotency key of the replacement
 * @param documentId     SDK document whose chunks were replaced
 * @param replacedChunkIds chunk ids removed before the new materialization
 * @param status         current lifecycle status
 * @param reason         why the replacement happened, for audit
 * @param actor          who triggered it, for audit
 * @param taskId         owning platform task, for audit and retry correlation
 * @param registeredAt   when the ledger row was written
 * @param completedAt    when convergence finished, or {@code null}
 * @param failureReason  terminal failure detail, or {@code null}
 */
public record SourceReplacement(
    String workspaceId,
    String operationId,
    String documentId,
    List<String> replacedChunkIds,
    ReplacementStatus status,
    String reason,
    String actor,
    String taskId,
    Instant registeredAt,
    Instant completedAt,
    String failureReason
) {

    public SourceReplacement {
        workspaceId = requireText(workspaceId, "workspaceId");
        operationId = requireText(operationId, "operationId");
        documentId = requireText(documentId, "documentId");
        replacedChunkIds = normalizeChunkIds(replacedChunkIds);
        status = Objects.requireNonNull(status, "status");
        Objects.requireNonNull(registeredAt, "registeredAt");
    }

    public static SourceReplacement registered(
        String workspaceId,
        String operationId,
        String documentId,
        List<String> replacedChunkIds,
        String reason,
        String actor,
        String taskId,
        Instant registeredAt
    ) {
        return new SourceReplacement(
            workspaceId,
            operationId,
            documentId,
            replacedChunkIds,
            ReplacementStatus.REGISTERED,
            reason,
            actor,
            taskId,
            registeredAt,
            null,
            null
        );
    }

    public SourceReplacement applied(Instant at) {
        return new SourceReplacement(
            workspaceId, operationId, documentId, replacedChunkIds, ReplacementStatus.APPLIED,
            reason, actor, taskId, registeredAt, Objects.requireNonNull(at, "at"), null
        );
    }

    public SourceReplacement failed(Instant at, String failure) {
        return new SourceReplacement(
            workspaceId, operationId, documentId, replacedChunkIds, ReplacementStatus.FAILED,
            reason, actor, taskId, registeredAt, Objects.requireNonNull(at, "at"), failure
        );
    }

    /**
     * Reopens a failed operation for a formal retry of its owning task: identity and the original
     * replaced chunk set are preserved, the terminal marker is cleared.
     */
    public SourceReplacement reopened() {
        return new SourceReplacement(
            workspaceId, operationId, documentId, replacedChunkIds, ReplacementStatus.REGISTERED,
            reason, actor, taskId, registeredAt, null, null
        );
    }

    /**
     * Unions {@code chunkIds} into the stored set, keeping identity fields unchanged.
     */
    public SourceReplacement mergeChunkIds(List<String> chunkIds) {
        var merged = new LinkedHashSet<>(replacedChunkIds);
        merged.addAll(normalizeChunkIds(chunkIds));
        if (merged.size() == replacedChunkIds.size()) {
            return this;
        }
        return new SourceReplacement(
            workspaceId, operationId, documentId, List.copyOf(new ArrayList<>(merged)), status,
            reason, actor, taskId, registeredAt, completedAt, failureReason
        );
    }

    private static List<String> normalizeChunkIds(List<String> chunkIds) {
        if (chunkIds == null || chunkIds.isEmpty()) {
            return List.of();
        }
        var distinct = new LinkedHashSet<String>();
        for (String chunkId : chunkIds) {
            if (chunkId != null && !chunkId.isBlank()) {
                distinct.add(chunkId.strip());
            }
        }
        return List.copyOf(new ArrayList<>(distinct));
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value.strip();
    }
}
