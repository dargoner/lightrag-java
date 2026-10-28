package io.github.lightrag.indexing;

import io.github.lightrag.model.ChatModel;
import io.github.lightrag.ontology.Ontology;
import io.github.lightrag.ontology.OntologyRelationContract;
import io.github.lightrag.ontology.OntologyRelationType;
import io.github.lightrag.storage.InMemoryStorageProvider;
import io.github.lightrag.temporal.DocumentStatus;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.DocumentValidity;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.SourceTextProof;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalProfile;
import io.github.lightrag.temporal.TemporalProfileKind;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.ValidityRequirement;
import io.github.lightrag.temporal.ValiditySource;
import io.github.lightrag.types.Chunk;
import io.github.lightrag.types.Entity;
import io.github.lightrag.types.ExtractedRelation;
import io.github.lightrag.types.ExtractionResult;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class TemporalSourceTextProofTest {

    private static final String WORKSPACE = "ws-temporal";
    private static final String DOCUMENT = "km1";
    private static final String TEXT = "A owns B since 2024-01-02.";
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

    @Test
    void digestIsExactUtf8Sha256WithoutNormalization() {
        assertThat(SourceTextProof.sha256(TEXT))
            .isEqualTo("5961d43010974315a5bcb36a09f59ab859f683bef60da09e01b933a9325c70a2");
        assertThat(SourceTextProof.sha256(TEXT + " "))
            .isEqualTo("38a521d610045e37c0539181968e032ed7e84d0951b59be7b197f75105fdaf57");
        assertThat(SourceTextProof.sha256("中文")).isNotEqualTo(SourceTextProof.sha256("中文 "));
        assertThat(SourceTextProof.sha256(null)).isNull();
        assertThat(SourceTextProof.isProof(SourceTextProof.sha256(TEXT))).isTrue();
        assertThat(SourceTextProof.isProof("A")).isFalse();
        assertThat(SourceTextProof.withoutReserved(Map.of(SourceTextProof.RESERVED_ATTRIBUTE, "x", "k", "v")))
            .containsExactlyEntriesOf(Map.of("k", "v"));
    }

    @Test
    void extractionAttachesChunkTextProofAndKeepsItOutOfAttributes() {
        ChatModel model = request -> """
            {"entities": [{"name":"A","type":"entity","description":"","aliases":[]},
                          {"name":"B","type":"entity","description":"","aliases":[]}],
             "relations": [{"source_entity":"A","target_entity":"B","relationship_keywords":"owns",
               "relationship_description":"ownership"}]}
            """;
        var relation = new KnowledgeExtractor(model, 0, 10_000)
            .extract(new Chunk("doc-1:0", "doc-1", TEXT, TEXT.length(), 0, Map.of()))
            .relations().get(0);

        assertThat(relation.sourceTextSha256()).isEqualTo(SourceTextProof.sha256(TEXT));
        assertThat(relation.attributes()).doesNotContainKey(SourceTextProof.RESERVED_ATTRIBUTE);
    }

    @Test
    void proofIsPersistedButExcludedFromTheBusinessKey() {
        var withProof = InMemoryStorageProvider.create();
        var withoutProof = InMemoryStorageProvider.create();
        for (var storage : List.of(withProof, withoutProof)) {
            storage.documentValidityStore().upsert(documentValidity());
        }

        writer(withProof).write(DOCUMENT, graph(), List.of(proofedExtraction(TEXT, proofOf(TEXT))));
        writer(withoutProof).write(DOCUMENT, graph(), List.of(proofedExtraction(TEXT, null)));

        RelationAssertion proved = withProof.relationAssertionStore().exportAll(WORKSPACE).get(0);
        RelationAssertion legacy = withoutProof.relationAssertionStore().exportAll(WORKSPACE).get(0);
        assertThat(proved.attributes()).containsEntry(SourceTextProof.RESERVED_ATTRIBUTE, proofOf(TEXT));
        assertThat(legacy.attributes()).doesNotContainKey(SourceTextProof.RESERVED_ATTRIBUTE);
        assertThat(proved.idempotencyKey()).isEqualTo(legacy.idempotencyKey());
    }

    @Test
    void modelSuppliedProofCannotOverrideTheChunkTextProof() {
        var storage = InMemoryStorageProvider.create();
        storage.documentValidityStore().upsert(documentValidity());
        var forged = new ExtractedRelation("A", "B", "发布", "ownership", 1.0d,
            Map.of(SourceTextProof.RESERVED_ATTRIBUTE, "f".repeat(64)))
            .withSourceTextSha256(proofOf(TEXT));

        writer(storage).write(DOCUMENT, graph(), List.of(extractionWithRelation(TEXT, forged)));

        RelationAssertion assertion = storage.relationAssertionStore().exportAll(WORKSPACE).get(0);
        assertThat(assertion.attributes()).containsEntry(SourceTextProof.RESERVED_ATTRIBUTE, proofOf(TEXT));
    }

    @Test
    void changedSourceTextForTheSameBusinessKeyIsRejectedWithDiagnostic() {
        var storage = InMemoryStorageProvider.create();
        storage.documentValidityStore().upsert(documentValidity());
        var writer = writer(storage);
        writer.write(DOCUMENT, graph(), List.of(proofedExtraction(TEXT, proofOf(TEXT))));

        var failure = catchThrowableOfType(
            () -> writer.write(DOCUMENT, graph(), List.of(proofedExtraction(TEXT + " ", proofOf(TEXT + " ")))),
            TemporalValidationException.class
        );

        assertThat(failure).isNotNull();
        assertThat(failure.code()).isEqualTo(TemporalDiagnostics.TEMPORAL_SOURCE_TEXT_INCONSISTENT);
        List<RelationAssertion> assertions = storage.relationAssertionStore().exportAll(WORKSPACE);
        assertThat(assertions).hasSize(1);
        assertThat(assertions.get(0).attributes())
            .containsEntry(SourceTextProof.RESERVED_ATTRIBUTE, proofOf(TEXT));
    }

    @Test
    void legacyAssertionWithoutProofIsNeverOverwrittenByARepair() {
        var storage = InMemoryStorageProvider.create();
        storage.documentValidityStore().upsert(documentValidity());
        var writer = writer(storage);
        writer.write(DOCUMENT, graph(), List.of(proofedExtraction(TEXT, null)));

        writer.write(DOCUMENT, graph(), List.of(proofedExtraction(TEXT, proofOf(TEXT))));

        List<RelationAssertion> assertions = storage.relationAssertionStore().exportAll(WORKSPACE);
        assertThat(assertions).hasSize(1);
        assertThat(assertions.get(0).attributes()).doesNotContainKey(SourceTextProof.RESERVED_ATTRIBUTE);
    }

    private static AssertionIngestWriter writer(InMemoryStorageProvider storage) {
        return AssertionIngestWriter.create(WORKSPACE, storage, ontology(), null);
    }

    private static GraphAssembler.ChunkExtraction proofedExtraction(String text, String proof) {
        var relation = new ExtractedRelation("A", "B", "发布", "ownership", 1.0d);
        return new GraphAssembler.ChunkExtraction(
            DOCUMENT + ":0",
            new ExtractionResult(List.of(), List.of(proof == null ? relation : relation.withSourceTextSha256(proof)), List.of()),
            List.of(),
            "",
            text
        );
    }

    private static GraphAssembler.ChunkExtraction extractionWithRelation(String text, ExtractedRelation relation) {
        return new GraphAssembler.ChunkExtraction(
            DOCUMENT + ":0",
            new ExtractionResult(List.of(), List.of(relation), List.of()),
            List.of(),
            "",
            text
        );
    }

    private static String proofOf(String text) {
        return SourceTextProof.sha256(text);
    }

    private static Ontology ontology() {
        OntologyRelationContract contract = new OntologyRelationContract(
            null, null, List.of(), List.of(), null, DOCUMENT_SCOPED, null
        );
        return new Ontology(
            List.of(),
            List.of(new OntologyRelationType("发布", null, List.of(), List.of(), null, contract)),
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
                new Entity("A", "A", "公司", "A", List.of(), List.of(DOCUMENT + ":0")),
                new Entity("B", "B", "公司", "B", List.of(), List.of(DOCUMENT + ":0"))
            ),
            List.of(),
            Map.of()
        );
    }
}
