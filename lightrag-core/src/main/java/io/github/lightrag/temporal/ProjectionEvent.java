package io.github.lightrag.temporal;

/**
 * Outbox event for edge projection. Deletions are tombstones and keep the key.
 */
public record ProjectionEvent(
    String workspaceId,
    String eventId,
    String edgeId,
    String assertionId,
    String factId,
    String eventType,
    String eventKey,
    long payloadVersion,
    long sourceWatermark,
    int attempts,
    String leaseOwner,
    long leaseGeneration,
    long projectionVersion,
    java.time.Instant nextAttemptAt,
    boolean tombstone
) {
    public static final String UPSERT = "UPSERT";
    public static final String DELETE = "DELETE";

    public ProjectionEvent {
        workspaceId = java.util.Objects.requireNonNull(workspaceId, "workspaceId");
        eventId = java.util.Objects.requireNonNull(eventId, "eventId");
        edgeId = java.util.Objects.requireNonNull(edgeId, "edgeId");
        assertionId = java.util.Objects.requireNonNull(assertionId, "assertionId");
        factId = java.util.Objects.requireNonNull(factId, "factId");
        eventType = eventType == null ? UPSERT : eventType;
        eventKey = eventKey == null ? eventId : eventKey;
    }

    public ProjectionEvent claimed(String owner, long generation, java.time.Instant leaseUntil) {
        return new ProjectionEvent(
            workspaceId, eventId, edgeId, assertionId, factId, eventType, eventKey,
            payloadVersion, sourceWatermark, attempts, owner, generation, projectionVersion,
            nextAttemptAt, tombstone
        );
    }

    public ProjectionEvent failed(int newAttempts, java.time.Instant nextAttempt) {
        return new ProjectionEvent(
            workspaceId, eventId, edgeId, assertionId, factId, eventType, eventKey,
            payloadVersion, sourceWatermark, newAttempts, leaseOwner, leaseGeneration,
            projectionVersion, nextAttempt, tombstone
        );
    }
}
