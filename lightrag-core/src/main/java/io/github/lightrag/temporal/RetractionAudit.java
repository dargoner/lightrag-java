package io.github.lightrag.temporal;

/**
 * Audit detail attached to one assertion retraction.
 *
 * <p>The reason distinguishes a source replacement from a human retraction, and
 * {@code operationId} links the mutation back to the replacement ledger so duplicate or retried
 * commits can be recognized. All fields are persisted; none are derived at read time.</p>
 *
 * @param reason      free-form audit reason, e.g. {@code SOURCE_REPLACED}
 * @param actor       who caused the retraction, or {@code null} for legacy callers
 * @param taskId      owning task, or {@code null}
 * @param operationId replacement operation, or {@code null} for an explicit retraction
 */
public record RetractionAudit(String reason, String actor, String taskId, String operationId) {

    public static final String SOURCE_REPLACED = "SOURCE_REPLACED";

    public RetractionAudit {
        reason = reason == null || reason.isBlank() ? "RETRACTION" : reason.strip();
        actor = normalize(actor);
        taskId = normalize(taskId);
        operationId = normalize(operationId);
    }

    public static RetractionAudit manual(String reason) {
        return new RetractionAudit(reason, null, null, null);
    }

    public static RetractionAudit sourceReplaced(SourceReplacement replacement) {
        return new RetractionAudit(
            SOURCE_REPLACED,
            replacement.actor(),
            replacement.taskId(),
            replacement.operationId()
        );
    }

    private static String normalize(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
