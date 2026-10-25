package io.github.lightrag.temporal.projection;

import io.github.lightrag.temporal.ProjectionEvent;
import io.github.lightrag.temporal.RelationProjectionOutbox;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * In-memory outbox used by tests and single-process fallbacks. Claiming is atomic within the
 * instance and uses per-event lease generations as the fencing token.
 */
public final class InMemoryRelationProjectionOutbox implements RelationProjectionOutbox {

    public static final int DEFAULT_MAX_ATTEMPTS = 8;
    public static final Duration BASE_BACKOFF = Duration.ofSeconds(1);
    public static final Duration MAX_BACKOFF = Duration.ofMinutes(5);

    private final Supplier<Instant> clock;
    private final int maxAttempts;
    private final Map<String, LinkedHashMap<String, Entry>> eventsByWorkspace = new LinkedHashMap<>();
    private final Map<String, Long> quarantineRevisions = new LinkedHashMap<>();

    public InMemoryRelationProjectionOutbox() {
        this(Instant::now, DEFAULT_MAX_ATTEMPTS);
    }

    public InMemoryRelationProjectionOutbox(Supplier<Instant> clock) {
        this(clock, DEFAULT_MAX_ATTEMPTS);
    }

    public InMemoryRelationProjectionOutbox(Supplier<Instant> clock, int maxAttempts) {
        this.clock = Objects.requireNonNull(clock, "clock");
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be positive");
        }
        this.maxAttempts = maxAttempts;
    }

    @Override
    public synchronized void enqueue(ProjectionEvent event) {
        Objects.requireNonNull(event, "event");
        LinkedHashMap<String, Entry> events = eventsByWorkspace.computeIfAbsent(
            event.workspaceId(),
            ignored -> new LinkedHashMap<>()
        );
        if (events.containsKey(event.eventId())) {
            return;
        }
        for (Entry existing : events.values()) {
            if (existing.event.eventKey().equals(event.eventKey())) {
                return;
            }
        }
        events.put(event.eventId(), new Entry(event));
    }

    @Override
    public synchronized List<ProjectionEvent> claim(
        String workspaceId,
        int batchSize,
        String leaseOwner,
        Instant leaseUntil
    ) {
        if (batchSize <= 0) {
            return List.of();
        }
        Instant now = clock.get();
        List<ProjectionEvent> claimed = new ArrayList<>();
        for (Entry entry : events(workspaceId).values()) {
            if (claimed.size() >= batchSize) {
                break;
            }
            if (entry.processedAt != null || entry.deadLetter) {
                continue;
            }
            if (entry.event.nextAttemptAt() != null && entry.event.nextAttemptAt().isAfter(now)) {
                continue;
            }
            if (entry.leaseOwner != null && entry.leaseUntil != null && entry.leaseUntil.isAfter(now)) {
                continue;
            }
            entry.leaseGeneration++;
            entry.leaseOwner = leaseOwner;
            entry.leaseUntil = leaseUntil;
            entry.event = entry.event.claimed(leaseOwner, entry.leaseGeneration, leaseUntil);
            claimed.add(entry.event);
        }
        return List.copyOf(claimed);
    }

    @Override
    public synchronized boolean isLeaseValid(
        String workspaceId,
        String eventId,
        String leaseOwner,
        long leaseGeneration
    ) {
        return match(workspaceId, eventId, leaseOwner, leaseGeneration) != null;
    }

    @Override
    public synchronized <T> java.util.Optional<T> withLease(
        String workspaceId,
        String eventId,
        String leaseOwner,
        long leaseGeneration,
        java.util.function.Supplier<T> action
    ) {
        if (match(workspaceId, eventId, leaseOwner, leaseGeneration) == null) {
            return java.util.Optional.empty();
        }
        // claim() is synchronized on this instance, so the lease cannot be reclaimed while the
        // action runs.
        return java.util.Optional.ofNullable(action.get());
    }

    @Override
    public synchronized boolean markProcessed(
        String workspaceId,
        String eventId,
        String leaseOwner,
        long leaseGeneration,
        Instant at
    ) {
        Entry entry = match(workspaceId, eventId, leaseOwner, leaseGeneration);
        if (entry == null) {
            return false;
        }
        entry.processedAt = at;
        entry.deadLetter = false;
        // Acknowledgement and clearing the obligation are one critical section: a crash between
        // them would otherwise quarantine an edge whose write was durably completed.
        if (entry.uncertain) {
            bumpQuarantineRevision(workspaceId);
        }
        entry.uncertain = false;
        clearLease(entry);
        return true;
    }

    @Override
    public synchronized boolean markFailed(
        String workspaceId,
        String eventId,
        String leaseOwner,
        long leaseGeneration,
        String error,
        Instant nextAttemptAt
    ) {
        Entry entry = match(workspaceId, eventId, leaseOwner, leaseGeneration);
        if (entry == null) {
            return false;
        }
        int attempts = entry.event.attempts() + 1;
        Instant retryAt = nextAttemptAt != null ? nextAttemptAt : backoff(clock.get(), attempts);
        entry.event = entry.event.failed(attempts, retryAt);
        entry.lastError = error;
        entry.deadLetter = attempts >= maxAttempts;
        clearLease(entry);
        return true;
    }

    @Override
    public synchronized boolean releaseLease(String workspaceId, String eventId, String leaseOwner, long leaseGeneration) {
        Entry entry = match(workspaceId, eventId, leaseOwner, leaseGeneration);
        if (entry == null) {
            return false;
        }
        clearLease(entry);
        return true;
    }

    @Override
    public synchronized long lag(String workspaceId) {
        return events(workspaceId).values().stream()
            .filter(entry -> entry.processedAt == null)
            .count();
    }

    @Override
    public synchronized boolean markProjectionUncertain(String workspaceId, String eventId) {
        Entry entry = events(workspaceId).get(Objects.requireNonNull(eventId, "eventId"));
        if (entry == null) {
            return false;
        }
        bumpQuarantineRevision(workspaceId);
        entry.uncertain = true;
        return true;
    }

    @Override
    public synchronized java.util.Set<String> unsettledProjectionEdges(String workspaceId) {
        java.util.Set<String> edges = new java.util.LinkedHashSet<>();
        for (Entry entry : events(workspaceId).values()) {
            if (entry.uncertain) {
                edges.add(entry.event.edgeId());
            }
        }
        return java.util.Set.copyOf(edges);
    }

    @Override
    public synchronized boolean clearProjectionUncertain(String workspaceId, String edgeId) {
        Objects.requireNonNull(edgeId, "edgeId");
        boolean cleared = false;
        for (Entry entry : events(workspaceId).values()) {
            if (entry.event.edgeId().equals(edgeId) && entry.uncertain) {
                entry.uncertain = false;
                cleared = true;
            }
        }
        if (cleared) {
            bumpQuarantineRevision(workspaceId);
        }
        return true;
    }

    @Override
    public synchronized long quarantineRevision(String workspaceId) {
        return quarantineRevisions.getOrDefault(Objects.requireNonNull(workspaceId, "workspaceId"), 0L);
    }

    private void bumpQuarantineRevision(String workspaceId) {
        quarantineRevisions.merge(workspaceId, 1L, Long::sum);
    }

    @Override
    public synchronized List<ProjectionEvent> list(String workspaceId) {
        return events(workspaceId).values().stream()
            .map(entry -> entry.event)
            .sorted(java.util.Comparator.comparing(ProjectionEvent::eventId))
            .toList();
    }

    @Override
    public synchronized void replaceAll(String workspaceId, List<ProjectionEvent> events) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(events, "events");
        // Restoring drops obligations wholesale; a reader must not mistake a quarantine that
        // disappeared inside its read window for a workspace that was never quarantined.
        bumpQuarantineRevision(workspaceId);
        eventsByWorkspace.remove(workspaceId);
        for (ProjectionEvent event : events) {
            if (!workspaceId.equals(event.workspaceId())) {
                throw new IllegalArgumentException(
                    "outbox event belongs to workspace " + event.workspaceId() + " instead of " + workspaceId
                );
            }
            enqueue(event);
        }
    }

    /**
     * Returns every retained event (including processed and dead-lettered rows) for diagnostics.
     */
    public synchronized List<ProjectionEvent> diagnostics(String workspaceId) {
        return events(workspaceId).values().stream().map(entry -> entry.event).toList();
    }

    public synchronized List<ProjectionEvent> deadLetters(String workspaceId) {
        return events(workspaceId).values().stream()
            .filter(entry -> entry.deadLetter)
            .map(entry -> entry.event)
            .toList();
    }

    public static Instant backoff(Instant now, int attempts) {
        int exponent = Math.min(Math.max(attempts - 1, 0), 30);
        long seconds = Math.min(1L << exponent, MAX_BACKOFF.toSeconds());
        return now.plusSeconds(seconds);
    }

    private LinkedHashMap<String, Entry> events(String workspaceId) {
        return eventsByWorkspace.getOrDefault(Objects.requireNonNull(workspaceId, "workspaceId"), new LinkedHashMap<>());
    }

    private Entry match(String workspaceId, String eventId, String leaseOwner, long leaseGeneration) {
        Entry entry = events(workspaceId).get(eventId);
        if (entry == null || entry.processedAt != null || entry.deadLetter) {
            return null;
        }
        if (!Objects.equals(entry.leaseOwner, leaseOwner) || entry.leaseGeneration != leaseGeneration) {
            return null;
        }
        if (entry.leaseUntil == null || !entry.leaseUntil.isAfter(clock.get())) {
            return null;
        }
        return entry;
    }

    private static void clearLease(Entry entry) {
        entry.leaseOwner = null;
        entry.leaseUntil = null;
        entry.event = new ProjectionEvent(
            entry.event.workspaceId(),
            entry.event.eventId(),
            entry.event.edgeId(),
            entry.event.assertionId(),
            entry.event.factId(),
            entry.event.eventType(),
            entry.event.eventKey(),
            entry.event.payloadVersion(),
            entry.event.sourceWatermark(),
            entry.event.attempts(),
            null,
            entry.leaseGeneration,
            entry.event.projectionVersion(),
            entry.event.nextAttemptAt(),
            entry.event.tombstone()
        );
    }

    private static final class Entry {
        private ProjectionEvent event;
        private String leaseOwner;
        private Instant leaseUntil;
        private long leaseGeneration;
        private Instant processedAt;
        private boolean deadLetter;
        private boolean uncertain;
        private String lastError;

        private Entry(ProjectionEvent event) {
            this.event = event;
        }
    }
}
