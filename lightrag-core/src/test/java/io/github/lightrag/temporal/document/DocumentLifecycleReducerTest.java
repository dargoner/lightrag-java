package io.github.lightrag.temporal.document;

import io.github.lightrag.temporal.DocumentEventType;
import io.github.lightrag.temporal.DocumentLifecycleEvent;
import io.github.lightrag.temporal.EventCorrection;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimePrecision;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DocumentLifecycleReducerTest {

    private static final String WORKSPACE = "ws-1";
    private static final String DOCUMENT = "doc-1";
    private static final TimePrecision PRECISION = TimePrecision.DAY;

    @Test
    void suspendResumeKeepsNaturalEnd() {
        DocumentWindowResult result = reduce(
            doc("p", 0, DocumentEventType.PUBLISH, "2020-01-01T00:00:00Z", "2025-01-01T00:00:00Z", "2020-01-02T00:00:00Z"),
            doc("s", 1, DocumentEventType.SUSPEND, "2022-01-01T00:00:00Z", null, "2022-01-02T00:00:00Z"),
            doc("r", 2, DocumentEventType.RESUME, "2023-01-01T00:00:00Z", null, "2023-01-02T00:00:00Z")
        );
        assertWindows(result, window("2020-01-01T00:00:00Z", "2022-01-01T00:00:00Z"),
            window("2023-01-01T00:00:00Z", "2025-01-01T00:00:00Z"));
        assertThat(result.validityUnknown()).isFalse();
    }

    @Test
    void resumeAfterSuspendKeepsOpenEndWhenNaturalEndIsUnknown() {
        DocumentWindowResult result = reduce(
            doc("p", 0, DocumentEventType.PUBLISH, "2020-01-01T00:00:00Z", null, "2020-01-02T00:00:00Z"),
            doc("s", 1, DocumentEventType.SUSPEND, "2022-01-01T00:00:00Z", null, "2022-01-02T00:00:00Z"),
            doc("r", 2, DocumentEventType.RESUME, "2023-01-01T00:00:00Z", null, "2023-01-02T00:00:00Z")
        );
        assertWindows(result, window("2020-01-01T00:00:00Z", "2022-01-01T00:00:00Z"),
            window("2023-01-01T00:00:00Z", null));
    }

    @Test
    void correctionOfEffectiveDateReordersDerivedWindows() {
        DocumentWindowResult result = reduce(
            doc("p", 0, DocumentEventType.PUBLISH, "2020-01-01T00:00:00Z", "2025-01-01T00:00:00Z", "2020-01-02T00:00:00Z"),
            doc("s", 1, DocumentEventType.SUSPEND, "2022-01-01T00:00:00Z", null, "2022-01-02T00:00:00Z"),
            doc("r", 2, DocumentEventType.RESUME, "2023-01-01T00:00:00Z", null, "2023-01-02T00:00:00Z"),
            correct("c", 3, "2024-03-01T00:00:00Z", "2024-03-01T00:00:00Z", "s",
                instantField(EventCorrection.FIELD_EFFECTIVE_AT, "2021-01-01T00:00:00Z"))
        );
        assertWindows(result, window("2020-01-01T00:00:00Z", "2021-01-01T00:00:00Z"),
            window("2023-01-01T00:00:00Z", "2025-01-01T00:00:00Z"));
    }

    @Test
    void provisionRepealDoesNotCloseDocument() {
        DocumentWindowResult result = reduce(
            doc("p", 0, DocumentEventType.PUBLISH, "2000-01-01T00:00:00Z", "2025-01-01T00:00:00Z", "2000-01-02T00:00:00Z"),
            provision("s", 1, DocumentEventType.SUSPEND, "2010-01-01T00:00:00Z", null, "2010-01-02T00:00:00Z", "art-1"),
            provision("r", 2, DocumentEventType.RESUME, "2015-01-01T00:00:00Z", null, "2015-01-02T00:00:00Z", "art-1"),
            provision("x", 3, DocumentEventType.REPEAL, "2020-01-01T00:00:00Z", null, "2020-01-02T00:00:00Z", "art-1")
        );
        assertWindows(result, window("2000-01-01T00:00:00Z", "2025-01-01T00:00:00Z"));
        assertThat(result.provisions().get("art-1").windows()).containsExactly(
            window("2000-01-01T00:00:00Z", "2010-01-01T00:00:00Z"),
            window("2015-01-01T00:00:00Z", "2020-01-01T00:00:00Z"));
    }

    @Test
    void documentRepealClosesProvisionsThatWereNotResumed() {
        DocumentWindowResult result = reduce(
            doc("p", 0, DocumentEventType.PUBLISH, "2000-01-01T00:00:00Z", "2025-01-01T00:00:00Z", "2000-01-02T00:00:00Z"),
            provision("a", 1, DocumentEventType.AMEND, "2010-01-01T00:00:00Z", "2030-01-01T00:00:00Z", "2010-01-02T00:00:00Z", "art-1"),
            doc("x", 2, DocumentEventType.REPEAL, "2018-01-01T00:00:00Z", null, "2018-01-02T00:00:00Z")
        );
        assertWindows(result, window("2000-01-01T00:00:00Z", "2018-01-01T00:00:00Z"));
        assertThat(result.provisions().get("art-1").windows()).containsExactly(
            window("2000-01-01T00:00:00Z", "2018-01-01T00:00:00Z"));
    }

    @Test
    void correctionOfEarlierEventStillAppliesAfterRepeal() {
        DocumentWindowResult result = reduce(
            doc("p", 0, DocumentEventType.PUBLISH, "2020-01-01T00:00:00Z", "2025-01-01T00:00:00Z", "2020-01-02T00:00:00Z"),
            doc("x", 1, DocumentEventType.REPEAL, "2023-01-01T00:00:00Z", null, "2023-01-02T00:00:00Z"),
            correct("c", 2, "2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z", "p",
                instantField(EventCorrection.FIELD_EFFECTIVE_AT, "2019-01-01T00:00:00Z"))
        );
        assertWindows(result, window("2019-01-01T00:00:00Z", "2023-01-01T00:00:00Z"));
    }

    @Test
    void repealAfterNaturalEndIsClipped() {
        DocumentWindowResult result = reduce(
            doc("p", 0, DocumentEventType.PUBLISH, "2020-01-01T00:00:00Z", "2025-01-01T00:00:00Z", "2020-01-02T00:00:00Z"),
            doc("x", 1, DocumentEventType.REPEAL, "2026-01-01T00:00:00Z", null, "2026-01-02T00:00:00Z")
        );
        assertWindows(result, window("2020-01-01T00:00:00Z", "2025-01-01T00:00:00Z"));
    }

    @Test
    void consecutiveCorrectionsAreCumulativeAndLastSameFieldWins() {
        DocumentWindowResult result = reduce(
            doc("p", 0, DocumentEventType.PUBLISH, "2020-01-01T00:00:00Z", null, "2020-01-02T00:00:00Z"),
            correct("c1", 1, "2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z", "p",
                instantField(EventCorrection.FIELD_EFFECTIVE_AT, "2021-01-01T00:00:00Z")),
            correct("c2", 2, "2024-02-01T00:00:00Z", "2024-02-01T00:00:00Z", "p",
                instantField(EventCorrection.FIELD_EFFECTIVE_TO, "2024-01-01T00:00:00Z")),
            correct("c3", 3, "2024-03-01T00:00:00Z", "2024-03-01T00:00:00Z", "p",
                instantField(EventCorrection.FIELD_EFFECTIVE_TO, "2025-01-01T00:00:00Z"))
        );
        assertWindows(result, window("2021-01-01T00:00:00Z", "2025-01-01T00:00:00Z"));
    }

    @Test
    void provisionWithOnlySuspendIsClippedToDocumentWindow() {
        DocumentWindowResult result = reduce(
            doc("p", 0, DocumentEventType.PUBLISH, "2000-01-01T00:00:00Z", "2025-01-01T00:00:00Z", "2000-01-02T00:00:00Z"),
            provision("s", 1, DocumentEventType.SUSPEND, "2020-01-01T00:00:00Z", null, "2020-01-02T00:00:00Z", "art-1")
        );
        assertWindows(result, window("2000-01-01T00:00:00Z", "2025-01-01T00:00:00Z"));
        assertThat(result.provisions().get("art-1").windows()).containsExactly(
            window("2000-01-01T00:00:00Z", "2020-01-01T00:00:00Z"));
    }

    @Test
    void unknownStartWithSuspendResumeAndRepealKeepsBaselineUpperBound() {
        DocumentWindowResult result = reduce(
            doc("p", 0, DocumentEventType.PUBLISH, null, "2025-01-01T00:00:00Z", "2020-01-02T00:00:00Z"),
            doc("s", 1, DocumentEventType.SUSPEND, "2022-01-01T00:00:00Z", null, "2022-01-02T00:00:00Z"),
            doc("r", 2, DocumentEventType.RESUME, "2023-01-01T00:00:00Z", null, "2023-01-02T00:00:00Z"),
            doc("x", 3, DocumentEventType.REPEAL, "2026-01-01T00:00:00Z", null, "2026-01-02T00:00:00Z")
        );
        assertWindows(result, window("2023-01-01T00:00:00Z", "2025-01-01T00:00:00Z"));
        assertThat(result.validityUnknown()).isTrue();
    }

    @Test
    void correctedProvisionOverrideFlagComesFromMaterializedEvents() {
        List<DocumentLifecycleEvent> events = List.of(
            doc("p", 0, DocumentEventType.PUBLISH, "2000-01-01T00:00:00Z", "2025-01-01T00:00:00Z", "2000-01-02T00:00:00Z"),
            provision("a", 1, DocumentEventType.AMEND, "1990-01-01T00:00:00Z", null, "2000-01-03T00:00:00Z", "art-1"),
            provision("x", 2, DocumentEventType.REPEAL, "2030-01-01T00:00:00Z", null, "2000-01-04T00:00:00Z", "art-1"),
            correct("c", 3, "2024-06-01T00:00:00Z", "2024-06-01T00:00:00Z", "x", "art-1",
                boolField(EventCorrection.FIELD_OVERRIDE_DOCUMENT_WINDOW, true))
        );

        DocumentWindowResult before = DocumentLifecycleReducer.reduce(events, Instant.parse("2024-01-01T00:00:00Z"));
        assertThat(before.provisions().get("art-1").overrideDocumentWindow()).isFalse();
        assertThat(before.provisions().get("art-1").windows()).containsExactly(
            window("2000-01-01T00:00:00Z", "2025-01-01T00:00:00Z"));

        DocumentWindowResult after = DocumentLifecycleReducer.reduce(events, Instant.parse("2025-01-01T00:00:00Z"));
        assertThat(after.provisions().get("art-1").overrideDocumentWindow()).isTrue();
        assertThat(after.provisions().get("art-1").windows()).containsExactly(
            window("1990-01-01T00:00:00Z", "2030-01-01T00:00:00Z"));
        assertThat(after.audit()).extracting(DocumentWindowResult.Audit::code)
            .contains(DocumentWindowResult.AUDIT_PROVISION_OVERRIDE);
    }

    @Test
    void duplicateUnknownBaselinesUseOnlyTheEarliestUpperBound() {
        DocumentWindowResult result = reduce(
            doc("p1", 0, DocumentEventType.PUBLISH, null, "2025-01-01T00:00:00Z", "2020-01-01T00:00:00Z"),
            doc("p2", 1, DocumentEventType.PUBLISH, null, null, "2020-01-02T00:00:00Z"),
            doc("r", 2, DocumentEventType.RESUME, "2023-01-01T00:00:00Z", null, "2023-01-02T00:00:00Z"),
            doc("x", 3, DocumentEventType.REPEAL, "2026-01-01T00:00:00Z", null, "2026-01-02T00:00:00Z")
        );
        assertWindows(result, window("2023-01-01T00:00:00Z", "2025-01-01T00:00:00Z"));
        assertThat(result.validityUnknown()).isTrue();
        assertThat(result.audit()).extracting(DocumentWindowResult.Audit::code)
            .containsExactly(TemporalDiagnostics.DUPLICATE_PUBLISH_BASELINE);
        assertThat(result.audit()).extracting(DocumentWindowResult.Audit::eventId).containsExactly("p2");
    }

    @Test
    void correctingBaselineStartKeepsBaselineIdentityAndExcludesDuplicate() {
        DocumentWindowResult result = reduce(
            doc("p1", 0, DocumentEventType.PUBLISH, null, "2025-01-01T00:00:00Z", "2020-01-01T00:00:00Z"),
            doc("p2", 1, DocumentEventType.PUBLISH, null, null, "2020-01-02T00:00:00Z"),
            doc("r", 2, DocumentEventType.RESUME, "2023-01-01T00:00:00Z", null, "2023-01-02T00:00:00Z"),
            doc("x", 3, DocumentEventType.REPEAL, "2026-01-01T00:00:00Z", null, "2026-01-02T00:00:00Z"),
            correct("c", 4, "2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z", "p1",
                instantField(EventCorrection.FIELD_EFFECTIVE_AT, "2020-01-01T00:00:00Z"))
        );
        assertWindows(result, window("2020-01-01T00:00:00Z", "2025-01-01T00:00:00Z"));
        assertThat(result.validityUnknown()).isFalse();
        assertThat(result.audit()).extracting(DocumentWindowResult.Audit::eventId).containsExactly("p2");
    }

    @Test
    void datedDuplicateBaselineIsNormalizedToAmendAfterUnknownBaseline() {
        DocumentWindowResult result = reduce(
            doc("p1", 0, DocumentEventType.PUBLISH, null, "2025-01-01T00:00:00Z", "2020-01-01T00:00:00Z"),
            doc("p2", 1, DocumentEventType.PUBLISH, "2024-01-01T00:00:00Z", null, "2020-01-02T00:00:00Z")
        );
        assertWindows(result, window("2024-01-01T00:00:00Z", null));
        assertThat(result.validityUnknown()).isTrue();
        assertThat(result.audit()).extracting(DocumentWindowResult.Audit::eventId).containsExactly("p2");
    }

    @Test
    void datedBaselineWithUnknownDuplicateKeepsValidityKnown() {
        DocumentWindowResult result = reduce(
            doc("p1", 0, DocumentEventType.PUBLISH, "2020-01-01T00:00:00Z", "2025-01-01T00:00:00Z", "2020-01-01T01:00:00Z"),
            doc("p2", 1, DocumentEventType.PUBLISH, null, null, "2020-01-02T00:00:00Z")
        );
        assertWindows(result, window("2020-01-01T00:00:00Z", "2025-01-01T00:00:00Z"));
        assertThat(result.validityUnknown()).isFalse();
    }

    @Test
    void knownAsOfHidesLaterRecordedEvents() {
        List<DocumentLifecycleEvent> events = List.of(
            doc("p", 0, DocumentEventType.PUBLISH, "2020-01-01T00:00:00Z", null, "2020-02-01T00:00:00Z"),
            doc("x", 1, DocumentEventType.REPEAL, "2022-01-01T00:00:00Z", null, "2023-02-01T00:00:00Z")
        );
        DocumentWindowResult before = DocumentLifecycleReducer.reduce(events, Instant.parse("2022-06-01T00:00:00Z"));
        assertWindows(before, window("2020-01-01T00:00:00Z", null));

        DocumentWindowResult after = DocumentLifecycleReducer.reduce(events, Instant.parse("2023-06-01T00:00:00Z"));
        assertWindows(after, window("2020-01-01T00:00:00Z", "2022-01-01T00:00:00Z"));
    }

    private static DocumentWindowResult reduce(DocumentLifecycleEvent... events) {
        return DocumentLifecycleReducer.reduce(List.of(events), null);
    }

    private static void assertWindows(DocumentWindowResult result, TimeInterval... expected) {
        assertThat(result.windows()).containsExactly(expected);
    }

    private static TimeInterval window(String from, String to) {
        return new TimeInterval(Instant.parse(from), to == null ? null : Instant.parse(to), PRECISION);
    }

    private static DocumentLifecycleEvent doc(
        String eventId,
        long sequence,
        DocumentEventType type,
        String effectiveAt,
        String effectiveTo,
        String recordedAt
    ) {
        return event(eventId, sequence, type, effectiveAt, effectiveTo, recordedAt, null, false, null, List.of());
    }

    private static DocumentLifecycleEvent provision(
        String eventId,
        long sequence,
        DocumentEventType type,
        String effectiveAt,
        String effectiveTo,
        String recordedAt,
        String provisionId
    ) {
        return event(eventId, sequence, type, effectiveAt, effectiveTo, recordedAt, provisionId, false, null, List.of());
    }

    private static DocumentLifecycleEvent correct(
        String eventId,
        long sequence,
        String recordedAt,
        String effectiveAt,
        String targetEventId,
        EventCorrection... corrections
    ) {
        return correct(eventId, sequence, recordedAt, effectiveAt, targetEventId, null, corrections);
    }

    private static DocumentLifecycleEvent correct(
        String eventId,
        long sequence,
        String recordedAt,
        String effectiveAt,
        String targetEventId,
        String provisionId,
        EventCorrection... corrections
    ) {
        return event(eventId, sequence, DocumentEventType.CORRECT, effectiveAt, null, recordedAt,
            provisionId, false, targetEventId, List.of(corrections));
    }

    private static DocumentLifecycleEvent event(
        String eventId,
        long sequence,
        DocumentEventType type,
        String effectiveAt,
        String effectiveTo,
        String recordedAt,
        String provisionId,
        boolean override,
        String correctsEventId,
        List<EventCorrection> corrections
    ) {
        return new DocumentLifecycleEvent(
            eventId,
            WORKSPACE,
            DOCUMENT,
            sequence,
            "key-" + eventId,
            type,
            effectiveAt == null ? null : Instant.parse(effectiveAt),
            effectiveTo == null ? null : Instant.parse(effectiveTo),
            Instant.parse(recordedAt),
            PRECISION,
            null,
            provisionId,
            override,
            correctsEventId,
            corrections,
            false,
            null,
            null
        );
    }

    private static EventCorrection instantField(String field, String value) {
        return new EventCorrection(field, null, value == null ? "null" : "\"" + value + "\"");
    }

    private static EventCorrection boolField(String field, boolean value) {
        return new EventCorrection(field, null, Boolean.toString(value));
    }
}
