package io.github.lightrag.temporal;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TemporalSharedDomainTest {

    private static final String WS = "ws-contract";
    private static final String OTHER_WS = "ws-contract-other";
    private static final Instant START = Instant.parse("2023-01-01T00:00:00Z");
    private static final Instant END = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant NEXT = Instant.parse("2025-01-01T00:00:00Z");

    @Test
    void edgeIdentityIsDirectionPredicateAndWorkspaceScoped() {
        String forward = FactIdentity.edgeId(WS, "works_at", Directionality.DIRECTED, "person:a", "org:b");
        String reversed = FactIdentity.edgeId(WS, "works_at", Directionality.DIRECTED, "org:b", "person:a");
        String otherPredicate = FactIdentity.edgeId(WS, "employs", Directionality.DIRECTED, "person:a", "org:b");
        String otherWorkspace = FactIdentity.edgeId(OTHER_WS, "works_at", Directionality.DIRECTED, "person:a", "org:b");

        assertThat(forward).startsWith(FactIdentity.EDGE_ID_PREFIX);
        assertThat(forward).isNotEqualTo(reversed);
        assertThat(forward).isNotEqualTo(otherPredicate);
        assertThat(forward).isNotEqualTo(otherWorkspace);

        assertThatThrownBy(() ->
            FactIdentity.edgeId(WS, "works_at", Directionality.DIRECTED, "person:a", "person:a"))
            .isInstanceOfSatisfying(TemporalValidationException.class,
                ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.TEMPORAL_INVALID_INTERVAL));
    }

    @Test
    void symmetricPredicatesNormalizeEndpointOrder() {
        String lower = FactIdentity.edgeId(WS, "knows", Directionality.SYMMETRIC, "person:a", "person:b");
        String upper = FactIdentity.edgeId(WS, "knows", Directionality.SYMMETRIC, "Person:B", "person:A ");

        assertThat(lower).isEqualTo(upper);
        assertThat(FactIdentity.edgeId(WS, "knows", Directionality.UNDIRECTED, "person:b", "person:a"))
            .isEqualTo(lower);
        // Directionality is a property of the predicate, not of the edge identity.
        assertThat(FactIdentity.edgeId(WS, "knows", Directionality.DIRECTED, "person:a", "person:b"))
            .isEqualTo(lower);
        assertThat(FactIdentity.factId(WS, "knows", Directionality.SYMMETRIC, List.of(
            new AssertionParticipant(AssertionParticipant.SUBJECT, "person:a", 0, "Person"),
            new AssertionParticipant(AssertionParticipant.OBJECT, "person:b", 0, "Person"))))
            .isNotEqualTo(FactIdentity.factId(WS, "knows", Directionality.DIRECTED, List.of(
                new AssertionParticipant(AssertionParticipant.SUBJECT, "person:a", 0, "Person"),
                new AssertionParticipant(AssertionParticipant.OBJECT, "person:b", 0, "Person"))));
    }

    @Test
    void factGroupIdResolvesAliasesWithoutRewritingFactId() {
        List<AssertionParticipant> original = List.of(
            new AssertionParticipant(AssertionParticipant.SUBJECT, "person:a", 0, "Person"),
            new AssertionParticipant(AssertionParticipant.OBJECT, "org:b", 0, "Organization"));
        List<AssertionParticipant> canonical = List.of(
            new AssertionParticipant(AssertionParticipant.SUBJECT, "person:canonical", 0, "Person"),
            new AssertionParticipant(AssertionParticipant.OBJECT, "org:b", 0, "Organization"));
        Function<String, String> aliases = Map.of("person:a", "person:canonical")::get;

        String factId = FactIdentity.factId(WS, "works_at", Directionality.DIRECTED, original);

        assertThat(FactIdentity.factId(WS, "works_at", Directionality.DIRECTED, original)).isEqualTo(factId);
        assertThat(FactIdentity.factGroupId(WS, "works_at", Directionality.DIRECTED, original, aliases))
            .isEqualTo(FactIdentity.factId(WS, "works_at", Directionality.DIRECTED, canonical));
        assertThat(FactIdentity.factGroupId(WS, "works_at", Directionality.DIRECTED, original, Function.identity()))
            .isEqualTo(factId);
    }

    @Test
    void halfOpenIntervalsAndMergingFollowTheContract() {
        TimeInterval first = new TimeInterval(START, END, TimePrecision.DAY);
        TimeInterval adjacent = new TimeInterval(END, NEXT, TimePrecision.DAY);
        TimeInterval detached = new TimeInterval(NEXT, null, TimePrecision.DAY);

        assertThat(first.contains(START)).isTrue();
        assertThat(first.contains(END)).isFalse();
        assertThat(first.overlaps(END, NEXT)).isFalse();
        assertThat(first.overlaps(Instant.parse("2023-12-31T00:00:00Z"), NEXT)).isTrue();

        assertThat(TemporalIntervals.merge(List.of(first, adjacent)))
            .containsExactly(new TimeInterval(START, NEXT, TimePrecision.DAY));
        assertThat(TemporalIntervals.merge(List.of(first, detached)))
            .containsExactly(first, detached);
        assertThat(TemporalIntervals.intersect(first, adjacent)).isNull();
        assertThat(TemporalIntervals.merge(List.of(
            new TimeInterval(START, END, TimePrecision.YEAR),
            new TimeInterval(END, NEXT, TimePrecision.DAY)
        ))).containsExactly(new TimeInterval(START, NEXT, TimePrecision.YEAR));
    }

    @Test
    void precisionBucketsNormalizeTextDates() {
        Instant anchor = Instant.parse("2023-06-15T10:30:00Z");

        assertThat(TemporalIntervals.bucket(anchor, TimePrecision.YEAR, ZoneOffset.UTC))
            .isEqualTo(new TimeInterval(
                Instant.parse("2023-01-01T00:00:00Z"),
                Instant.parse("2024-01-01T00:00:00Z"),
                TimePrecision.YEAR));
        assertThat(TemporalIntervals.bucket(anchor, TimePrecision.MONTH, ZoneOffset.UTC))
            .isEqualTo(new TimeInterval(
                Instant.parse("2023-06-01T00:00:00Z"),
                Instant.parse("2023-07-01T00:00:00Z"),
                TimePrecision.MONTH));
        assertThat(TemporalIntervals.bucket(anchor, TimePrecision.DAY, ZoneOffset.UTC).contains(anchor)).isTrue();
    }

    @Test
    void temporalSpecDefaultsToInForceAndNoneDisablesEveryFilter() {
        TemporalQuerySpec defaults = TemporalQuerySpec.current();
        TemporalQuerySpec legacy = TemporalQuerySpec.none();

        assertThat(defaults.documentStatusFilter()).isEqualTo(DocumentStatusFilter.IN_FORCE);
        assertThat(defaults.disablesAllFilters()).isFalse();
        assertThat(legacy.disablesAllFilters()).isTrue();
        assertThat(legacy.timeUnknownPolicy()).isEqualTo(TimeUnknownPolicy.INCLUDE);
        assertThat(legacy.documentStatusFilter()).isEqualTo(DocumentStatusFilter.ANY);
        assertThat(legacy.documentSelection()).isEqualTo(DocumentSelection.ALL);
    }

    @Test
    void latestInForceRequiresScopeAndRejectsRanges() {
        assertThatThrownBy(() -> TemporalQuerySpec.builder()
            .asOf(Instant.parse("2026-01-01T00:00:00Z"))
            .documentSelection(DocumentSelection.LATEST_IN_FORCE)
            .build())
            .isInstanceOfSatisfying(TemporalValidationException.class,
                ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.SCOPE_REQUIRED));

        assertThatThrownBy(() -> TemporalQuerySpec.builder()
            .from(START)
            .to(END)
            .documentSelection(DocumentSelection.LATEST_IN_FORCE)
            .documentScope(DocumentScope.family("family-1"))
            .build())
            .isInstanceOfSatisfying(TemporalValidationException.class,
                ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.LATEST_IN_FORCE_REQUIRES_AS_OF));

        assertThatThrownBy(() -> TemporalQuerySpec.builder().asOf(START).from(END).to(NEXT).build())
            .isInstanceOfSatisfying(TemporalValidationException.class,
                ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.TEMPORAL_ASOF_RANGE_EXCLUSIVE));
    }

    @Test
    void relationAssertionValidatesAssignedFieldsAfterConstruction() {
        RelationAssertion known = baseAssertion().validFrom(START).validTo(END).build();
        assertThat(known.validFrom()).isEqualTo(START);
        assertThat(known.validTo()).isEqualTo(END);
        assertThat(known.timeUnknown()).isFalse();

        assertThatThrownBy(() -> baseAssertion().timeUnknown(true).validFrom(START).build())
            .isInstanceOfSatisfying(TemporalValidationException.class,
                ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.TEMPORAL_UNKNOWN_WITH_INTERVAL));
    }

    @Test
    void idempotencyKeyKeepsTypedCaseDelimiterAndNestedValuesDistinct() {
        List<AssertionParticipant> participants = List.of(
            new AssertionParticipant(AssertionParticipant.SUBJECT, "person:a", 0, "Person"),
            new AssertionParticipant(AssertionParticipant.OBJECT, "org:b", 0, "Organization")
        );

        assertThat(idempotencyKey(participants, Map.<String, Object>of("amount", 1L), "same", null))
            .isNotEqualTo(idempotencyKey(participants, Map.<String, Object>of("amount", "1"), "same", null));
        assertThat(idempotencyKey(participants, Map.<String, Object>of("code", "ABC"), "same", null))
            .isNotEqualTo(idempotencyKey(participants, Map.<String, Object>of("code", "abc"), "same", null));
        assertThat(idempotencyKey(participants, Map.<String, Object>of("code", " abc "), "same", null))
            .isNotEqualTo(idempotencyKey(participants, Map.<String, Object>of("code", "abc"), "same", null));
        assertThat(idempotencyKey(participants, Map.<String, Object>of("code", "a|b"), "same", null))
            .isNotEqualTo(idempotencyKey(participants, Map.<String, Object>of("code", List.of("a", "b")), "same", null));
        assertThat(idempotencyKey(participants, Map.<String, Object>of("code", "a|b"), "same", null))
            .isNotEqualTo(idempotencyKey(participants, Map.<String, Object>of("code|a", "b"), "same", null));
        assertThat(idempotencyKey(participants, Map.<String, Object>of("meta", Map.of("n", 1L)), "same", null))
            .isNotEqualTo(idempotencyKey(participants, Map.<String, Object>of("meta", Map.of("n", "1")), "same", null));
        assertThat(idempotencyKey(participants, Map.of(), "Description", null))
            .isNotEqualTo(idempotencyKey(participants, Map.of(), "description", null));
        assertThat(idempotencyKey(participants, Map.of(), "same", "revision-1"))
            .isNotEqualTo(idempotencyKey(participants, Map.of(), "same", "revision-2"));
        assertThat(idempotencyKey(participants, Map.of(), "same", "revision-1"))
            .isEqualTo(idempotencyKey(participants, Map.of(), "same", "revision-1"));
    }

    private static String idempotencyKey(
        List<AssertionParticipant> participants,
        Map<String, Object> attributes,
        String description,
        String sourceRevisionId
    ) {
        return FactIdentity.idempotencyKey(
            WS, "works_at", participants, "doc-1", "chunk-1", sourceRevisionId,
            START, END, description, attributes
        );
    }

    private static RelationAssertion.Builder baseAssertion() {
        return RelationAssertion.builder()
            .assertionId("assertion-1")
            .factId("fact-1")
            .idempotencyKey("idem-1")
            .workspaceId(WS)
            .relationType("works_at")
            .addParticipant(new AssertionParticipant(AssertionParticipant.SUBJECT, "person:a", 0, "Person"))
            .addParticipant(new AssertionParticipant(AssertionParticipant.OBJECT, "org:b", 0, "Organization"))
            .recordedAt(Instant.parse("2023-01-01T00:00:00Z"));
    }
}
