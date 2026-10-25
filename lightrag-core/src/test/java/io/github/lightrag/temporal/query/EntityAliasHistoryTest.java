package io.github.lightrag.temporal.query;

import io.github.lightrag.temporal.AssertionParticipant;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalQuerySpec;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.assertion.InMemoryRelationAssertionStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Alias-aware grouping is computed at query time from an alias snapshot; assertions themselves are
 * never rewritten, so knownAsOf can reproduce the pre-merge identity and a partial undo naturally
 * falls back to separate facts.
 */
class EntityAliasHistoryTest {

    private static final String WS = "workspace-alias-history";
    private static final Instant RECORDED = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant NOW = Instant.parse("2024-06-01T00:00:00Z");
    private static final String RELATION = "works_for";

    private InMemoryRelationAssertionStore assertions;
    private TemporalQueryEngine engine;

    @BeforeEach
    void setUp() {
        assertions = new InMemoryRelationAssertionStore();
        engine = new TemporalQueryEngine(assertions, null);
        append("a1", "person:a");
        append("a2", "person:b");
        append("a3", "person:c");
    }

    @Test
    void mergeSnapshotGroupsHitsWithoutRewritingAssertions() {
        Function<String, String> merged = alias(Map.of(
            "person:a", "person:c",
            "person:b", "person:c"
        ));
        TemporalQueryResult result = execute(merged);

        assertThat(result.facts()).hasSize(1);
        TemporalFactView fact = result.facts().get(0);
        assertThat(fact.hits()).hasSize(3);
        assertThat(fact.hits())
            .extracting(TemporalFactHit::factId)
            .containsExactlyInAnyOrder("fact-a1", "fact-a2", "fact-a3");
        assertThat(fact.hits())
            .flatExtracting(TemporalFactHit::participants)
            .extracting(ParticipantView::entityId)
            .contains("person:a", "person:b", "person:c");

        RelationAssertion original = assertions.find(WS, "a1").orElseThrow();
        assertThat(original.participants())
            .extracting(AssertionParticipant::entityId)
            .containsExactly("person:a", "org:x");
        assertThat(original.factId()).isEqualTo("fact-a1");
    }

    @Test
    void partialUndoFallsBackToSeparateGroups() {
        Function<String, String> partial = alias(Map.of("person:b", "person:c"));
        assertThat(execute(partial).facts()).hasSize(2);

        TemporalQueryResult preMerge = execute(Function.identity());
        assertThat(preMerge.facts()).hasSize(3);
        assertThat(preMerge.facts())
            .flatExtracting(TemporalFactView::hits)
            .extracting(TemporalFactHit::factId)
            .containsExactlyInAnyOrder("fact-a1", "fact-a2", "fact-a3");
    }

    @Test
    void continuousMergeChainStillGroupsAllHits() {
        Function<String, String> chain = alias(Map.of(
            "person:a", "person:b",
            "person:b", "person:c"
        ));
        TemporalQueryResult result = execute(chain);

        assertThat(result.facts()).hasSize(1);
        assertThat(result.facts().get(0).hits())
            .extracting(TemporalFactHit::assertionId)
            .containsExactlyInAnyOrder("a1", "a2", "a3");
    }

    @Test
    void aliasSnapshotProviderIsResolvedAtKnownAsOf() {
        Instant beforeMerge = Instant.parse("2024-02-01T00:00:00Z");
        Instant afterMerge = Instant.parse("2024-04-01T00:00:00Z");
        Instant mergeAt = Instant.parse("2024-03-01T00:00:00Z");
        List<Instant> requested = new ArrayList<>();
        AliasSnapshotProvider snapshots = knownAsOf -> {
            requested.add(knownAsOf);
            return knownAsOf.isBefore(mergeAt)
                ? Function.identity()
                : alias(Map.of("person:a", "person:c", "person:b", "person:c"));
        };

        TemporalQueryResult preMerge = engine.executeWithAliasSnapshots(
            WS,
            TemporalQuerySpec.builder().asOf(NOW).knownAsOf(beforeMerge).build(),
            NOW,
            Map.of(),
            snapshots
        );
        assertThat(preMerge.facts()).hasSize(3);

        TemporalQueryResult postMerge = engine.executeWithAliasSnapshots(
            WS,
            TemporalQuerySpec.builder().asOf(NOW).knownAsOf(afterMerge).build(),
            NOW,
            Map.of(),
            snapshots
        );
        assertThat(postMerge.facts()).hasSize(1);
        assertThat(postMerge.facts().get(0).hits()).hasSize(3);

        // Without an explicit knownAsOf the query start is the transaction time.
        TemporalQueryResult defaulted = engine.executeWithAliasSnapshots(
            WS, TemporalQuerySpec.builder().asOf(NOW).build(), NOW, Map.of(), snapshots
        );
        assertThat(defaulted.facts()).hasSize(1);
        assertThat(requested).containsExactly(beforeMerge, afterMerge, NOW);
    }

    @Test
    void aliasCycleIsPropagatedInsteadOfFallingBackToSourceFacts() {
        AliasSnapshotProvider cyclic = knownAsOf -> id -> {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_ALIAS_CYCLE,
                "alias cycle at " + id
            );
        };

        assertThatThrownBy(() -> engine.executeWithAliasSnapshots(
            WS, TemporalQuerySpec.builder().asOf(NOW).build(), NOW, Map.of(), cyclic
        ))
            .isInstanceOf(TemporalValidationException.class)
            .extracting(thrown -> ((TemporalValidationException) thrown).code())
            .isEqualTo(TemporalDiagnostics.TEMPORAL_ALIAS_CYCLE);
    }

    private TemporalQueryResult execute(Function<String, String> aliasResolver) {
        return engine.execute(
            WS,
            TemporalQuerySpec.builder().asOf(NOW).build(),
            NOW,
            Map.of(),
            aliasResolver
        );
    }

    /**
     * Mirrors the alias snapshot contract: a merged entity resolves to its canonical target even when
     * merges are chained, and a cycle in dirty data is an error rather than an arbitrary pick.
     */
    private static Function<String, String> alias(Map<String, String> mapping) {
        return id -> {
            String current = id;
            for (int hops = 0; hops <= mapping.size(); hops++) {
                String next = mapping.get(current);
                if (next == null || next.equals(current)) {
                    return current;
                }
                current = next;
            }
            throw new IllegalStateException("ALIAS_CYCLE: " + id);
        };
    }

    private void append(String assertionId, String subject) {
        assertions.append(RelationAssertion.builder()
            .assertionId(assertionId)
            .factId("fact-" + assertionId)
            .idempotencyKey("idem-" + assertionId)
            .workspaceId(WS)
            .ontologyVersion("ont-v1")
            .contractHash("contract-1")
            .relationType(RELATION)
            .directionality(Directionality.DIRECTED)
            .addParticipant(new AssertionParticipant(AssertionParticipant.SUBJECT, subject, 0, "Person"))
            .addParticipant(new AssertionParticipant(AssertionParticipant.OBJECT, "org:x", 0, "Organization"))
            .validFrom(Instant.parse("2023-01-01T00:00:00Z"))
            .timeKind(TimeKind.STATE)
            .timePrecision(TimePrecision.DAY)
            .recordedAt(RECORDED)
            .confidence(0.9d)
            .description("assertion " + assertionId)
            .attributes(Map.of("source", assertionId))
            .build());
    }
}
