package io.github.lightrag.indexing;

import io.github.lightrag.ontology.Ontology;
import io.github.lightrag.ontology.OntologyRelationContract;
import io.github.lightrag.ontology.OntologyRelationType;
import io.github.lightrag.storage.InMemoryStorageProvider;
import io.github.lightrag.temporal.DocumentStatus;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.DocumentValidity;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.TemporalProfile;
import io.github.lightrag.temporal.TemporalProfileKind;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.ValidityRequirement;
import io.github.lightrag.temporal.ValiditySource;
import io.github.lightrag.types.Entity;
import io.github.lightrag.types.ExtractedRelation;
import io.github.lightrag.types.ExtractionResult;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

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
}
