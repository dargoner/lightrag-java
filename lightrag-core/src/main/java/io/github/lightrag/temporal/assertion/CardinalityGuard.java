package io.github.lightrag.temporal.assertion;

import io.github.lightrag.temporal.AssertionParticipant;
import io.github.lightrag.temporal.FactBinding;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationAssertionStore;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimeKind;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Cardinality admission guard for {@code cardinality=ONE} rules.
 *
 * <p>Production callers must hold the workspace {@code alias_version} shared lock, take a locked
 * current read after acquiring it, resolve the key entities against that view, lock the guard row for
 * the canonical scope key, and re-run the check on that same snapshot. This in-memory guard only
 * serializes on a key-scoped lock object and reads the store's current state; it is the reference for
 * deterministic tests, not a production replacement (see plan §7.3).
 */
public final class CardinalityGuard {

    private final RelationAssertionStore store;
    private final ConcurrentMap<String, Object> scopeLocks = new ConcurrentHashMap<>();

    public CardinalityGuard(RelationAssertionStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    /**
     * Evaluates the candidate while holding the scope lock. Two concurrent first inserts of the same
     * scope serialize, but the append that follows must happen inside {@link #withScopeLock} to be
     * race-free.
     */
    public CardinalityDecision evaluate(String workspaceId, RelationAssertion candidate, CardinalityRule rule) {
        synchronized (scopeLock(workspaceId, candidate, rule)) {
            return evaluateLocked(workspaceId, candidate, rule);
        }
    }

    /** Time-point variant of {@link #evaluate} used to detect an overlap at a specific {@code asOf}. */
    public CardinalityDecision evaluateAt(
        String workspaceId,
        RelationAssertion candidate,
        CardinalityRule rule,
        Instant asOf
    ) {
        synchronized (scopeLock(workspaceId, candidate, rule)) {
            return evaluateLockedAt(workspaceId, candidate, rule, asOf);
        }
    }

    /**
     * Runs {@code action} while holding the scope lock so the check and the append form one critical
     * section. Production replaces this with the guard-row lock described above.
     */
    public <T> T withScopeLock(
        String workspaceId,
        RelationAssertion candidate,
        CardinalityRule rule,
        Supplier<T> action
    ) {
        Objects.requireNonNull(action, "action");
        synchronized (scopeLock(workspaceId, candidate, rule)) {
            return action.get();
        }
    }

    /** Must be called by a caller that already holds the scope lock. */
    public CardinalityDecision evaluateLocked(String workspaceId, RelationAssertion candidate, CardinalityRule rule) {
        return evaluateLockedAt(workspaceId, candidate, rule, null);
    }

    /** Must be called by a caller that already holds the scope lock. */
    public CardinalityDecision evaluateLockedAt(
        String workspaceId,
        RelationAssertion candidate,
        CardinalityRule rule,
        Instant asOf
    ) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(candidate, "candidate");
        Objects.requireNonNull(rule, "rule");
        if (rule.cardinality() == Cardinality.MANY) {
            return CardinalityDecision.allow();
        }
        Map<String, String> scope = keyValues(candidate, rule);
        TimeInterval overlap = rule.perTimePoint() ? candidateWindow(candidate) : null;
        List<FactBinding> existing = store.findActiveFacts(workspaceId, rule.relationType(), scope, overlap, null);
        List<FactBinding> conflicts = new ArrayList<>();
        for (FactBinding fact : existing) {
            if (fact.factGroupId().equals(candidate.factId())) {
                continue;
            }
            if (!rule.perTimePoint()) {
                conflicts.add(fact);
                continue;
            }
            if (asOf != null) {
                boolean candidateActive = candidate.timeUnknown() || candidate.containsValidInstant(asOf);
                boolean factActive = fact.activeWindows().isEmpty()
                    || fact.activeWindows().stream().anyMatch(window -> window.contains(asOf));
                if (candidateActive && factActive) {
                    conflicts.add(fact);
                }
                continue;
            }
            if (candidate.timeUnknown()) {
                conflicts.add(fact);
                continue;
            }
            if (candidate.timeKind() == TimeKind.TIMELESS || candidate.validFrom() == null) {
                continue;
            }
            if (fact.activeWindows().isEmpty() || overlapsCandidate(candidate, fact.activeWindows())) {
                conflicts.add(fact);
            }
        }
        return conflicts.isEmpty() ? CardinalityDecision.allow() : CardinalityDecision.conflict(conflicts);
    }

    private Object scopeLock(String workspaceId, RelationAssertion candidate, CardinalityRule rule) {
        return scopeLocks.computeIfAbsent(scopeKey(workspaceId, candidate, rule), key -> new Object());
    }

    private static String scopeKey(String workspaceId, RelationAssertion candidate, CardinalityRule rule) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(candidate, "candidate");
        Objects.requireNonNull(rule, "rule");
        Map<String, String> values = keyValues(candidate, rule);
        String canonicalValues = values.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .map(entry -> entry.getKey() + ":" + entry.getValue())
            .collect(Collectors.joining("|"));
        return workspaceId.strip().toLowerCase(Locale.ROOT)
            + '|' + rule.relationType().strip().toLowerCase(Locale.ROOT)
            + '|' + FactIdentity.sha256(canonicalValues);
    }

    private static Map<String, String> keyValues(RelationAssertion candidate, CardinalityRule rule) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String role : rule.keyRoles()) {
            List<AssertionParticipant> matches = candidate.participants().stream()
                .filter(participant -> participant.role().equalsIgnoreCase(role))
                .toList();
            if (matches.size() != 1) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.ASSERTION_PARTICIPANT_INVALID,
                    "key role " + role + " must occur exactly once on candidate " + candidate.assertionId()
                );
            }
            values.put(role, matches.get(0).entityId().strip().toLowerCase(Locale.ROOT));
        }
        return values;
    }

    private static TimeInterval candidateWindow(RelationAssertion candidate) {
        if (candidate.timeUnknown() || candidate.timeKind() == TimeKind.TIMELESS || candidate.validFrom() == null) {
            return null;
        }
        return new TimeInterval(candidate.validFrom(), candidate.validTo(), candidate.timePrecision());
    }

    private static boolean overlapsCandidate(RelationAssertion candidate, List<TimeInterval> windows) {
        Instant from = candidate.validFrom();
        Instant to = candidate.validTo();
        for (TimeInterval window : windows) {
            if (to != null && !window.from().isBefore(to)) {
                continue;
            }
            if (window.to() == null || from.isBefore(window.to())) {
                return true;
            }
        }
        return false;
    }
}
