package io.github.lightrag.indexing;

import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.DocumentValidityPolicy;
import io.github.lightrag.temporal.TemporalProfile;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.extraction.AssertionExtractionContract;
import io.github.lightrag.temporal.extraction.ExtractedAssertion;
import io.github.lightrag.types.ExtractedRelation;
import io.github.lightrag.types.Span;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TemporalAssertionValidatorTest {
    private static final Instant NOW = Instant.parse("2026-10-28T00:00:00Z");
    private final TemporalAssertionValidator validator = new TemporalAssertionValidator();
    private final AssertionExtractionContract contract = AssertionExtractionContract.of("ws", "v1",
        List.of(new AssertionExtractionContract.RelationContract("owns", Directionality.DIRECTED,
            TemporalProfile.stateWindow(TimePrecision.DAY))), DocumentValidityPolicy.defaults());

    @Test
    void bindsEquivalentChineseDateAndPreservesUtf16Offsets() {
        String text = "📘 A owns B since 2024年1月2日.";
        var relation = dated("2024-01-02", "2024年1月2日", text.substring(3), null);
        var located = validator.locate(text, List.of(relation)).get(relation);
        var result = validate(relation, located);
        assertThat(located.span()).isEqualTo(new Span(3, text.length()));
        assertThat(result.unsupported()).isFalse();
        assertThat(result.time().validFrom()).isEqualTo(Instant.parse("2024-01-02T00:00:00Z"));
    }

    @Test
    void offsetDateTimeKeepsItsInstantInsteadOfTruncatingToADate() {
        String quote = "2024-01-02T09:30:00+08:00";
        String text = "A owns B since " + quote;
        var relation = dated("2024-01-02T01:30:00Z", quote, text, null);
        assertThat(validate(relation, validator.locate(text, List.of(relation)).get(relation))
            .time().validFrom()).isEqualTo(Instant.parse("2024-01-02T01:30:00Z"));
    }

    @Test
    void repeatedQuoteRequiresAValidExplicitSpan() {
        String fragment = "A owns B since 2024-01-02.";
        String text = fragment + " " + fragment;
        var absent = dated("2024-01-02", "2024-01-02", fragment, new Span(-1, 2));
        assertThat(validator.locate(text, List.of(absent))).isEmpty();
        var explicit = dated("2024-01-02", "2024-01-02", fragment, new Span(0, fragment.length()));
        assertThat(validate(explicit, validator.locate(text, List.of(explicit)).get(explicit)).unsupported()).isFalse();
    }

    @Test
    void narrowsBroadExplicitSpanBeforeCheckingAdjacentFactOverlap() {
        String first = "A owns B since 2024-01-02.";
        String second = "B owns C since 2025-03-04.";
        String text = first + " " + second;
        var broad = dated("2024-01-02", "2024-01-02", first,
            new Span(0, first.length() + 5));
        var adjacent = new ExtractedRelation("B", "C", "owns", "", 1.0d, Map.of(),
            "2025-03-04", null, "2025-03-04", null, second, null);
        var located = validator.locate(text, List.of(broad, adjacent));

        assertThat(located.get(broad).span()).isEqualTo(new Span(0, first.length()));
        assertThat(located.get(broad).explicit()).isTrue();
        assertThat(located.get(broad).ambiguous()).isFalse();
        assertThat(located.get(adjacent).ambiguous()).isFalse();
        assertThat(validate(broad, located.get(broad)).unsupported()).isFalse();
        assertThat(validate(adjacent, located.get(adjacent)).unsupported()).isFalse();
    }

    @Test
    void rejectsBroadExplicitSpanContainingMultipleOccurrencesOfTheSameQuote() {
        String fragment = "A owns B since 2024-01-02.";
        String text = fragment + " " + fragment;
        var relation = dated("2024-01-02", "2024-01-02", fragment, new Span(0, text.length()));
        assertThat(validator.locate(text, List.of(relation))).isEmpty();
    }

    @Test
    void overlappingFragmentsLoseDatesOnBothRelations() {
        String text = "A owns B since 2024-01-02; B owns C.";
        var first = dated("2024-01-02", "2024-01-02", text, null);
        var second = new ExtractedRelation("B", "C", "owns", "", 1.0d, Map.of(),
            "2024-01-02", null, "2024-01-02", null, text, null);
        var located = validator.locate(text, List.of(first, second));
        assertThat(validate(first, located.get(first)).unsupported()).isTrue();
        assertThat(validate(second, located.get(second)).time().timeUnknown()).isTrue();
    }

    @Test
    void rejectsBorrowedMismatchedInvalidRelativeAndEmptyDateQuotes() {
        String text = "A owns B since 2024-01-02.";
        for (var relation : List.of(
            dated("2024-01-03", "2024-01-02", text, null),
            dated("2024-02-30", "2024-02-30", "A owns B on 2024-02-30", null),
            dated("一年内", "一年内", "A owns B 一年内", null),
            dated("2024-01-02", "", text, null),
            dated("2024-01-02", "2024-01-02", "A owns B", null)
        )) {
            var located = validator.locate(text, List.of(relation)).get(relation);
            var result = validate(relation, located);
            assertThat(result.unsupported()).isTrue();
            assertThat(result.time().timeUnknown()).isTrue();
            assertThat(result.time().validFrom()).isNull();
        }
    }

    @Test
    void missingDatesRemainUnknownWithoutIncreasingUnsupportedCount() {
        var relation = new ExtractedRelation("A", "B", "owns", "", 1.0d);
        var result = validate(relation, null);
        assertThat(result.unsupported()).isFalse();
        assertThat(result.time().timeUnknown()).isTrue();
    }

    private TemporalAssertionValidator.Result validate(ExtractedRelation relation,
        TemporalAssertionValidator.LocatedEvidence evidence) {
        var base = ExtractedAssertion.builder().relationType("owns").subject("A", null).object("B", null)
            .referenceTime(NOW).build();
        return validator.validate(relation, evidence, base, contract, null, NOW);
    }

    @Test
    void keepsAnExplicitExclusiveEndFromTheVerifiedFragment() {
        String text = "自2026年1月1日至2026年7月1日（不含结束日），A owns B。";
        var relation = new ExtractedRelation("A", "B", "owns", "", 1.0d, Map.of(),
            "2026-01-01", "2026-07-01", "2026年1月1日", "2026年7月1日", text, null);
        var located = validator.locate(text, List.of(relation)).get(relation);
        var result = validate(relation, located);
        assertThat(result.unsupported()).isFalse();
        assertThat(result.time().timeUnknown()).isFalse();
        assertThat(result.time().validTo()).isEqualTo(Instant.parse("2026-07-01T00:00:00Z"));
    }

    @Test
    void doesNotBorrowAnExclusiveQualifierFromAnotherDateOrFragment() {
        String fragment = "自2026年1月1日至2026年7月1日，A owns B。";
        String text = fragment + "另有2026年8月1日（不含结束日）的期限。";
        var relation = new ExtractedRelation("A", "B", "owns", "", 1.0d, Map.of(),
            "2026-01-01", "2026-07-01", "2026年1月1日", "2026年7月1日", fragment, null);
        var located = validator.locate(text, List.of(relation)).get(relation);
        var result = validate(relation, located);
        assertThat(result.unsupported()).isFalse();
        assertThat(result.time().validTo()).isEqualTo(Instant.parse("2026-07-02T00:00:00Z"));
    }

    @Test
    void acceptsAVerbatimEndDateThatIncludesItsBoundaryQualifier() {
        String text = "自2026年2月1日起至2026年10月1日（不含结束日），A owns B。";
        var relation = new ExtractedRelation("A", "B", "owns", "", 1.0d, Map.of(),
            "2026年2月1日", "2026年10月1日（不含结束日）", "2026年2月1日", "2026年10月1日（不含结束日）", text, null);
        var result = validate(relation, validator.locate(text, List.of(relation)).get(relation));
        assertThat(result.unsupported()).isFalse();
        assertThat(result.time().validTo()).isEqualTo(Instant.parse("2026-10-01T00:00:00Z"));
    }

    @Test
    void acceptsVerbatimDateQuotesWrappedInSentenceDecorations() {
        String text = "自2026年1月1日起，A owns B。";
        var relation = new ExtractedRelation("A", "B", "owns", "", 1.0d, Map.of(),
            "2026年1月1日", null, "自2026年1月1日起", null, text, null);
        var result = validate(relation, validator.locate(text, List.of(relation)).get(relation));
        assertThat(result.unsupported()).isFalse();
        assertThat(result.time().timeUnknown()).isFalse();
        assertThat(result.time().validFrom()).isEqualTo(Instant.parse("2026-01-01T00:00:00Z"));
    }

    @Test
    void keepsAnExclusiveEndThatLivesInsideTheVerbatimEndQuote() {
        String text = "自2025年1月1日起至2026年1月1日（不含结束日），A owns B。";
        var relation = new ExtractedRelation("A", "B", "owns", "", 1.0d, Map.of(),
            "2025年1月1日", "2026年1月1日",
            "自2025年1月1日起", "至2026年1月1日（不含结束日）", text, null);
        var result = validate(relation, validator.locate(text, List.of(relation)).get(relation));
        assertThat(result.unsupported()).isFalse();
        assertThat(result.time().timeUnknown()).isFalse();
        assertThat(result.time().validFrom()).isEqualTo(Instant.parse("2025-01-01T00:00:00Z"));
        assertThat(result.time().validTo()).isEqualTo(Instant.parse("2026-01-01T00:00:00Z"));
    }

    @Test
    void doesNotTrustAnExclusiveQualifierInventedByTheModel() {
        String text = "自2026年2月1日起至2026年10月1日，A owns B。";
        var relation = new ExtractedRelation("A", "B", "owns", "", 1.0d, Map.of(),
            "2026年2月1日", "2026年10月1日 (exclusive)", "2026年2月1日", "2026年10月1日", text, null);
        var result = validate(relation, validator.locate(text, List.of(relation)).get(relation));
        assertThat(result.unsupported()).isTrue();
        assertThat(result.time().timeUnknown()).isTrue();
    }

    private static ExtractedRelation dated(String value, String quote, String fragment, Span span) {
        return new ExtractedRelation("A", "B", "owns", "", 1.0d, Map.of(), value, null,
            quote, null, fragment, span);
    }
}
