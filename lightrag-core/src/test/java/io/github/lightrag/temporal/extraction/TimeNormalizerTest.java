package io.github.lightrag.temporal.extraction;

import io.github.lightrag.temporal.AssertionEvidence;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.DocumentValidityPolicy;
import io.github.lightrag.temporal.DocumentValiditySnapshot;
import io.github.lightrag.temporal.MissingValidityBehavior;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalProfile;
import io.github.lightrag.temporal.TemporalProfileKind;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.ValidityRequirement;
import io.github.lightrag.temporal.ValiditySource;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class TimeNormalizerTest {

    private static final Instant RECORDED_AT = Instant.parse("2024-06-01T00:00:00Z");
    private static final TemporalProfile STATE_REQUIRED = new TemporalProfile(
        TemporalProfileKind.STATE_WINDOW,
        ValidityRequirement.REQUIRED,
        TimePrecision.DAY,
        true,
        false,
        ValiditySource.ASSERTION_ONLY,
        Set.of()
    );
    private static final TemporalProfile EVENT_DAY = new TemporalProfile(
        TemporalProfileKind.EVENT_BUCKET,
        ValidityRequirement.REQUIRED,
        TimePrecision.DAY,
        false,
        false,
        ValiditySource.ASSERTION_ONLY,
        Set.of()
    );
    private static final TemporalProfile DOCUMENT_REQUIRED = new TemporalProfile(
        TemporalProfileKind.STATE_WINDOW,
        ValidityRequirement.REQUIRED,
        TimePrecision.DAY,
        true,
        true,
        ValiditySource.DOCUMENT_ONLY,
        Set.of(DocumentType.LAW)
    );

    private final TimeNormalizer normalizer = new TimeNormalizer();

    @Test
    void normalizesIsoDayInShanghai() {
        NormalizedTime time = normalizer.normalize(
            assertion("works_for", "2024-01-01", null), contract(), null, RECORDED_AT
        );

        assertThat(time.validFrom()).isEqualTo(Instant.parse("2023-12-31T16:00:00Z"));
        assertThat(time.validTo()).isNull();
        assertThat(time.precision()).isEqualTo(TimePrecision.DAY);
        assertThat(time.timeZone()).isEqualTo("Asia/Shanghai");
        assertThat(time.timeUnknown()).isFalse();
        assertThat(time.timeKind()).isEqualTo(TimeKind.STATE);
    }

    @Test
    void honorsExplicitExclusiveEndForSeparateBoundsAndRanges() {
        for (String to : List.of("2026年7月1日（不含结束日）", "2026-07-01 (exclusive)", "2026年7月1日之前")) {
            NormalizedTime time = normalizer.normalize(
                assertion("works_for", "2026-01-01", to), contract(), null, RECORDED_AT
            );
            assertThat(time.validTo()).isEqualTo(Instant.parse("2026-06-30T16:00:00Z"));
            assertThat(time.textValidTo()).isEqualTo(time.validTo());
            assertThat(time.timeUnknown()).isFalse();
        }
        NormalizedTime range = normalizer.normalize(
            assertion("works_for", "2026年1月1日至2026年7月1日（不含结束日）", null),
            contract(), null, RECORDED_AT
        );
        assertThat(range.validTo()).isEqualTo(Instant.parse("2026-06-30T16:00:00Z"));
        NormalizedTime offset = normalizer.normalize(
            assertion("works_for", "2026-01-01T00:00:00+08:00", "2026-07-01T03:00:00+08:00 (exclusive)"),
            contract(), null, RECORDED_AT
        );
        assertThat(offset.validTo()).isEqualTo(Instant.parse("2026-06-30T19:00:00Z"));
    }

    @Test
    void normalizesIsoMonthAndYearPrecision() {
        NormalizedTime month = normalizer.normalize(
            assertion("works_for", "2024-01", null), contract(), null, RECORDED_AT
        );
        NormalizedTime year = normalizer.normalize(
            assertion("works_for", "2024", null), contract(), null, RECORDED_AT
        );

        assertThat(month.validFrom()).isEqualTo(Instant.parse("2023-12-31T16:00:00Z"));
        assertThat(month.precision()).isEqualTo(TimePrecision.MONTH);
        assertThat(year.validFrom()).isEqualTo(Instant.parse("2023-12-31T16:00:00Z"));
        assertThat(year.precision()).isEqualTo(TimePrecision.YEAR);
    }

    @Test
    void normalizesChineseDatesAndEnforcementPhrases() {
        NormalizedTime day = normalizer.normalize(
            assertion("works_for", "2024年1月1日", null), contract(), null, RECORDED_AT
        );
        NormalizedTime month = normalizer.normalize(
            assertion("works_for", "2024年1月", null), contract(), null, RECORDED_AT
        );
        NormalizedTime phrase = normalizer.normalize(
            assertion("works_for", "自2024年1月1日起施行", null), contract(), null, RECORDED_AT
        );

        assertThat(day.validFrom()).isEqualTo(Instant.parse("2023-12-31T16:00:00Z"));
        assertThat(day.precision()).isEqualTo(TimePrecision.DAY);
        assertThat(month.validFrom()).isEqualTo(Instant.parse("2023-12-31T16:00:00Z"));
        assertThat(month.precision()).isEqualTo(TimePrecision.MONTH);
        assertThat(phrase.validFrom()).isEqualTo(Instant.parse("2023-12-31T16:00:00Z"));
    }

    @Test
    void normalizesInclusiveEndDateToExclusiveBucketEnd() {
        NormalizedTime time = normalizer.normalize(
            assertion("works_for", "2024年1月1日", "至2025年12月31日"), contract(), null, RECORDED_AT
        );

        assertThat(time.validFrom()).isEqualTo(Instant.parse("2023-12-31T16:00:00Z"));
        assertThat(time.validTo()).isEqualTo(Instant.parse("2025-12-31T16:00:00Z"));
    }

    @Test
    void keepsOpenEndedExpressionsOpen() {
        NormalizedTime toPresent = normalizer.normalize(
            assertion("works_for", "2024-01-01", "至今"), contract(), null, RECORDED_AT
        );
        NormalizedTime longTerm = normalizer.normalize(
            assertionBuilder("works_for", "长期有效", null).referenceTime(RECORDED_AT).build(),
            contract(),
            null,
            RECORDED_AT
        );

        assertThat(toPresent.validFrom()).isEqualTo(Instant.parse("2023-12-31T16:00:00Z"));
        assertThat(toPresent.validTo()).isNull();
        assertThat(longTerm.validFrom()).isEqualTo(Instant.parse("2024-05-31T16:00:00Z"));
        assertThat(longTerm.validTo()).isNull();
        assertThat(longTerm.timeUnknown()).isFalse();
    }

    @Test
    void anchorsRelativeWindowsAtReferenceTime() {
        NormalizedTime time = normalizer.normalize(
            assertionBuilder("works_for", "三年内", null)
                .referenceTime(Instant.parse("2024-01-10T00:00:00Z"))
                .build(),
            contract(),
            null,
            RECORDED_AT
        );

        assertThat(time.validFrom()).isEqualTo(Instant.parse("2024-01-09T16:00:00Z"));
        assertThat(time.validTo()).isEqualTo(Instant.parse("2027-01-09T16:00:00Z"));
        assertThat(time.precision()).isEqualTo(TimePrecision.DAY);
        assertThat(time.timeUnknown()).isFalse();
    }

    @Test
    void relativeWithoutReferenceTimeIsUnknown() {
        NormalizedTime time = normalizer.normalize(
            assertion("works_for", "5年内", null), contract(), null, RECORDED_AT
        );

        assertThat(time.timeUnknown()).isTrue();
        assertThat(time.validFrom()).isNull();
        assertThat(time.diagnostics()).extracting(ExtractionDiagnostic::code)
            .contains(TemporalDiagnostics.EXTRACTION_TIME_REQUIRED);
    }

    @Test
    void missingExpressionIsUnknownAndRequired() {
        NormalizedTime time = normalizer.normalize(
            assertion("works_for", null, null), contract(), null, RECORDED_AT
        );

        assertThat(time.timeUnknown()).isTrue();
        assertThat(time.validFrom()).isNull();
        assertThat(time.validTo()).isNull();
        assertThat(time.timeKind()).isEqualTo(TimeKind.STATE);
        assertThat(time.diagnostics()).extracting(ExtractionDiagnostic::code)
            .contains(TemporalDiagnostics.EXTRACTION_TIME_REQUIRED);
    }

    @Test
    void eventUsesPrecisionBucket() {
        NormalizedTime time = normalizer.normalize(
            assertion("joined_on", "2024-05-06", null),
            eventContract(),
            null,
            RECORDED_AT
        );

        assertThat(time.timeKind()).isEqualTo(TimeKind.EVENT);
        assertThat(time.validFrom()).isEqualTo(Instant.parse("2024-05-05T16:00:00Z"));
        assertThat(time.validTo()).isEqualTo(Instant.parse("2024-05-06T16:00:00Z"));
        assertThat(time.precision()).isEqualTo(TimePrecision.DAY);
        assertThat(time.textValidFrom()).isEqualTo(time.validFrom());
        assertThat(time.textValidTo()).isEqualTo(time.validTo());
    }

    @Test
    void documentOnlyIgnoresTextTimeButKeepsItForAudit() {
        DocumentValiditySnapshot snapshot = snapshot(
            Instant.parse("2020-01-01T00:00:00Z"),
            Instant.parse("2025-01-01T00:00:00Z")
        );
        NormalizedTime time = normalizer.normalize(
            assertion("policy_applies_to", "2024-01-01", null),
            documentContract(),
            snapshot,
            RECORDED_AT
        );

        assertThat(time.validitySource()).isEqualTo(ValiditySource.DOCUMENT_ONLY);
        assertThat(time.validFrom()).isEqualTo(Instant.parse("2020-01-01T00:00:00Z"));
        assertThat(time.validTo()).isEqualTo(Instant.parse("2025-01-01T00:00:00Z"));
        assertThat(time.textValidFrom()).isEqualTo(Instant.parse("2023-12-31T16:00:00Z"));
        assertThat(time.snapshot()).isSameAs(snapshot);
        assertThat(time.precision()).isEqualTo(TimePrecision.YEAR);
        assertThat(time.diagnostics()).extracting(ExtractionDiagnostic::code)
            .contains(TemporalDiagnostics.TEXT_TIME_IGNORED_BY_DOCUMENT_SCOPE);
    }

    @Test
    void documentOnlyWithoutSnapshotIsUnknown() {
        NormalizedTime time = normalizer.normalize(
            assertion("policy_applies_to", null, null),
            documentContract(),
            null,
            RECORDED_AT
        );

        assertThat(time.timeUnknown()).isTrue();
        assertThat(time.validitySource()).isEqualTo(ValiditySource.DOCUMENT_ONLY);
        assertThat(time.diagnostics()).extracting(ExtractionDiagnostic::code)
            .contains(TemporalDiagnostics.DOCUMENT_VALIDITY_MISSING);
    }

    @Test
    void unsupportedValiditySourceIsReported() {
        NormalizedTime time = normalizer.normalize(
            assertionBuilder("works_for", "2024-01-01", null).build(),
            contractWithSource(ValiditySource.DOCUMENT_CLIPPED),
            null,
            RECORDED_AT
        );

        assertThat(time.timeUnknown()).isTrue();
        assertThat(time.validitySource()).isEqualTo(ValiditySource.DOCUMENT_CLIPPED);
        assertThat(time.diagnostics()).extracting(ExtractionDiagnostic::code)
            .contains(TemporalDiagnostics.UNSUPPORTED_VALIDITY_SOURCE);
    }

    @Test
    void extractedValiditySourceCannotOverrideTheContract() {
        NormalizedTime time = normalizer.normalize(
            assertionBuilder("works_for", "2024-01-01", null)
                .validitySource(ValiditySource.DOCUMENT_ONLY)
                .build(),
            contract(),
            null,
            RECORDED_AT
        );

        assertThat(time.validitySource()).isEqualTo(ValiditySource.ASSERTION_ONLY);
        assertThat(time.diagnostics()).extracting(ExtractionDiagnostic::code)
            .contains(TemporalDiagnostics.EXTRACTION_VALIDITY_SOURCE_IGNORED);
    }

    @Test
    void timelessProfileDropsTimeBounds() {
        NormalizedTime time = normalizer.normalize(
            assertion("same_as", "2024-01-01", null),
            timelessContract(),
            null,
            RECORDED_AT
        );

        assertThat(time.timeKind()).isEqualTo(TimeKind.TIMELESS);
        assertThat(time.timeUnknown()).isFalse();
        assertThat(time.validFrom()).isNull();
        assertThat(time.validTo()).isNull();
        assertThat(time.validitySource()).isEqualTo(ValiditySource.ASSERTION_ONLY);
    }

    @Test
    void invalidTimeZoneFallsBackToUtc() {
        NormalizedTime time = normalizer.normalize(
            assertionBuilder("works_for", "2024-01-01", null).timeZone("Mars/Olympus").build(),
            contract(),
            null,
            RECORDED_AT
        );

        assertThat(time.timeZone()).isEqualTo("UTC");
        assertThat(time.validFrom()).isEqualTo(Instant.parse("2024-01-01T00:00:00Z"));
        assertThat(time.diagnostics()).extracting(ExtractionDiagnostic::code)
            .contains(ExtractionDiagnostic.EXTRACTION_TIME_ZONE_INVALID);
    }

    private static AssertionExtractionContract contract() {
        return AssertionExtractionContract.builder()
            .workspaceId("ws-1")
            .ontologyVersion("v1")
            .relation("works_for", Directionality.DIRECTED, STATE_REQUIRED)
            .build();
    }

    private static AssertionExtractionContract contractWithSource(ValiditySource source) {
        TemporalProfile profile = new TemporalProfile(
            TemporalProfileKind.STATE_WINDOW,
            ValidityRequirement.REQUIRED,
            TimePrecision.DAY,
            true,
            false,
            source,
            Set.of(DocumentType.LAW)
        );
        return AssertionExtractionContract.builder()
            .workspaceId("ws-1")
            .ontologyVersion("v1")
            .relation("works_for", Directionality.DIRECTED, profile)
            .build();
    }

    private static AssertionExtractionContract eventContract() {
        return AssertionExtractionContract.builder()
            .workspaceId("ws-1")
            .ontologyVersion("v1")
            .relation("joined_on", Directionality.DIRECTED, EVENT_DAY)
            .build();
    }

    private static AssertionExtractionContract documentContract() {
        return AssertionExtractionContract.builder()
            .workspaceId("ws-1")
            .ontologyVersion("v1")
            .documentValidityPolicy(new DocumentValidityPolicy(
                true,
                ValiditySource.DOCUMENT_ONLY,
                Set.of(DocumentType.LAW),
                MissingValidityBehavior.REVIEW
            ))
            .relation("policy_applies_to", Directionality.DIRECTED, DOCUMENT_REQUIRED)
            .build();
    }

    private static AssertionExtractionContract timelessContract() {
        return AssertionExtractionContract.builder()
            .workspaceId("ws-1")
            .ontologyVersion("v1")
            .relation("same_as", Directionality.SYMMETRIC, TemporalProfile.timeless())
            .build();
    }

    private static ExtractedAssertion assertion(String relationType, String from, String to) {
        return assertionBuilder(relationType, from, to).build();
    }

    private static ExtractedAssertion.Builder assertionBuilder(String relationType, String from, String to) {
        return ExtractedAssertion.builder()
            .relationType(relationType)
            .subject("e-1", "Person")
            .object("e-2", "Organization")
            .validFromText(from)
            .validToText(to)
            .timeZone("Asia/Shanghai")
            .evidence(new AssertionEvidence("chunk-1", "doc-1", "quote", 0, 5, 0.9, null));
    }

    private static DocumentValiditySnapshot snapshot(Instant from, Instant to) {
        return new DocumentValiditySnapshot(
            "doc-1",
            List.of(new TimeInterval(from, to, TimePrecision.YEAR)),
            TimePrecision.YEAR,
            "Asia/Shanghai",
            false,
            "evt-1",
            RECORDED_AT
        );
    }
}
