package io.github.lightrag.temporal.document;

import io.github.lightrag.temporal.DocumentEventType;
import io.github.lightrag.temporal.DocumentLifecycleEvent;
import io.github.lightrag.temporal.DocumentProvisionValidity;
import io.github.lightrag.temporal.DocumentScope;
import io.github.lightrag.temporal.DocumentStatus;
import io.github.lightrag.temporal.DocumentStatusFilter;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.DocumentValidity;
import io.github.lightrag.temporal.DocumentValidityStore;
import io.github.lightrag.temporal.EventCorrection;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimePrecision;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InMemoryDocumentValidityStoreTest {

    private static final String WORKSPACE = "ws-1";
    private static final String DOCUMENT = "doc-1";
    private static final TimePrecision PRECISION = TimePrecision.DAY;

    private final InMemoryDocumentValidityStore store = new InMemoryDocumentValidityStore();

    @Test
    void assignsMonotonicSequencesPerDocument() {
        DocumentLifecycleEvent first = store.appendEvent(event(
            WORKSPACE, DOCUMENT, "e1", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", null, "2024-01-01T00:00:00Z", null));
        DocumentLifecycleEvent second = store.appendEvent(event(
            WORKSPACE, DOCUMENT, "e2", 0, DocumentEventType.AMEND,
            "2021-01-01T00:00:00Z", null, "2024-01-02T00:00:00Z", null));
        DocumentLifecycleEvent third = store.appendEvent(event(
            WORKSPACE, DOCUMENT, "e3", 1, DocumentEventType.SUSPEND,
            "2022-01-01T00:00:00Z", null, "2024-01-03T00:00:00Z", null));

        assertThat(first.sequence()).isZero();
        assertThat(second.sequence()).isEqualTo(1);
        assertThat(third.sequence()).isEqualTo(2);
        assertThat(store.events(WORKSPACE, DOCUMENT, null, -1, 10))
            .extracting(DocumentLifecycleEvent::sequence)
            .containsExactly(0L, 1L, 2L);
    }

    @Test
    void duplicateEventKeyReturnsExistingEvent() {
        DocumentLifecycleEvent first = store.appendEvent(event(
            WORKSPACE, DOCUMENT, "e1", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", null, "2024-01-01T00:00:00Z", null));
        DocumentLifecycleEvent duplicate = new DocumentLifecycleEvent(
            "e1-copy", WORKSPACE, DOCUMENT, 99, first.eventKey(), DocumentEventType.PUBLISH,
            Instant.parse("2020-01-01T00:00:00Z"), null, Instant.parse("2024-02-01T00:00:00Z"),
            PRECISION, null, null, false, null, List.of(), false, null, null);

        DocumentLifecycleEvent returned = store.appendEvent(duplicate);

        assertThat(returned).isEqualTo(first);
        assertThat(store.events(WORKSPACE, DOCUMENT, null, -1, 10)).hasSize(1);
    }

    @Test
    void duplicatePublishIsRejectedUnlessImported() {
        store.appendEvent(event(WORKSPACE, DOCUMENT, "p1", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", null, "2024-01-01T00:00:00Z", null));

        assertThatThrownBy(() -> store.appendEvent(event(WORKSPACE, DOCUMENT, "p2", 1, DocumentEventType.PUBLISH,
            "2021-01-01T00:00:00Z", null, "2024-01-02T00:00:00Z", null)))
            .isInstanceOfSatisfying(TemporalValidationException.class,
                ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.DUPLICATE_PUBLISH_BASELINE));

        DocumentLifecycleEvent imported = store.importEvent(event(WORKSPACE, DOCUMENT, "p2", 1, DocumentEventType.PUBLISH,
            "2021-01-01T00:00:00Z", null, "2024-01-02T00:00:00Z", null));

        assertThat(imported.sequence()).isEqualTo(1);
        assertThat(store.events(WORKSPACE, DOCUMENT, null, -1, 10)).hasSize(2);
        assertThat(store.find(WORKSPACE, DOCUMENT)).get()
            .extracting(DocumentValidity::inForceWindows)
            .isEqualTo(List.of(new TimeInterval(Instant.parse("2020-01-01T00:00:00Z"), null, PRECISION)));
    }

    @Test
    void knownAsOfReplaysTheHistoricalEventView() {
        store.appendEvent(event(WORKSPACE, DOCUMENT, "p", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", null, "2024-01-01T00:00:00Z", null));
        store.appendEvent(event(WORKSPACE, DOCUMENT, "a", 1, DocumentEventType.AMEND,
            "2025-01-01T00:00:00Z", "2026-01-01T00:00:00Z", "2024-06-01T00:00:00Z", null));

        DocumentValidityStore.DocumentPage before = store.findInForceAt(
            WORKSPACE, Set.of(), Instant.parse("2027-01-01T00:00:00Z"), Instant.parse("2024-03-01T00:00:00Z"),
            null, null, 10);
        DocumentValidityStore.DocumentPage after = store.findInForceAt(
            WORKSPACE, Set.of(), Instant.parse("2027-01-01T00:00:00Z"), Instant.parse("2024-07-01T00:00:00Z"),
            null, null, 10);

        assertThat(before.items()).extracting(DocumentValidity::documentId).containsExactly(DOCUMENT);
        assertThat(after.items()).isEmpty();
    }

    @Test
    void metadataIsMaintainedAcrossEventRecomputation() {
        store.upsertMetadata(metadata(WORKSPACE, DOCUMENT, "family-1", "topic-1", "Policy A"));
        store.appendEvent(event(WORKSPACE, DOCUMENT, "p", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", null, "2024-01-01T00:00:00Z", null));

        DocumentValidity validity = store.find(WORKSPACE, DOCUMENT).orElseThrow();

        assertThat(validity.title()).isEqualTo("Policy A");
        assertThat(validity.issuer()).isEqualTo("issuer");
        assertThat(validity.jurisdiction()).isEqualTo("CN");
        assertThat(validity.documentNumber()).isEqualTo("no-1");
        assertThat(validity.versionLabel()).isEqualTo("v1");
        assertThat(validity.documentFamilyId()).isEqualTo("family-1");
        assertThat(validity.topicKey()).isEqualTo("topic-1");
        assertThat(validity.publishedAt()).isEqualTo(Instant.parse("2019-01-01T00:00:00Z"));
        assertThat(validity.inForceWindows()).containsExactly(
            new TimeInterval(Instant.parse("2020-01-01T00:00:00Z"), null, PRECISION));
        assertThat(validity.eventHighWatermark()).isZero();
        assertThat(validity.status()).isEqualTo(DocumentStatus.EFFECTIVE);

        store.upsertMetadata(metadata(WORKSPACE, DOCUMENT, "family-1", "topic-1", "Policy A v2"));
        DocumentValidity updated = store.find(WORKSPACE, DOCUMENT).orElseThrow();
        assertThat(updated.title()).isEqualTo("Policy A v2");
        assertThat(updated.inForceWindows()).containsExactly(
            new TimeInterval(Instant.parse("2020-01-01T00:00:00Z"), null, PRECISION));
    }

    @Test
    void findInForceAtUsesReplayedWindowsNotTheStatusField() {
        store.appendEvent(event(WORKSPACE, DOCUMENT, "p", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", "2025-01-01T00:00:00Z", "2024-01-01T00:00:00Z", null));
        store.appendEvent(event(WORKSPACE, DOCUMENT, "x", 1, DocumentEventType.REPEAL,
            "2022-01-01T00:00:00Z", null, "2024-01-02T00:00:00Z", null));

        assertThat(store.find(WORKSPACE, DOCUMENT).orElseThrow().status()).isEqualTo(DocumentStatus.REPEALED);
        assertThat(store.findInForceAt(WORKSPACE, Set.of(), Instant.parse("2021-01-01T00:00:00Z"),
            null, null, null, 10).items()).hasSize(1);
        assertThat(store.findInForceAt(WORKSPACE, Set.of(), Instant.parse("2023-01-01T00:00:00Z"),
            null, null, null, 10).items()).isEmpty();
    }

    @Test
    void findOverlappingFiltersByReplayedWindows() {
        store.appendEvent(event(WORKSPACE, DOCUMENT, "p", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", "2025-01-01T00:00:00Z", "2024-01-01T00:00:00Z", null));

        assertThat(store.findOverlapping(WORKSPACE, Set.of(),
            new TimeInterval(Instant.parse("2019-12-01T00:00:00Z"), Instant.parse("2020-01-02T00:00:00Z"), PRECISION),
            null, null, null, 10).items()).hasSize(1);
        assertThat(store.findOverlapping(WORKSPACE, Set.of(),
            new TimeInterval(Instant.parse("2025-01-01T00:00:00Z"), Instant.parse("2026-01-01T00:00:00Z"), PRECISION),
            null, null, null, 10).items()).isEmpty();
    }

    @Test
    void findLatestInForceRequiresScope() {
        assertThatThrownBy(() -> store.findLatestInForce(WORKSPACE, Set.of(),
            Instant.parse("2024-06-01T00:00:00Z"), null, null, 10))
            .isInstanceOfSatisfying(TemporalValidationException.class,
                ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.SCOPE_REQUIRED));
        assertThatThrownBy(() -> store.findLatestInForce(WORKSPACE, Set.of(),
            Instant.parse("2024-06-01T00:00:00Z"), null,
            new DocumentScope(null, null, Set.of()), 10))
            .isInstanceOfSatisfying(TemporalValidationException.class,
                ex -> assertThat(ex.code()).isEqualTo(TemporalDiagnostics.SCOPE_REQUIRED));
    }

    @Test
    void findLatestInForceGroupsByScopeAndReturnsTies() {
        store.upsertMetadata(metadata(WORKSPACE, "d1", "family-1", "topic-1", "Old"));
        store.upsertMetadata(metadata(WORKSPACE, "d2", "family-1", "topic-1", "New"));
        store.upsertMetadata(metadata(WORKSPACE, "d3", "family-2", "topic-1", "Other family"));
        store.upsertMetadata(metadata(WORKSPACE, "d4", "family-1", "topic-1", "Tie"));

        store.appendEvent(event(WORKSPACE, "d1", "p1", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", "2025-01-01T00:00:00Z", "2024-01-01T00:00:00Z", null));
        store.appendEvent(event(WORKSPACE, "d2", "p2", 0, DocumentEventType.PUBLISH,
            "2023-01-01T00:00:00Z", null, "2024-01-01T00:00:00Z", null));
        store.appendEvent(event(WORKSPACE, "d3", "p3", 0, DocumentEventType.PUBLISH,
            "2019-01-01T00:00:00Z", null, "2024-01-01T00:00:00Z", null));
        store.appendEvent(event(WORKSPACE, "d4", "p4", 0, DocumentEventType.PUBLISH,
            "2023-01-01T00:00:00Z", null, "2024-01-01T00:00:00Z", null));

        DocumentValidityStore.DocumentPage page = store.findLatestInForce(
            WORKSPACE, Set.of(), Instant.parse("2024-06-01T00:00:00Z"), null,
            new DocumentScope("family-1", "topic-1", Set.of()), 10);

        assertThat(page.items()).extracting(DocumentValidity::documentId)
            .containsExactlyInAnyOrder("d2", "d4");
        assertThat(page.complete()).isTrue();
    }

    @Test
    void findLatestInForceReportsTruncatedPagesAsIncomplete() {
        store.upsertMetadata(metadata(WORKSPACE, "d1", "family-1", "topic-1", "Old"));
        store.upsertMetadata(metadata(WORKSPACE, "d2", "family-1", "topic-1", "Tie"));
        store.appendEvent(event(WORKSPACE, "d1", "p1", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", null, "2024-01-01T00:00:00Z", null));
        store.appendEvent(event(WORKSPACE, "d2", "p2", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", null, "2024-01-01T00:00:00Z", null));

        DocumentValidityStore.DocumentPage page = store.findLatestInForce(
            WORKSPACE, Set.of(), Instant.parse("2024-06-01T00:00:00Z"), null,
            new DocumentScope("family-1", "topic-1", Set.of()), 1);

        assertThat(page.items()).hasSize(1);
        assertThat(page.hasMore()).isTrue();
        assertThat(page.complete()).isTrue();
        assertThat(page.totalIfKnown()).isEqualTo(2);
    }

    @Test
    void workspaceIsolationAppliesToEveryReadAndWrite() {
        store.appendEvent(event(WORKSPACE, DOCUMENT, "p", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", null, "2024-01-01T00:00:00Z", null));

        assertThat(store.find("ws-2", DOCUMENT)).isEmpty();
        assertThat(store.events("ws-2", DOCUMENT, null, -1, 10)).isEmpty();
        assertThat(store.provisions("ws-2", DOCUMENT)).isEmpty();
        assertThat(store.findInForceAt("ws-2", Set.of(), Instant.parse("2024-01-01T00:00:00Z"),
            null, null, null, 10).items()).isEmpty();

        store.appendEvent(event("ws-2", DOCUMENT, "p", 0, DocumentEventType.PUBLISH,
            "2010-01-01T00:00:00Z", null, "2024-01-01T00:00:00Z", null));

        assertThat(store.events(WORKSPACE, DOCUMENT, null, -1, 10)).hasSize(1);
        assertThat(store.events("ws-2", DOCUMENT, null, -1, 10)).hasSize(1);
    }

    @Test
    void provisionsComeFromTheReplayedResult() {
        store.appendEvent(event(WORKSPACE, DOCUMENT, "p", 0, DocumentEventType.PUBLISH,
            "2000-01-01T00:00:00Z", "2025-01-01T00:00:00Z", "2024-01-01T00:00:00Z", null));
        store.appendEvent(event(WORKSPACE, DOCUMENT, "s", 1, DocumentEventType.SUSPEND,
            "2010-01-01T00:00:00Z", null, "2024-01-02T00:00:00Z", "art-1"));
        store.appendEvent(event(WORKSPACE, DOCUMENT, "r", 2, DocumentEventType.RESUME,
            "2015-01-01T00:00:00Z", null, "2024-01-03T00:00:00Z", "art-1"));

        List<DocumentProvisionValidity> provisions = store.provisions(WORKSPACE, DOCUMENT);

        assertThat(provisions).hasSize(1);
        assertThat(provisions.get(0).provisionId()).isEqualTo("art-1");
        assertThat(provisions.get(0).overrideDocumentWindow()).isFalse();
        assertThat(provisions.get(0).inForceWindows()).containsExactly(
            new TimeInterval(Instant.parse("2000-01-01T00:00:00Z"), Instant.parse("2010-01-01T00:00:00Z"), PRECISION),
            new TimeInterval(Instant.parse("2015-01-01T00:00:00Z"), Instant.parse("2025-01-01T00:00:00Z"), PRECISION));
    }

    @Test
    void eventsArePagedBySequence() {
        store.appendEvent(event(WORKSPACE, DOCUMENT, "p", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", null, "2024-01-01T00:00:00Z", null));
        store.appendEvent(event(WORKSPACE, DOCUMENT, "a", 0, DocumentEventType.AMEND,
            "2021-01-01T00:00:00Z", null, "2024-01-02T00:00:00Z", null));
        store.appendEvent(event(WORKSPACE, DOCUMENT, "s", 0, DocumentEventType.SUSPEND,
            "2022-01-01T00:00:00Z", null, "2024-01-03T00:00:00Z", null));

        assertThat(store.events(WORKSPACE, DOCUMENT, null, -1, 2))
            .extracting(DocumentLifecycleEvent::eventId)
            .containsExactly("p", "a");
        assertThat(store.events(WORKSPACE, DOCUMENT, null, 1, 10))
            .extracting(DocumentLifecycleEvent::eventId)
            .containsExactly("s");
        assertThat(store.events(WORKSPACE, DOCUMENT, Instant.parse("2024-01-02T00:00:00Z"), -1, 10))
            .extracting(DocumentLifecycleEvent::eventId)
            .containsExactly("p", "a");
    }

    @Test
    void findByWorkspaceFiltersOnTheReplayedView() {
        store.appendEvent(event(WORKSPACE, "open", "p1", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", null, "2024-01-01T00:00:00Z", null));
        store.appendEvent(event(WORKSPACE, "closed", "p2", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", "2025-01-01T00:00:00Z", "2024-01-01T00:00:00Z", null));
        store.appendEvent(event(WORKSPACE, "closed", "x2", 1, DocumentEventType.REPEAL,
            "2022-01-01T00:00:00Z", null, "2024-01-02T00:00:00Z", null));

        assertThat(store.findByWorkspace(WORKSPACE, DocumentStatusFilter.IN_FORCE,
            Instant.parse("2024-06-01T00:00:00Z"), null, 10).items())
            .extracting(DocumentValidity::documentId)
            .containsExactly("open");
        assertThat(store.findByWorkspace(WORKSPACE, DocumentStatusFilter.REPEALED,
            Instant.parse("2024-06-01T00:00:00Z"), null, 10).items())
            .extracting(DocumentValidity::documentId)
            .containsExactly("closed");
    }

    @Test
    void overridingProvisionsKeepTheDocumentInTheCandidateSets() {
        store.appendEvent(event(WORKSPACE, DOCUMENT, "p", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", "2021-01-01T00:00:00Z", "2024-01-01T00:00:00Z", null));
        store.appendEvent(overridingEvent(WORKSPACE, DOCUMENT, "a", 1, DocumentEventType.AMEND,
            "2022-01-01T00:00:00Z", "2023-01-01T00:00:00Z", "2024-01-02T00:00:00Z", "art-1"));

        Instant queryAt = Instant.parse("2022-06-01T00:00:00Z");
        assertThat(store.findInForceAt(WORKSPACE, Set.of(), queryAt, null, null, null, 10).items())
            .extracting(DocumentValidity::documentId)
            .containsExactly(DOCUMENT);
        assertThat(store.findOverlapping(WORKSPACE, Set.of(),
            new TimeInterval(queryAt, Instant.parse("2022-07-01T00:00:00Z"), PRECISION),
            null, null, null, 10).items()).hasSize(1);

        DocumentProvisionValidity provision = store.provisionsAsOf(WORKSPACE, DOCUMENT, null).get(0);
        assertThat(provision.provisionId()).isEqualTo("art-1");
        assertThat(provision.overrideDocumentWindow()).isTrue();
        assertThat(provision.inForceWindows()).containsExactly(
            new TimeInterval(Instant.parse("2022-01-01T00:00:00Z"),
                Instant.parse("2023-01-01T00:00:00Z"), PRECISION));
    }

    @Test
    void workspaceReadsDefaultToTheWallClockWhenKnownAsOfIsAbsent() {
        store.appendEvent(event(WORKSPACE, DOCUMENT, "p", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", null, "2020-01-01T00:00:00Z", null));
        assertThat(store.findByWorkspace(WORKSPACE, DocumentStatusFilter.IN_FORCE, null, null, 10).items())
            .hasSize(1);
        assertThat(store.findByWorkspace(WORKSPACE, DocumentStatusFilter.REPEALED, null, null, 10).items())
            .isEmpty();

        store.appendEvent(event(WORKSPACE, DOCUMENT, "r", 1, DocumentEventType.REPEAL,
            "2021-01-01T00:00:00Z", null, "2021-01-01T00:00:00Z", null));

        assertThat(store.findByWorkspace(WORKSPACE, DocumentStatusFilter.IN_FORCE, null, null, 10).items())
            .isEmpty();
        assertThat(store.findByWorkspace(WORKSPACE, DocumentStatusFilter.REPEALED, null, null, 10).items())
            .extracting(DocumentValidity::documentId)
            .containsExactly(DOCUMENT);
    }

    @Test
    void provisionOnlyEndingsDoNotRepealTheWholeDocument() {
        store.appendEvent(event(WORKSPACE, DOCUMENT, "p", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", null, "2020-01-01T00:00:00Z", null));
        store.appendEvent(event(WORKSPACE, DOCUMENT, "pr", 1, DocumentEventType.REPEAL,
            "2021-01-01T00:00:00Z", null, "2021-01-01T00:00:00Z", "art-1"));

        assertThat(store.findByWorkspace(WORKSPACE, DocumentStatusFilter.REPEALED, null, null, 10).items())
            .isEmpty();
        assertThat(store.findByWorkspace(WORKSPACE, DocumentStatusFilter.IN_FORCE, null, null, 10).items())
            .hasSize(1);

        DocumentProvisionValidity provision = store.provisionsAsOf(WORKSPACE, DOCUMENT, null).get(0);
        assertThat(provision.inForceWindows()).containsExactly(
            new TimeInterval(Instant.parse("2020-01-01T00:00:00Z"),
                Instant.parse("2021-01-01T00:00:00Z"), PRECISION));
    }

    @Test
    void correctedRepealDatesUseTransactionTimeAndHalfOpenBoundaries() {
        store.appendEvent(event(WORKSPACE, DOCUMENT, "p", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", null, "2020-01-01T00:00:00Z", null));
        store.appendEvent(event(WORKSPACE, DOCUMENT, "r", 1, DocumentEventType.REPEAL,
            "2022-01-01T00:00:00Z", null, "2022-01-01T00:00:00Z", null));
        store.appendEvent(new DocumentLifecycleEvent(
            "c", WORKSPACE, DOCUMENT, 2, "key-c", DocumentEventType.CORRECT,
            Instant.parse("2025-01-01T00:00:00Z"), null,
            Instant.parse("2023-01-01T00:00:00Z"), PRECISION, null, null, false,
            "r", List.of(new EventCorrection(EventCorrection.FIELD_EFFECTIVE_AT, null,
                "\"2025-01-01T00:00:00Z\"")), false, null, null));

        // Before the correction was recorded the original repeal still governs.
        assertThat(store.findByWorkspace(WORKSPACE, DocumentStatusFilter.REPEALED,
            Instant.parse("2022-06-01T00:00:00Z"), null, 10).items()).hasSize(1);

        // After the correction the document stays in force until the corrected date.
        assertThat(store.findByWorkspace(WORKSPACE, DocumentStatusFilter.REPEALED,
            Instant.parse("2024-12-31T23:59:59Z"), null, 10).items()).isEmpty();
        assertThat(store.findByWorkspace(WORKSPACE, DocumentStatusFilter.REPEALED,
            Instant.parse("2025-01-01T00:00:00Z"), null, 10).items()).hasSize(1);
        assertThat(store.findByWorkspace(WORKSPACE, DocumentStatusFilter.IN_FORCE,
            Instant.parse("2024-12-31T23:59:59Z"), null, 10).items()).hasSize(1);
    }

    @Test
    void insertIfAbsentNeverOverwritesAnExistingRow() {
        DocumentValidity original = metadata(WORKSPACE, DOCUMENT, "family-1", "topic-1", "Manual");
        DocumentValidity derived = new DocumentValidity(
            WORKSPACE, DOCUMENT, "derived-family", "derived-topic", DocumentType.OTHER,
            "Derived", null, null, null, null, null,
            List.of(new TimeInterval(Instant.parse("2020-01-01T00:00:00Z"), null, PRECISION)),
            PRECISION, null, false, DocumentStatus.UNKNOWN, 0, null, null, List.of(), null);

        assertThat(store.insertIfAbsent(original)).isTrue();
        assertThat(store.insertIfAbsent(derived)).isFalse();

        DocumentValidity stored = store.find(WORKSPACE, DOCUMENT).orElseThrow();
        assertThat(stored.title()).isEqualTo("Manual");
        assertThat(stored.documentType()).isEqualTo(DocumentType.POLICY);
        assertThat(stored.inForceWindows()).isEmpty();
    }

    @Test
    void deleteAllRemovesValidityEventsAndProvisions() {
        store.appendEvent(event(WORKSPACE, DOCUMENT, "p", 0, DocumentEventType.PUBLISH,
            "2020-01-01T00:00:00Z", null, "2024-01-01T00:00:00Z", null));
        store.appendEvent(event(WORKSPACE, DOCUMENT, "s", 1, DocumentEventType.SUSPEND,
            "2021-01-01T00:00:00Z", null, "2024-01-02T00:00:00Z", "art-1"));

        assertThat(store.provisions(WORKSPACE, DOCUMENT)).isNotEmpty();
        assertThat(store.deleteAll(WORKSPACE, DOCUMENT)).isTrue();

        assertThat(store.find(WORKSPACE, DOCUMENT)).isEmpty();
        assertThat(store.events(WORKSPACE, DOCUMENT, null, -1, 10)).isEmpty();
        assertThat(store.provisions(WORKSPACE, DOCUMENT)).isEmpty();
        assertThat(store.deleteAll(WORKSPACE, DOCUMENT)).isFalse();
    }

    private static DocumentValidity metadata(
        String workspaceId,
        String documentId,
        String familyId,
        String topicKey,
        String title
    ) {
        return new DocumentValidity(
            workspaceId,
            documentId,
            familyId,
            topicKey,
            DocumentType.POLICY,
            title,
            "issuer",
            "CN",
            "no-1",
            "v1",
            Instant.parse("2019-01-01T00:00:00Z"),
            List.of(),
            PRECISION,
            "Asia/Shanghai",
            false,
            DocumentStatus.DRAFT,
            0,
            null,
            null,
            List.of(),
            null
        );
    }

    private static DocumentLifecycleEvent overridingEvent(
        String workspaceId,
        String documentId,
        String eventId,
        long sequence,
        DocumentEventType type,
        String effectiveAt,
        String effectiveTo,
        String recordedAt,
        String provisionId
    ) {
        return new DocumentLifecycleEvent(
            eventId,
            workspaceId,
            documentId,
            sequence,
            "key-" + documentId + "-" + eventId,
            type,
            Instant.parse(effectiveAt),
            Instant.parse(effectiveTo),
            Instant.parse(recordedAt),
            PRECISION,
            null,
            provisionId,
            true,
            null,
            List.of(),
            false,
            null,
            null
        );
    }

    private static DocumentLifecycleEvent event(
        String workspaceId,
        String documentId,
        String eventId,
        long sequence,
        DocumentEventType type,
        String effectiveAt,
        String effectiveTo,
        String recordedAt,
        String provisionId
    ) {
        return new DocumentLifecycleEvent(
            eventId,
            workspaceId,
            documentId,
            sequence,
            "key-" + documentId + "-" + eventId,
            type,
            effectiveAt == null ? null : Instant.parse(effectiveAt),
            effectiveTo == null ? null : Instant.parse(effectiveTo),
            Instant.parse(recordedAt),
            PRECISION,
            null,
            provisionId,
            false,
            null,
            List.of(),
            false,
            null,
            null
        );
    }
}
