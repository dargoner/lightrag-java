package io.github.lightrag.indexing;

import io.github.lightrag.ontology.Ontology;
import io.github.lightrag.ontology.OntologyRelationContract;
import io.github.lightrag.ontology.OntologyRelationType;
import io.github.lightrag.storage.AtomicStorageProvider;
import io.github.lightrag.storage.InMemoryStorageProvider;
import io.github.lightrag.temporal.AssertionCursor;
import io.github.lightrag.temporal.AssertionQuery;
import io.github.lightrag.temporal.AssertionRetraction;
import io.github.lightrag.temporal.AssertionStatus;
import io.github.lightrag.temporal.DocumentStatus;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.DocumentValidity;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.RelationProjectionStore;
import io.github.lightrag.temporal.ReplacementStatus;
import io.github.lightrag.temporal.RetractionAudit;
import io.github.lightrag.temporal.SourceReplacement;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalProfile;
import io.github.lightrag.temporal.TemporalProfileKind;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.ValidityRequirement;
import io.github.lightrag.temporal.ValiditySource;
import io.github.lightrag.types.Entity;
import io.github.lightrag.types.ExtractedRelation;
import io.github.lightrag.types.ExtractionResult;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AssertionIngestWriterTest {

    private static final String WORKSPACE = "ws-temporal";
    private static final String DOCUMENT = "km1";
    private static final Instant IN_FORCE_FROM = Instant.parse("2026-04-01T00:00:00Z");
    private static final Instant IN_FORCE_TO = Instant.parse("2031-03-31T00:00:00Z");
    private static final TemporalProfile DOCUMENT_SCOPED = new TemporalProfile(
        TemporalProfileKind.STATE_WINDOW,
        ValidityRequirement.REQUIRED,
        TimePrecision.DAY,
        true,
        true,
        ValiditySource.DOCUMENT_ONLY,
        Set.of(DocumentType.REGULATION)
    );

    private static final String CHUNK_OLD = DOCUMENT + ":0";
    private static final String CHUNK_NEW = DOCUMENT + ":1";

    @Test
    void documentScopedRelationWritesAssertionAndProjectsEdge() {
        InMemoryStorageProvider storage = InMemoryStorageProvider.create();
        storage.documentValidityStore().upsert(documentValidity());
        AssertionIngestWriter writer = AssertionIngestWriter.create(
            WORKSPACE, storage, ontology("发布", DOCUMENT_SCOPED), null
        );

        writer.write(DOCUMENT, graph(), List.of(chunk()));

        List<RelationAssertion> assertions = storage.relationAssertionStore().exportAll(WORKSPACE);
        assertThat(assertions).hasSize(1);
        RelationAssertion assertion = assertions.get(0);
        assertThat(assertion.relationType()).isEqualTo("发布");
        assertThat(assertion.subject().entityId()).isEqualTo("甲公司");
        assertThat(assertion.object().entityId()).isEqualTo("乙公司");
        assertThat(assertion.validitySource()).isEqualTo(ValiditySource.DOCUMENT_ONLY);
        assertThat(assertion.timeUnknown()).isFalse();
        assertThat(assertion.validFrom()).isEqualTo(IN_FORCE_FROM);
        assertThat(assertion.validTo()).isEqualTo(IN_FORCE_TO);
        assertThat(assertion.evidence()).hasSize(1);
        assertThat(assertion.evidence().get(0).documentId()).isEqualTo(DOCUMENT);
        assertThat(assertion.projectedEdgeId()).isNotNull();

        String edgeId = FactIdentity.edgeId(
            WORKSPACE, "发布", assertion.directionality(), "甲公司", "乙公司"
        );
        assertThat(assertion.projectedEdgeId()).isEqualTo(edgeId);
        RelationEdgeProjection projection = storage.relationProjectionStore()
            .find(WORKSPACE, edgeId)
            .orElseThrow();
        assertThat(projection.assertionIds()).containsExactly(assertion.assertionId());
    }

    @Test
    void rewritingTheSameExtractionDoesNotDuplicateTheAssertion() {
        InMemoryStorageProvider storage = InMemoryStorageProvider.create();
        storage.documentValidityStore().upsert(documentValidity());
        AssertionIngestWriter writer = AssertionIngestWriter.create(
            WORKSPACE, storage, ontology("发布", DOCUMENT_SCOPED), null
        );

        writer.write(DOCUMENT, graph(), List.of(chunk()));
        writer.write(DOCUMENT, graph(), List.of(chunk()));

        assertThat(storage.relationAssertionStore().exportAll(WORKSPACE)).hasSize(1);
        assertThat(storage.relationProjectionStore().findAll(WORKSPACE)).hasSize(1);
    }

    @Test
    void relationWithoutTemporalProfileStaysGraphOnly() {
        InMemoryStorageProvider storage = InMemoryStorageProvider.create();
        storage.documentValidityStore().upsert(documentValidity());
        AssertionIngestWriter writer = AssertionIngestWriter.create(
            WORKSPACE, storage, ontology("合作", null), null
        );

        assertThat(writer).isNull();
        assertThat(storage.relationAssertionStore().exportAll(WORKSPACE)).isEmpty();
    }

    @Test
    void missingDocumentValidityStillRecordsAnUnknownTimeAssertion() {
        InMemoryStorageProvider storage = InMemoryStorageProvider.create();
        AssertionIngestWriter writer = AssertionIngestWriter.create(
            WORKSPACE, storage, ontology("发布", DOCUMENT_SCOPED), null
        );

        writer.write(DOCUMENT, graph(), List.of(chunk()));

        List<RelationAssertion> assertions = storage.relationAssertionStore().exportAll(WORKSPACE);
        assertThat(assertions).hasSize(1);
        assertThat(assertions.get(0).timeUnknown()).isTrue();
        assertThat(assertions.get(0).validFrom()).isNull();
        RelationEdgeProjection projection = storage.relationProjectionStore()
            .find(WORKSPACE, assertions.get(0).projectedEdgeId())
            .orElseThrow();
        assertThat(projection.timeUnknown()).isTrue();
    }

    @Test
    void assertionDateIsWrittenFromOriginalEvidenceInsteadOfDocumentWindow() {
        var storage = InMemoryStorageProvider.create();
        storage.documentValidityStore().upsert(documentValidity());
        var writer = AssertionIngestWriter.create(WORKSPACE, storage,
            ontology("owns", TemporalProfile.stateWindow(TimePrecision.DAY)), null);
        String text = "A owns B since 2024-01-02.";
        var relation = new ExtractedRelation("A", "B", "owns", "ownership", 1.0d, Map.of(),
            "2024-01-02", null, "2024-01-02", null, text, null);
        writer.write(DOCUMENT, graph(), List.of(new GraphAssembler.ChunkExtraction("c1",
            new ExtractionResult(List.of(), List.of(relation), List.of()), List.of(), "source", text)));
        var assertion = storage.relationAssertionStore().exportAll(WORKSPACE).get(0);
        assertThat(assertion.validFrom()).isEqualTo(Instant.parse("2024-01-02T00:00:00Z"));
        assertThat(assertion.validitySource()).isEqualTo(ValiditySource.ASSERTION_ONLY);
        assertThat(assertion.evidence().get(0).quote()).isEqualTo(text);
        assertThat(assertion.evidence().get(0).endOffset()).isEqualTo(text.length());
    }

    @Test
    void assertionScopedRequiredRejectsMissingDatesAndTimelessRemainsExplicit() {
        var required = new TemporalProfile(TemporalProfileKind.STATE_WINDOW, ValidityRequirement.REQUIRED,
            TimePrecision.DAY, true, true, ValiditySource.ASSERTION_ONLY, Set.of());
        var storage = InMemoryStorageProvider.create();
        var writer = AssertionIngestWriter.create(WORKSPACE, storage, ontology("发布", required), null);
        writer.write(DOCUMENT, graph(), List.of(chunk()));
        assertThat(storage.relationAssertionStore().exportAll(WORKSPACE)).isEmpty();
        var timeless = AssertionIngestWriter.create(WORKSPACE, storage, ontology("发布", TemporalProfile.timeless()), null);
        timeless.write(DOCUMENT, graph(), List.of(chunk()));
        var assertion = storage.relationAssertionStore().exportAll(WORKSPACE).get(0);
        assertThat(assertion.timeUnknown()).isFalse();
        assertThat(assertion.timeKind()).isEqualTo(io.github.lightrag.temporal.TimeKind.TIMELESS);
    }

    @Test
    void replacedSourceIsRetractedAndProjectionUsesOnlyTheNewSource() {
        InMemoryStorageProvider storage = InMemoryStorageProvider.create();
        storage.documentValidityStore().upsert(documentValidity());
        AssertionIngestWriter writer = AssertionIngestWriter.create(
            WORKSPACE, storage, ontology("发布", DOCUMENT_SCOPED), null
        );

        writer.write(DOCUMENT, graph(), List.of(chunk()));
        RelationAssertion first = storage.relationAssertionStore().exportAll(WORKSPACE).get(0);
        assertThat(first.status()).isEqualTo(AssertionStatus.ACTIVE);

        SourceReplacement replacement = registerReplacement(storage, "op-reprocess-1", CHUNK_OLD);
        GraphAssembler.ChunkExtraction newChunk = extraction(CHUNK_NEW, null,
            new ExtractedRelation("甲公司", "乙公司", "发布", "甲公司发布乙公司", 1.0d));
        writer.write(DOCUMENT, graph(), List.of(newChunk));

        List<RelationAssertion> all = storage.relationAssertionStore().exportAll(WORKSPACE);
        assertThat(all).hasSize(2);
        RelationAssertion retracted = all.stream()
            .filter(a -> a.assertionId().equals(first.assertionId())).findFirst().orElseThrow();
        RelationAssertion active = all.stream()
            .filter(a -> a.status() == AssertionStatus.ACTIVE).findFirst().orElseThrow();
        assertThat(retracted.status()).isEqualTo(AssertionStatus.RETRACTED);
        assertThat(active.sourceChunkId()).isEqualTo(CHUNK_NEW);

        RelationEdgeProjection projection = storage.relationProjectionStore()
            .find(WORKSPACE, active.projectedEdgeId()).orElseThrow();
        assertThat(projection.assertionIds()).containsExactly(active.assertionId());
        assertThat(projection.timeUnknown()).isFalse();

        SourceReplacement applied = storage.sourceReplacementStore()
            .find(WORKSPACE, replacement.operationId()).orElseThrow();
        assertThat(applied.status()).isEqualTo(ReplacementStatus.APPLIED);
    }

    @Test
    void rewritingTheSameChunkKeepsAssertionAndAppliesReplacement() {
        InMemoryStorageProvider storage = InMemoryStorageProvider.create();
        storage.documentValidityStore().upsert(documentValidity());
        AssertionIngestWriter writer = AssertionIngestWriter.create(
            WORKSPACE, storage, ontology("发布", DOCUMENT_SCOPED), null
        );

        writer.write(DOCUMENT, graph(), List.of(chunk()));
        RelationAssertion first = storage.relationAssertionStore().exportAll(WORKSPACE).get(0);

        SourceReplacement replacement = registerReplacement(storage, "op-reprocess-2", CHUNK_OLD);
        writer.write(DOCUMENT, graph(), List.of(chunk()));

        RelationAssertion after = storage.relationAssertionStore().exportAll(WORKSPACE).get(0);
        assertThat(after.assertionId()).isEqualTo(first.assertionId());
        assertThat(after.status()).isEqualTo(AssertionStatus.ACTIVE);

        SourceReplacement applied = storage.sourceReplacementStore()
            .find(WORKSPACE, replacement.operationId()).orElseThrow();
        assertThat(applied.status()).isEqualTo(ReplacementStatus.APPLIED);
    }

    @Test
    void chunkLevelWriteDoesNotConvergePendingReplacement() {
        InMemoryStorageProvider storage = InMemoryStorageProvider.create();
        storage.documentValidityStore().upsert(documentValidity());
        AssertionIngestWriter writer = AssertionIngestWriter.create(
            WORKSPACE, storage, ontology("发布", DOCUMENT_SCOPED), null
        );

        writer.write(DOCUMENT, graph(), List.of(chunk()));
        SourceReplacement replacement = registerReplacement(storage, "op-reprocess-3", CHUNK_OLD);

        writer.writeChunk(DOCUMENT, graph(), List.of(chunk()));

        List<RelationAssertion> assertions = storage.relationAssertionStore().exportAll(WORKSPACE);
        assertThat(assertions).hasSize(1);
        assertThat(assertions.get(0).status()).isEqualTo(AssertionStatus.ACTIVE);

        SourceReplacement pending = storage.sourceReplacementStore()
            .find(WORKSPACE, replacement.operationId()).orElseThrow();
        assertThat(pending.status()).isEqualTo(ReplacementStatus.REGISTERED);
    }

    @Test
    void retractionKeepsHistoryAndKnownAsOfLookupBeforeIt() {
        InMemoryStorageProvider storage = InMemoryStorageProvider.create();
        storage.documentValidityStore().upsert(documentValidity());
        AssertionIngestWriter writer = AssertionIngestWriter.create(
            WORKSPACE, storage, ontology("发布", DOCUMENT_SCOPED), null
        );

        writer.write(DOCUMENT, graph(), List.of(chunk()));
        RelationAssertion before = storage.relationAssertionStore().exportAll(WORKSPACE).get(0);
        Instant recordedAt = before.recordedAt();

        SourceReplacement replacement = registerReplacement(storage, "op-reprocess-4", CHUNK_OLD);
        GraphAssembler.ChunkExtraction newChunk = extraction(CHUNK_NEW, null,
            new ExtractedRelation("甲公司", "乙公司", "发布", "甲公司发布乙公司", 1.0d));
        writer.write(DOCUMENT, graph(), List.of(newChunk));

        RelationAssertion retracted = storage.relationAssertionStore()
            .find(WORKSPACE, before.assertionId()).orElseThrow();
        assertThat(retracted.status()).isEqualTo(AssertionStatus.RETRACTED);
        assertThat(retracted.retractedAt()).isAfter(recordedAt);

        AssertionRetraction audit = storage.relationAssertionStore()
            .findRetraction(WORKSPACE, before.assertionId()).orElseThrow();
        assertThat(audit.audit().reason()).isEqualTo(RetractionAudit.SOURCE_REPLACED);
        assertThat(audit.audit().operationId()).isEqualTo(replacement.operationId());
        assertThat(audit.audit().actor()).isEqualTo("test-actor");
        assertThat(audit.audit().taskId()).isEqualTo("task-1");

        String edgeId = before.projectedEdgeId();
        List<RelationAssertion> historical = storage.relationAssertionStore()
            .findByEdge(WORKSPACE, edgeId,
                AssertionQuery.current().withKnownAsOf(recordedAt),
                AssertionCursor.start(), 10)
            .items();
        assertThat(historical).extracting(RelationAssertion::assertionId)
            .containsExactly(before.assertionId());

        List<RelationAssertion> current = storage.relationAssertionStore()
            .findByEdge(WORKSPACE, edgeId, AssertionQuery.current(), AssertionCursor.start(), 10)
            .items();
        assertThat(current).extracting(RelationAssertion::assertionId)
            .doesNotContain(before.assertionId())
            .hasSize(1);
    }

    @Test
    void projectionFailureKeepsReplacementRegisteredUntilRetry() {
        InMemoryStorageProvider delegate = InMemoryStorageProvider.create();
        delegate.documentValidityStore().upsert(documentValidity());
        AtomicBoolean failProjections = new AtomicBoolean(false);
        AtomicStorageProvider storage = failingProjectionProvider(delegate, failProjections);
        AssertionIngestWriter writer = AssertionIngestWriter.create(
            WORKSPACE, storage, ontology("发布", DOCUMENT_SCOPED), null
        );

        writer.write(DOCUMENT, graph(), List.of(chunk()));
        RelationAssertion old = delegate.relationAssertionStore().exportAll(WORKSPACE).get(0);
        SourceReplacement replacement = registerReplacement(delegate, "op-reprocess-5", CHUNK_OLD);

        GraphAssembler.ChunkExtraction newChunk = extraction(CHUNK_NEW, null,
            new ExtractedRelation("甲公司", "乙公司", "发布", "甲公司发布乙公司", 1.0d));
        failProjections.set(true);
        assertThatThrownBy(() -> writer.write(DOCUMENT, graph(), List.of(newChunk)))
            .isInstanceOf(TemporalValidationException.class)
            .satisfies(t -> {
                TemporalValidationException ex = (TemporalValidationException) t;
                assertThat(ex.code()).isEqualTo(TemporalDiagnostics.TEMPORAL_PROJECTION_FAILED);
            });

        RelationAssertion retracted = delegate.relationAssertionStore()
            .find(WORKSPACE, old.assertionId()).orElseThrow();
        assertThat(retracted.status()).isEqualTo(AssertionStatus.RETRACTED);

        SourceReplacement stillPending = delegate.sourceReplacementStore()
            .find(WORKSPACE, replacement.operationId()).orElseThrow();
        assertThat(stillPending.status()).isEqualTo(ReplacementStatus.REGISTERED);

        failProjections.set(false);
        writer.write(DOCUMENT, graph(), List.of(newChunk));

        RelationEdgeProjection projection = delegate.relationProjectionStore()
            .find(WORKSPACE, old.projectedEdgeId()).orElseThrow();
        assertThat(projection.assertionIds()).doesNotContain(old.assertionId()).hasSize(1);

        SourceReplacement applied = delegate.sourceReplacementStore()
            .find(WORKSPACE, replacement.operationId()).orElseThrow();
        assertThat(applied.status()).isEqualTo(ReplacementStatus.APPLIED);
    }

    @Test
    void alternatingDatedAndUnknownExtractionsLeaveOnlyLatestSourceActive() {
        InMemoryStorageProvider storage = InMemoryStorageProvider.create();
        AssertionIngestWriter writer = AssertionIngestWriter.create(
            WORKSPACE, storage, ontology("发布", TemporalProfile.stateWindow(TimePrecision.DAY)), null
        );

        String datedText = "甲公司发布乙公司，生效日期 2026-04-01。";
        GraphAssembler.ChunkExtraction datedChunk = extraction(CHUNK_OLD, datedText,
            new ExtractedRelation("甲公司", "乙公司", "发布", "甲公司发布乙公司", 1.0d, Map.of(),
                "2026-04-01", null, "2026-04-01", null, datedText, null));
        writer.write(DOCUMENT, graph(), List.of(datedChunk));
        RelationAssertion dated = currentAssertion(storage);
        assertThat(dated.timeUnknown()).isFalse();
        assertThat(dated.validFrom()).isEqualTo(Instant.parse("2026-04-01T00:00:00Z"));

        String unknownText = "甲公司发布乙公司。";
        GraphAssembler.ChunkExtraction unknownChunk = extraction(CHUNK_NEW, unknownText,
            new ExtractedRelation("甲公司", "乙公司", "发布", "甲公司发布乙公司", 1.0d));
        registerReplacement(storage, "op-reprocess-6a", CHUNK_OLD);
        writer.write(DOCUMENT, graph(), List.of(unknownChunk));
        RelationAssertion unknown = currentAssertion(storage);
        assertThat(unknown.timeUnknown()).isTrue();
        assertThat(unknown.sourceChunkId()).isEqualTo(CHUNK_NEW);

        String nextDatedText = "甲公司发布乙公司，生效日期 2027-01-01。";
        String chunkThird = DOCUMENT + ":2";
        GraphAssembler.ChunkExtraction nextDatedChunk = extraction(chunkThird, nextDatedText,
            new ExtractedRelation("甲公司", "乙公司", "发布", "甲公司发布乙公司", 1.0d, Map.of(),
                "2027-01-01", null, "2027-01-01", null, nextDatedText, null));
        registerReplacement(storage, "op-reprocess-6b", CHUNK_NEW);
        writer.write(DOCUMENT, graph(), List.of(nextDatedChunk));
        RelationAssertion latest = currentAssertion(storage);
        assertThat(latest.timeUnknown()).isFalse();
        assertThat(latest.validFrom()).isEqualTo(Instant.parse("2027-01-01T00:00:00Z"));
        assertThat(latest.sourceChunkId()).isEqualTo(chunkThird);

        List<RelationAssertion> all = storage.relationAssertionStore().exportAll(WORKSPACE);
        assertThat(all).hasSize(3);
        assertThat(all.stream().filter(a -> a.status() == AssertionStatus.ACTIVE)).hasSize(1);

        RelationEdgeProjection projection = storage.relationProjectionStore()
            .find(WORKSPACE, latest.projectedEdgeId()).orElseThrow();
        assertThat(projection.assertionIds()).containsExactly(latest.assertionId());
        assertThat(projection.timeUnknown()).isFalse();
    }

    @Test
    void edgeWithoutRemainingActiveAssertionIsTombstoned() {
        InMemoryStorageProvider storage = InMemoryStorageProvider.create();
        storage.documentValidityStore().upsert(documentValidity());
        AssertionIngestWriter writer = AssertionIngestWriter.create(
            WORKSPACE, storage, ontology("发布", DOCUMENT_SCOPED), null
        );

        writer.write(DOCUMENT, graph(), List.of(chunk()));
        RelationAssertion assertion = storage.relationAssertionStore().exportAll(WORKSPACE).get(0);
        String edgeId = assertion.projectedEdgeId();
        assertThat(storage.relationProjectionStore().find(WORKSPACE, edgeId)).isPresent();

        registerReplacement(storage, "op-reprocess-7", CHUNK_OLD);
        writer.write(DOCUMENT, graph(), List.of());

        RelationAssertion retracted = storage.relationAssertionStore()
            .find(WORKSPACE, assertion.assertionId()).orElseThrow();
        assertThat(retracted.status()).isEqualTo(AssertionStatus.RETRACTED);

        assertThat(storage.relationProjectionStore().find(WORKSPACE, edgeId)).isEmpty();
        assertThat(storage.relationProjectionStore().findAllIncludingTombstones(WORKSPACE))
            .anyMatch(p -> p.edgeId().equals(edgeId) && p.tombstone());
    }

    private static Ontology ontology(String relationLabel, TemporalProfile profile) {
        OntologyRelationContract contract = profile == null
            ? null
            : new OntologyRelationContract(
                null, null, List.of(), List.of(), null, profile, null
            );
        return new Ontology(
            List.of(),
            List.of(new OntologyRelationType(
                relationLabel, null, List.of(), List.of(), null, contract
            )),
            null,
            Map.of()
        );
    }

    private static DocumentValidity documentValidity() {
        return new DocumentValidity(
            WORKSPACE,
            DOCUMENT,
            null,
            null,
            DocumentType.REGULATION,
            null,
            null,
            null,
            null,
            null,
            null,
            List.of(new TimeInterval(IN_FORCE_FROM, IN_FORCE_TO, TimePrecision.DAY)),
            TimePrecision.DAY,
            "UTC",
            false,
            DocumentStatus.EFFECTIVE,
            0L,
            null,
            null,
            List.of(),
            null
        );
    }

    private static GraphAssembler.Graph graph() {
        return new GraphAssembler.Graph(
            List.of(
                new Entity("甲公司", "甲公司", "公司", "甲公司", List.of(), List.of(DOCUMENT + ":0")),
                new Entity("乙公司", "乙公司", "公司", "乙公司", List.of(), List.of(DOCUMENT + ":0"))
            ),
            List.of(),
            Map.of()
        );
    }

    private static GraphAssembler.ChunkExtraction chunk() {
        return new GraphAssembler.ChunkExtraction(
            DOCUMENT + ":0",
            new ExtractionResult(
                List.of(),
                List.of(new ExtractedRelation(
                    "甲公司", "乙公司", "发布", "甲公司发布乙公司", 1.0d
                )),
                List.of()
            )
        );
    }

    private static SourceReplacement registerReplacement(
        InMemoryStorageProvider storage,
        String operationId,
        String... chunkIds
    ) {
        return storage.sourceReplacementStore().register(SourceReplacement.registered(
            WORKSPACE,
            operationId,
            DOCUMENT,
            List.of(chunkIds),
            "REPROCESS",
            "test-actor",
            "task-1",
            Instant.now()
        ));
    }

    private static GraphAssembler.ChunkExtraction extraction(
        String chunkId,
        String sourceText,
        ExtractedRelation... relations
    ) {
        return new GraphAssembler.ChunkExtraction(
            chunkId,
            new ExtractionResult(List.of(), List.of(relations), List.of()),
            List.of(),
            "source",
            sourceText
        );
    }

    private static RelationAssertion currentAssertion(InMemoryStorageProvider storage) {
        List<RelationAssertion> active = storage.relationAssertionStore().exportAll(WORKSPACE).stream()
            .filter(a -> a.status() == AssertionStatus.ACTIVE)
            .toList();
        assertThat(active).hasSize(1);
        return active.get(0);
    }

    private static AtomicStorageProvider failingProjectionProvider(
        InMemoryStorageProvider delegate,
        AtomicBoolean failProjections
    ) {
        return (AtomicStorageProvider) Proxy.newProxyInstance(
            AssertionIngestWriterTest.class.getClassLoader(),
            new Class<?>[]{AtomicStorageProvider.class},
            (proxy, method, args) -> {
                Object result = method.invoke(delegate, args);
                if ("relationProjectionStore".equals(method.getName())
                    && result instanceof RelationProjectionStore projectionStore) {
                    return Proxy.newProxyInstance(
                        AssertionIngestWriterTest.class.getClassLoader(),
                        new Class<?>[]{RelationProjectionStore.class},
                        (p2, m2, a2) -> {
                            if (failProjections.get()
                                && ("saveIfNewer".equals(m2.getName()) || "delete".equals(m2.getName()))) {
                                throw new IllegalStateException("projection store unavailable");
                            }
                            return m2.invoke(projectionStore, a2);
                        }
                    );
                }
                return result;
            }
        );
    }
}
