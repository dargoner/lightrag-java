package io.github.lightrag.indexing;

import io.github.lightrag.ontology.ExtractionMode;
import io.github.lightrag.ontology.Identity;
import io.github.lightrag.ontology.Ontology;
import io.github.lightrag.ontology.OntologyJsonCodec;
import io.github.lightrag.ontology.OntologyRelationContract;
import io.github.lightrag.ontology.OntologyRelationType;
import io.github.lightrag.storage.AtomicStorageProvider;
import io.github.lightrag.temporal.AssertionEvidence;
import io.github.lightrag.temporal.DocumentValidity;
import io.github.lightrag.temporal.DocumentValidityPolicy;
import io.github.lightrag.temporal.DocumentValiditySnapshot;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationAssertionStore;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.RelationProjectionOutbox;
import io.github.lightrag.temporal.RelationProjectionStore;
import io.github.lightrag.temporal.extraction.AssertionExtractionContract;
import io.github.lightrag.temporal.extraction.AssertionExtractionValidator;
import io.github.lightrag.temporal.extraction.ExtractedAssertion;
import io.github.lightrag.temporal.extraction.ExtractionDecision;
import io.github.lightrag.temporal.projection.EdgeProjector;
import io.github.lightrag.types.ExtractedRelation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Materializes temporal assertions for extracted relations whose ontology relation type declares a
 * temporal profile, then projects the affected predicate edges.
 *
 * <p>The extraction model emits no valid-time expressions, so an assertion only inherits a window
 * when its profile is document-scoped ({@code DOCUMENT_ONLY}); an assertion-only profile is stored
 * as time-unknown. Relations without a temporal profile remain graph-only. Projection is
 * synchronous because hosts do not run an outbox consumer: enqueuing events that never drain would
 * only inflate lag.
 */
final class AssertionIngestWriter {

    private static final Logger log = LoggerFactory.getLogger(AssertionIngestWriter.class);

    private final String workspaceId;
    private final AtomicStorageProvider storageProvider;
    private final AssertionExtractionContract contract;
    private final Map<String, OntologyRelationType> temporalRelationTypes;
    private final ExtractionMode mode;
    private final AssertionExtractionValidator validator = new AssertionExtractionValidator();

    private AssertionIngestWriter(
        String workspaceId,
        AtomicStorageProvider storageProvider,
        AssertionExtractionContract contract,
        Map<String, OntologyRelationType> temporalRelationTypes,
        ExtractionMode mode
    ) {
        this.workspaceId = workspaceId;
        this.storageProvider = storageProvider;
        this.contract = contract;
        this.temporalRelationTypes = temporalRelationTypes;
        this.mode = mode;
    }

    /**
     * Returns {@code null} when no assertion can ever be written: missing workspace, no ontology
     * relation type with a temporal profile, or a provider without temporal storage.
     */
    static AssertionIngestWriter create(
        String workspaceId,
        AtomicStorageProvider storageProvider,
        Ontology ontology,
        ExtractionMode mode
    ) {
        if (workspaceId == null
            || workspaceId.isBlank()
            || ontology == null
            || storageProvider == null
            || !TemporalStateSupport.supported(storageProvider)) {
            return null;
        }
        String workspace = workspaceId.strip();
        Map<String, OntologyRelationType> relationTypes = new LinkedHashMap<>();
        List<AssertionExtractionContract.RelationContract> relationContracts = new ArrayList<>();
        for (OntologyRelationType relationType : ontology.relationTypes()) {
            OntologyRelationContract declared = relationType.contract();
            if (declared == null || declared.temporalProfile() == null) {
                continue;
            }
            String relationId = relationType.identityId();
            if (relationTypes.putIfAbsent(relationId, relationType) != null) {
                continue;
            }
            relationContracts.add(new AssertionExtractionContract.RelationContract(
                relationId,
                declared.directionality(),
                declared.temporalProfile()
            ));
        }
        if (relationContracts.isEmpty()) {
            return null;
        }
        return new AssertionIngestWriter(
            workspace,
            storageProvider,
            AssertionExtractionContract.of(
                workspace,
                OntologyJsonCodec.contentHash(ontology),
                relationContracts,
                DocumentValidityPolicy.defaults()
            ),
            relationTypes,
            mode == null ? ExtractionMode.PREFER : mode
        );
    }

    void write(
        String documentId,
        GraphAssembler.Graph graph,
        List<GraphAssembler.ChunkExtraction> extractions
    ) {
        if (documentId == null || documentId.isBlank() || extractions == null || extractions.isEmpty()) {
            return;
        }
        Instant now = Instant.now();
        DocumentValiditySnapshot documentValidity = documentValidity(documentId, now);
        Map<String, String> entityTypes = entityTypes(graph);
        RelationAssertionStore assertionStore = storageProvider.relationAssertionStore();
        Set<String> edgeIds = new LinkedHashSet<>();
        int assertionCount = 0;
        int rejected = 0;
        RuntimeException firstFailure = null;
        for (GraphAssembler.ChunkExtraction chunk : extractions) {
            for (ExtractedRelation relation : chunk.extraction().relations()) {
                for (String keyword : splitKeywords(relation.keywords())) {
                    OntologyRelationType relationType =
                        temporalRelationTypes.get(Identity.identityId(keyword));
                    if (relationType == null) {
                        continue;
                    }
                    String subjectId = normalizeEntityId(relation.sourceEntityName());
                    String objectId = normalizeEntityId(relation.targetEntityName());
                    if (subjectId.equals(objectId)) {
                        rejected++;
                        continue;
                    }
                    try {
                        RelationAssertion assertion = validate(
                            relation,
                            relationType,
                            subjectId,
                            objectId,
                            entityTypes,
                            chunk,
                            documentId,
                            documentValidity,
                            now
                        );
                        if (assertion == null) {
                            rejected++;
                            continue;
                        }
                        RelationAssertion stored = assertionStore.append(assertion);
                        if (stored.projectedEdgeId() == null) {
                            rejected++;
                            continue;
                        }
                        edgeIds.add(stored.projectedEdgeId());
                        assertionCount++;
                    } catch (RuntimeException failure) {
                        rejected++;
                        if (firstFailure == null) {
                            firstFailure = failure;
                        }
                    }
                }
            }
        }
        int projectionCount = project(assertionStore, edgeIds, now, documentId);
        log.info(
            "temporal_assertion_event=ingested workspaceId={} documentId={} assertions={}"
                + " projections={} rejected={}",
            workspaceId,
            documentId,
            assertionCount,
            projectionCount,
            rejected
        );
        if (firstFailure != null) {
            log.warn(
                "temporal_assertion_event=ingest_failure workspaceId={} documentId={}",
                workspaceId,
                documentId,
                firstFailure
            );
        }
    }

    private RelationAssertion validate(
        ExtractedRelation relation,
        OntologyRelationType relationType,
        String subjectId,
        String objectId,
        Map<String, String> entityTypes,
        GraphAssembler.ChunkExtraction chunk,
        String documentId,
        DocumentValiditySnapshot documentValidity,
        Instant now
    ) {
        Map<String, Object> attributes = new LinkedHashMap<>(relation.attributes());
        attributes.put("keywords", relation.keywords());
        String quote = relation.description() == null || relation.description().isBlank()
            ? null
            : relation.description();
        ExtractedAssertion extracted = ExtractedAssertion.builder()
            .relationType(relationType.identityId())
            .directionality(relationType.contract().directionality())
            .subject(subjectId, entityTypes.get(subjectId))
            .object(objectId, entityTypes.get(objectId))
            .attributes(attributes)
            .description(relation.description())
            .confidence(1.0d)
            .evidence(new AssertionEvidence(
                chunk.chunkId(),
                documentId,
                quote,
                0,
                0,
                1.0d,
                chunk.filePath().isBlank() ? null : chunk.filePath()
            ))
            .sourceDocumentId(documentId)
            .sourceChunkId(chunk.chunkId())
            .referenceTime(now)
            .textSupported(true)
            .build();
        ExtractionDecision decision = validator.validate(
            extracted,
            contract,
            Optional.ofNullable(documentValidity),
            now,
            mode
        );
        if (!decision.accepted()) {
            log.debug(
                "temporal_assertion_event=rejected workspaceId={} chunkId={} relationType={} reason={}",
                workspaceId,
                chunk.chunkId(),
                relationType.identityId(),
                decision.reason()
            );
            return null;
        }
        return decision.assertionOptional()
            .map(this::bindEdge)
            .orElse(null);
    }

    private RelationAssertion bindEdge(RelationAssertion assertion) {
        String edgeId = FactIdentity.edgeId(
            workspaceId,
            assertion.relationType(),
            assertion.directionality(),
            assertion.subject().entityId(),
            assertion.object().entityId()
        );
        if (assertion.projectedEdgeId() != null) {
            return assertion;
        }
        return assertion.toBuilder().projectedEdgeId(edgeId).build();
    }

    private int project(
        RelationAssertionStore assertionStore,
        Set<String> edgeIds,
        Instant now,
        String documentId
    ) {
        if (edgeIds.isEmpty()) {
            return 0;
        }
        RelationProjectionStore projectionStore = storageProvider.relationProjectionStore();
        RelationProjectionOutbox outbox = storageProvider.relationProjectionOutbox();
        EdgeProjector projector =
            new EdgeProjector(workspaceId, assertionStore, projectionStore, outbox);
        int projected = 0;
        for (String edgeId : edgeIds) {
            try {
                Optional<RelationEdgeProjection> projection = projector.rebuild(edgeId, now);
                if (projection.isPresent() && projectionStore.saveIfNewer(projection.get()).accepted()) {
                    projected++;
                }
            } catch (RuntimeException failure) {
                log.warn(
                    "temporal_assertion_event=projection_failure workspaceId={} documentId={}"
                        + " edgeId={}",
                    workspaceId,
                    documentId,
                    edgeId,
                    failure
                );
            }
        }
        return projected;
    }

    private DocumentValiditySnapshot documentValidity(String documentId, Instant now) {
        Optional<DocumentValidity> validity =
            storageProvider.documentValidityStore().find(workspaceId, documentId);
        return validity.map(value -> DocumentValiditySnapshot.of(value, now)).orElse(null);
    }

    private static Map<String, String> entityTypes(GraphAssembler.Graph graph) {
        if (graph == null || graph.entities().isEmpty()) {
            return Map.of();
        }
        Map<String, String> types = new LinkedHashMap<>();
        for (io.github.lightrag.types.Entity entity : graph.entities()) {
            if (entity.type() != null && !entity.type().isBlank()) {
                types.putIfAbsent(entity.id(), entity.type());
            }
        }
        return types;
    }

    private static List<String> splitKeywords(String keywords) {
        if (keywords == null || keywords.isBlank()) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (String keyword : keywords.split(",")) {
            if (!keyword.isBlank()) {
                result.add(keyword.trim());
            }
        }
        return result;
    }

    private static String normalizeEntityId(String entityName) {
        return Objects.requireNonNull(entityName, "entityName").strip().toLowerCase(Locale.ROOT);
    }
}
