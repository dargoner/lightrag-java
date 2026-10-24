package io.github.lightrag.temporal.assertion;

import io.github.lightrag.temporal.AssertionCursor;
import io.github.lightrag.temporal.AssertionPage;
import io.github.lightrag.temporal.AssertionParticipant;
import io.github.lightrag.temporal.AssertionQuery;
import io.github.lightrag.temporal.AssertionStatus;
import io.github.lightrag.temporal.Direction;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.FactBinding;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimePrecision;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InMemoryRelationAssertionStoreTest {

    private static final Instant T0 = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant T1 = Instant.parse("2024-02-01T00:00:00Z");
    private static final Instant T2 = Instant.parse("2024-03-01T00:00:00Z");
    private static final Instant T3 = Instant.parse("2024-04-01T00:00:00Z");
    private static final String WS = "ws-1";
    private static final String RELATION = "works_for";

    private final InMemoryRelationAssertionStore store = new InMemoryRelationAssertionStore();

    @Test
    void appendAssignsMonotonicVersionPerFact() {
        RelationAssertion first = store.append(assertion("a1", "k1", WS, "A", "B", T0, null, T0));
        RelationAssertion second = store.append(
            assertion("a2", "k2", WS, "A", "B", T0, T2, T1).toBuilder().versionNo(9).build()
        );

        assertThat(first.versionNo()).isEqualTo(1);
        assertThat(second.versionNo()).isEqualTo(2);
    }

    @Test
    void appendIsIdempotentPerWorkspaceAndKey() {
        RelationAssertion first = store.append(assertion("a1", "k1", WS, "A", "B", T0, null, T0));
        RelationAssertion duplicate = store.append(assertion("a2", "k1", WS, "A", "B", T0, T2, T1));

        assertThat(duplicate.assertionId()).isEqualTo(first.assertionId());
        assertThat(duplicate.versionNo()).isEqualTo(1);
        assertThat(store.findAll(WS, AssertionQuery.current(), AssertionCursor.start(), 10).items()).hasSize(1);
    }

    @Test
    void transactionVisibilityMovesFromOldToCorrectedVersion() {
        store.append(assertion("a1", "k1", WS, "A", "B", T0, null, T1));
        store.append(assertion("a2", "k2", WS, "A", "B", T0, T1, T2, "a1"));

        List<RelationAssertion> before = store.findAll(
            WS,
            AssertionQuery.current().withKnownAsOf(T1.plusSeconds(3600)),
            AssertionCursor.start(),
            10
        ).items();
        assertThat(before).extracting(RelationAssertion::assertionId).containsExactly("a1");

        List<RelationAssertion> after = store.findAll(
            WS,
            AssertionQuery.current().withKnownAsOf(T3),
            AssertionCursor.start(),
            10
        ).items();
        assertThat(after).extracting(RelationAssertion::assertionId).containsExactly("a2");

        RelationAssertion superseded = store.find(WS, "a1").orElseThrow();
        assertThat(superseded.status()).isEqualTo(AssertionStatus.SUPERSEDED);
        assertThat(superseded.supersededAt()).isEqualTo(T2);
    }

    @Test
    void auditQueryIncludesSupersededVersions() {
        store.append(assertion("a1", "k1", WS, "A", "B", T0, null, T1));
        store.append(assertion("a2", "k2", WS, "A", "B", T0, T1, T2, "a1"));

        AssertionPage audit = store.findAll(
            WS,
            new AssertionQuery(T3, true, null, Set.of(), null, null, true),
            AssertionCursor.start(),
            10
        );

        assertThat(audit.items()).extracting(RelationAssertion::assertionId).containsExactly("a1", "a2");
    }

    @Test
    void chainHeadsKeepBothSuccessorsOfSplitWindow() {
        RelationAssertion predecessor = store.append(assertion("p1", "kp", WS, "A", "B", T0, T3, T0));
        store.append(assertion("s1", "k1", WS, "A", "B", T0, T1, T1, "p1"));
        store.append(assertion("s2", "k2", WS, "A", "B", T1, T3, T2, "p1"));

        List<RelationAssertion> heads = store.chainHeads(WS, predecessor.factId(), T3, false);

        assertThat(heads).extracting(RelationAssertion::assertionId).containsExactly("s1", "s2");
        assertThat(store.find(WS, "p1").orElseThrow().supersededAt()).isEqualTo(T1);
        assertThat(store.linksInto(WS, "p1")).hasSize(2);
        assertThat(store.linksInto(WS, "p1"))
            .extracting(AssertionLinkStore.SupersedeLink::supersedeOpId)
            .doesNotHaveDuplicates();
    }

    @Test
    void selfSupersedeIsRejected() {
        store.append(assertion("a1", "k1", WS, "A", "B", T0, null, T0));

        assertThatThrownBy(
            () -> store.append(assertion("a1b", "k2", WS, "A", "B", T0, T1, T1, "a1b"))
        ).hasMessageContaining("supersede itself");
    }

    @Test
    void retractedAssertionsAreExcludedFromDefaultQueries() {
        store.append(assertion("a1", "k1", WS, "A", "B", T0, null, T0));
        store.markRetracted(WS, "a1", T2, "source removed");

        assertThat(store.findAll(WS, AssertionQuery.current().withKnownAsOf(T3), AssertionCursor.start(), 10).items())
            .isEmpty();
        assertThat(store.findAll(WS, AssertionQuery.current().withKnownAsOf(T1), AssertionCursor.start(), 10).items())
            .hasSize(1);

        RelationAssertion audit = store.findAll(
            WS,
            new AssertionQuery(T3, true, null, Set.of(), null, null, true),
            AssertionCursor.start(),
            10
        ).items().get(0);
        assertThat(audit.status()).isEqualTo(AssertionStatus.RETRACTED);
        assertThat(audit.retractedAt()).isEqualTo(T2);
    }

    @Test
    void workspacesAreIsolated() {
        String other = "ws-2";
        store.append(assertion("a1", "shared-key", WS, "A", "B", T0, null, T0));
        store.append(assertion("b1", "shared-key", other, "A", "B", T0, null, T0));

        assertThat(store.find(WS, "a1")).isPresent();
        assertThat(store.find(other, "a1")).isEmpty();
        assertThat(store.findAll(WS, AssertionQuery.current(), AssertionCursor.start(), 10).items())
            .extracting(RelationAssertion::assertionId)
            .containsExactly("a1");
        assertThat(store.findAll(other, AssertionQuery.current(), AssertionCursor.start(), 10).items())
            .extracting(RelationAssertion::assertionId)
            .containsExactly("b1");
    }

    @Test
    void keysetPaginationIsStableAndComplete() {
        for (int i = 1; i <= 5; i++) {
            Instant at = T0.plusSeconds(i);
            store.append(assertion("a" + i, "k" + i, WS, "A", "B", at, null, at));
        }

        AssertionPage first = store.findAll(WS, AssertionQuery.current(), AssertionCursor.start(), 2);
        assertThat(first.items()).extracting(RelationAssertion::assertionId).containsExactly("a1", "a2");
        assertThat(first.hasMore()).isTrue();
        assertThat(first.nextCursor()).isEqualTo("a2");
        assertThat(first.totalIfKnown()).isEqualTo(5);

        AssertionPage second = store.findAll(
            WS,
            AssertionQuery.current(),
            new AssertionCursor(first.nextCursor()),
            2
        );
        assertThat(second.items()).extracting(RelationAssertion::assertionId).containsExactly("a3", "a4");
        assertThat(second.hasMore()).isTrue();

        AssertionPage third = store.findAll(
            WS,
            AssertionQuery.current(),
            new AssertionCursor(second.nextCursor()),
            2
        );
        assertThat(third.items()).extracting(RelationAssertion::assertionId).containsExactly("a5");
        assertThat(third.hasMore()).isFalse();
        assertThat(third.nextCursor()).isNull();
    }

    @Test
    void linkSupersedeIsIdempotentAndRejectsCycles() {
        store.append(assertion("a1", "k1", WS, "A", "B", T0, null, T0));
        store.append(assertion("a2", "k2", WS, "A", "B", T0, T2, T1));

        store.linkSupersede(WS, "op-1", "a1", "a2", T1, "CORRECTION");
        store.linkSupersede(WS, "op-2", "a1", "a2", T2, "CORRECTION");

        assertThat(store.linksInto(WS, "a1")).hasSize(1);
        assertThat(store.linksInto(WS, "a1").get(0).linkedAt()).isEqualTo(T1);
        assertThat(store.find(WS, "a1").orElseThrow().status()).isEqualTo(AssertionStatus.SUPERSEDED);

        assertThatThrownBy(() -> store.linkSupersede(WS, "op-3", "a2", "a1", T2, "CORRECTION"))
            .hasMessageContaining("cycle");
    }

    @Test
    void findActiveFactsGroupsSourcesAndMergesWindows() {
        store.append(assertion("a1", "k1", WS, "A", "B", T0, T2, T0));
        store.append(assertion("a2", "k2", WS, "A", "B", T1, T3, T1));
        store.append(assertion("a3", "k3", WS, "A", "C", T0, T2, T0));

        List<FactBinding> facts = store.findActiveFacts(
            WS,
            RELATION,
            Map.of("subject", "A"),
            null,
            T3
        );

        assertThat(facts).hasSize(2);
        FactBinding multiSource = facts.stream()
            .filter(fact -> fact.assertionIds().size() == 2)
            .findFirst()
            .orElseThrow();
        assertThat(multiSource.keyRoleValues()).containsEntry("SUBJECT", "a");
        assertThat(multiSource.activeWindows()).containsExactly(new TimeInterval(T0, T3, TimePrecision.UNKNOWN));
        assertThat(multiSource.assertionIds()).containsExactly("a1", "a2");

        FactBinding otherFact = facts.stream()
            .filter(fact -> fact.assertionIds().size() == 1)
            .findFirst()
            .orElseThrow();
        assertThat(otherFact.keyRoleValues()).containsEntry("SUBJECT", "a");
        assertThat(otherFact.activeWindows()).containsExactly(new TimeInterval(T0, T2, TimePrecision.UNKNOWN));
    }

    @Test
    void findAdjacentRespectsDirectionAndRelationTypeFilter() {
        store.append(assertion("a1", "k1", WS, "A", "B", T0, null, T0));

        assertThat(store.findAdjacent(WS, "a", Direction.OUT, RELATION,
            AssertionQuery.current(), AssertionCursor.start(), 10).items()).hasSize(1);
        assertThat(store.findAdjacent(WS, "a", Direction.IN, RELATION,
            AssertionQuery.current(), AssertionCursor.start(), 10).items()).isEmpty();
        assertThat(store.findAdjacent(WS, "b", Direction.IN, null,
            AssertionQuery.current(), AssertionCursor.start(), 10).items()).hasSize(1);
    }

    @Test
    void symmetricAssertionsSatisfyEitherDirectionFromEitherEndpoint() {
        List<AssertionParticipant> participants = List.of(
            new AssertionParticipant(AssertionParticipant.SUBJECT, "zoe", 0, "Person"),
            new AssertionParticipant(AssertionParticipant.OBJECT, "adam", 0, "Person")
        );
        store.append(RelationAssertion.builder()
            .assertionId("s1")
            .factId(FactIdentity.factId(WS, "knows", Directionality.SYMMETRIC, participants))
            .idempotencyKey("ks1")
            .workspaceId(WS)
            .relationType("knows")
            .directionality(Directionality.SYMMETRIC)
            .participants(participants)
            .validFrom(T0)
            .recordedAt(T0)
            .build());

        for (Direction direction : List.of(Direction.OUT, Direction.IN)) {
            assertThat(store.findAdjacent(WS, "zoe", direction, "knows",
                AssertionQuery.current(), AssertionCursor.start(), 10).items()).hasSize(1);
            assertThat(store.findAdjacent(WS, "adam", direction, "knows",
                AssertionQuery.current(), AssertionCursor.start(), 10).items()).hasSize(1);
        }
    }

    @Test
    void nestedAttributesAreDeeplyImmutableAfterAppend() {
        List<Object> tags = new ArrayList<>(List.of("history"));
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("tags", tags);
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("meta", meta);

        RelationAssertion stored = store.append(
            assertion("a1", "k1", WS, "A", "B", T0, null, T0).toBuilder()
                .attributes(attributes)
                .build()
        );
        tags.add("mutated");
        attributes.put("extra", true);

        assertThat(stored.attributes()).containsOnlyKeys("meta");
        @SuppressWarnings("unchecked")
        Map<String, Object> storedMeta = (Map<String, Object>) stored.attributes().get("meta");
        @SuppressWarnings("unchecked")
        List<Object> storedTags = (List<Object>) storedMeta.get("tags");
        assertThat(storedTags).containsExactly("history");
        assertThatThrownBy(() -> storedTags.add("mutated")).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> storedMeta.put("extra", true)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void typedIdempotencyKeysKeepChangedAttributesAsSeparateAssertions() {
        RelationAssertion numeric = keyed("a1", Map.<String, Object>of("amount", 1L));
        assertThat(store.append(numeric).assertionId()).isEqualTo("a1");

        RelationAssertion duplicate = keyed("a2", Map.<String, Object>of("amount", 1L));
        assertThat(store.append(duplicate).assertionId()).isEqualTo("a1");
        assertThat(store.find(WS, "a2")).isEmpty();

        RelationAssertion textual = keyed("a3", Map.<String, Object>of("amount", "1"));
        assertThat(textual.idempotencyKey()).isNotEqualTo(numeric.idempotencyKey());
        store.append(textual);

        assertThat(store.find(WS, "a3")).isPresent();
        assertThat(store.findByFact(WS, numeric.factId(), AssertionQuery.current(),
            AssertionCursor.start(), 10).items()).hasSize(2);
    }

    @Test
    void directSupersedeLinkRecordingRejectsInvalidTopologies() {
        store.append(assertion("a1", "k1", WS, "A", "B", T0, null, T0));
        store.append(assertion("a2", "k2", WS, "A", "B", T0, null, T0));
        store.append(assertion("c1", "k3", WS, "A", "C", T0, null, T0));

        assertThatThrownBy(() ->
            store.record(new AssertionLinkStore.SupersedeLink(WS, "missing", "a1", T1, "reason", "op-1")))
            .isInstanceOfSatisfying(TemporalValidationException.class,
                ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.CORRECTION_TARGET_MISSING));
        assertThatThrownBy(() ->
            store.record(new AssertionLinkStore.SupersedeLink(WS, "a1", "a1", T1, "reason", "op-2")))
            .isInstanceOfSatisfying(TemporalValidationException.class,
                ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.CORRECTION_CYCLE));
        assertThatThrownBy(() ->
            store.record(new AssertionLinkStore.SupersedeLink(WS, "a1", "c1", T1, "reason", "op-3")))
            .isInstanceOfSatisfying(TemporalValidationException.class,
                ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.CORRECTION_SCOPE_MISMATCH));

        store.record(new AssertionLinkStore.SupersedeLink(WS, "a1", "a2", T1, "reason", "op-4"));
        assertThat(store.isLinked(WS, "a1", "a2")).isTrue();
        assertThatThrownBy(() ->
            store.record(new AssertionLinkStore.SupersedeLink(WS, "a2", "a1", T2, "reason", "op-5")))
            .isInstanceOfSatisfying(TemporalValidationException.class,
                ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.CORRECTION_CYCLE));
    }

    private RelationAssertion keyed(String assertionId, Map<String, Object> attributes) {
        List<AssertionParticipant> participants = List.of(
            new AssertionParticipant(AssertionParticipant.SUBJECT, "A", 0, "Person"),
            new AssertionParticipant(AssertionParticipant.OBJECT, "B", 0, "Company")
        );
        return RelationAssertion.builder()
            .assertionId(assertionId)
            .factId(FactIdentity.factId(WS, RELATION, Directionality.DIRECTED, participants))
            .idempotencyKey(FactIdentity.idempotencyKey(
                WS, RELATION, participants, "doc-1", "chunk-1", null, T0, null, "same", attributes
            ))
            .workspaceId(WS)
            .relationType(RELATION)
            .directionality(Directionality.DIRECTED)
            .participants(participants)
            .validFrom(T0)
            .recordedAt(T0)
            .attributes(attributes)
            .build();
    }

    private static RelationAssertion assertion(
        String assertionId,
        String idempotencyKey,
        String workspaceId,
        String subject,
        String object,
        Instant validFrom,
        Instant validTo,
        Instant recordedAt,
        String... supersedes
    ) {
        List<AssertionParticipant> participants = List.of(
            new AssertionParticipant(AssertionParticipant.SUBJECT, subject, 0, "Person"),
            new AssertionParticipant(AssertionParticipant.OBJECT, object, 0, "Company")
        );
        return RelationAssertion.builder()
            .assertionId(assertionId)
            .factId(FactIdentity.factId(workspaceId, RELATION, Directionality.DIRECTED, participants))
            .idempotencyKey(idempotencyKey)
            .workspaceId(workspaceId)
            .relationType(RELATION)
            .directionality(Directionality.DIRECTED)
            .participants(participants)
            .validFrom(validFrom)
            .validTo(validTo)
            .recordedAt(recordedAt)
            .supersedesAssertionIds(List.of(supersedes))
            .build();
    }
}
