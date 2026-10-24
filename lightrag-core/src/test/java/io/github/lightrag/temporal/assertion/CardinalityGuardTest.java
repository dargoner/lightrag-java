package io.github.lightrag.temporal.assertion;

import io.github.lightrag.temporal.AssertionCursor;
import io.github.lightrag.temporal.AssertionParticipant;
import io.github.lightrag.temporal.AssertionQuery;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.RelationAssertion;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CardinalityGuardTest {

    private static final Instant T0 = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant T1 = Instant.parse("2024-02-01T00:00:00Z");
    private static final Instant T2 = Instant.parse("2024-03-01T00:00:00Z");
    private static final Instant T3 = Instant.parse("2024-04-01T00:00:00Z");
    private static final String WS = "ws-1";
    private static final String RELATION = "works_for";

    private final InMemoryRelationAssertionStore store = new InMemoryRelationAssertionStore();
    private final CardinalityGuard guard = new CardinalityGuard(store);

    @Test
    void sameFactMultiSourceDoesNotConflict() {
        store.append(assertion("a1", "k1", "A", "B", T0, T3, T0));
        RelationAssertion candidate = assertion("a2", "k2", "A", "B", T0, T3, T1);

        CardinalityDecision decision = guard.evaluate(WS, candidate, rule(Set.of("SUBJECT"), true));

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.conflicts()).isEmpty();
        assertThat(decision.reason()).isNull();
    }

    @Test
    void differentFactWithOverlappingWindowConflicts() {
        RelationAssertion existing = store.append(assertion("a1", "k1", "A", "B", T0, T2, T0));
        RelationAssertion candidate = assertion("a2", "k2", "A", "C", T1, T3, T1);

        CardinalityDecision decision = guard.evaluate(WS, candidate, rule(Set.of("SUBJECT"), true));

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.reason()).isEqualTo("CARDINALITY_CONFLICT");
        assertThat(decision.conflicts()).hasSize(1);
        assertThat(decision.conflicts().get(0).factGroupId()).isEqualTo(existing.factId());
        assertThat(decision.conflicts().get(0).keyRoleValues()).containsEntry("SUBJECT", "a");
    }

    @Test
    void nonOverlappingWindowIsAllowedPerTimePoint() {
        store.append(assertion("a1", "k1", "A", "B", T0, T2, T0));
        RelationAssertion candidate = assertion("a2", "k2", "A", "C", T2, T3, T1);

        CardinalityDecision decision = guard.evaluate(WS, candidate, rule(Set.of("SUBJECT"), true));

        assertThat(decision.allowed()).isTrue();
    }

    @Test
    void perTimePointFalseConflictsEvenWithoutOverlap() {
        store.append(assertion("a1", "k1", "A", "B", T0, T2, T0));
        RelationAssertion candidate = assertion("a2", "k2", "A", "C", T2, T3, T1);

        CardinalityDecision decision = guard.evaluate(WS, candidate, rule(Set.of("SUBJECT"), false));

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.conflicts()).hasSize(1);
    }

    @Test
    void asOfDetectionUsesWindowsAtThatInstant() {
        store.append(assertion("a1", "k1", "A", "B", T0, T2, T0));
        RelationAssertion candidate = assertion("a2", "k2", "A", "C", T1, T3, T1);
        CardinalityRule rule = rule(Set.of("SUBJECT"), true);

        assertThat(guard.evaluateAt(WS, candidate, rule, T0.plusSeconds(60)).allowed()).isTrue();
        assertThat(guard.evaluateAt(WS, candidate, rule, T1.plusSeconds(60)).allowed()).isFalse();
        assertThat(guard.evaluateAt(WS, candidate, rule, T2.plusSeconds(60)).allowed()).isTrue();
    }

    @Test
    void sameSubjectScopeDoesNotSerializeDifferentSubjects() {
        RelationAssertion first = assertion("a1", "k1", "A", "B", T0, null, T0);
        RelationAssertion second = assertion("a2", "k2", "Other", "C", T0, null, T0);
        CardinalityRule rule = rule(Set.of("SUBJECT"), false);

        assertThat(guard.evaluate(WS, first, rule).allowed()).isTrue();
        store.append(first);
        assertThat(guard.evaluate(WS, second, rule).allowed()).isTrue();
    }

    @Test
    void concurrentFirstInsertHasSingleWinner() throws Exception {
        CardinalityRule rule = rule(Set.of("SUBJECT"), false);
        RelationAssertion first = assertion("c1", "k1", "A", "B", T0, null, T0);
        RelationAssertion second = assertion("c2", "k2", "A", "C", T0, null, T0);
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<CardinalityDecision>> futures = new ArrayList<>();
            futures.add(executor.submit(() -> insertUnderLock(first, rule, barrier)));
            futures.add(executor.submit(() -> insertUnderLock(second, rule, barrier)));
            List<CardinalityDecision> decisions = new ArrayList<>();
            for (Future<CardinalityDecision> future : futures) {
                decisions.add(future.get(10, TimeUnit.SECONDS));
            }

            long allowed = decisions.stream().filter(CardinalityDecision::allowed).count();
            assertThat(allowed).isEqualTo(1);
            assertThat(store.findAll(WS, AssertionQuery.current(), AssertionCursor.start(), 10).items()).hasSize(1);
        } finally {
            executor.shutdownNow();
        }
    }

    private CardinalityDecision insertUnderLock(
        RelationAssertion candidate,
        CardinalityRule rule,
        CyclicBarrier barrier
    ) throws Exception {
        barrier.await(10, TimeUnit.SECONDS);
        return guard.withScopeLock(WS, candidate, rule, () -> {
            CardinalityDecision decision = guard.evaluateLocked(WS, candidate, rule);
            if (decision.allowed()) {
                store.append(candidate);
            }
            return decision;
        });
    }

    private static CardinalityRule rule(Set<String> keyRoles, boolean perTimePoint) {
        return new CardinalityRule(RELATION, keyRoles, Cardinality.ONE, perTimePoint);
    }

    private static RelationAssertion assertion(
        String assertionId,
        String idempotencyKey,
        String subject,
        String object,
        Instant validFrom,
        Instant validTo,
        Instant recordedAt
    ) {
        List<AssertionParticipant> participants = List.of(
            new AssertionParticipant(AssertionParticipant.SUBJECT, subject, 0, "Person"),
            new AssertionParticipant(AssertionParticipant.OBJECT, object, 0, "Company")
        );
        return RelationAssertion.builder()
            .assertionId(assertionId)
            .factId(FactIdentity.factId(WS, RELATION, Directionality.DIRECTED, participants))
            .idempotencyKey(idempotencyKey)
            .workspaceId(WS)
            .relationType(RELATION)
            .directionality(Directionality.DIRECTED)
            .participants(participants)
            .validFrom(validFrom)
            .validTo(validTo)
            .recordedAt(recordedAt)
            .build();
    }
}
