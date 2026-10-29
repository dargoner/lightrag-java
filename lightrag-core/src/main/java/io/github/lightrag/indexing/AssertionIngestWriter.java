package io.github.lightrag.indexing;

import io.github.lightrag.ontology.ExtractionMode;
import io.github.lightrag.ontology.Identity;
import io.github.lightrag.ontology.Ontology;
import io.github.lightrag.ontology.OntologyJsonCodec;
import io.github.lightrag.ontology.OntologyRelationContract;
import io.github.lightrag.ontology.OntologyRelationType;
import io.github.lightrag.storage.AtomicStorageProvider;
import io.github.lightrag.temporal.AssertionEvidence;
import io.github.lightrag.temporal.AssertionStatus;
import io.github.lightrag.temporal.DocumentValidity;
import io.github.lightrag.temporal.DocumentValidityPolicy;
import io.github.lightrag.temporal.DocumentValiditySnapshot;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationAssertionStore;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.RelationProjectionOutbox;
import io.github.lightrag.temporal.RelationProjectionStore;
import io.github.lightrag.temporal.RetractionAudit;
import io.github.lightrag.temporal.SourceReplacement;
import io.github.lightrag.temporal.SourceReplacementStore;
import io.github.lightrag.temporal.SourceTextProof;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalValidationException;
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
 * <p>Assertion-scoped dates must be supported by unambiguous original chunk evidence. Explicit
 * document-scoped contracts continue to inherit document validity. Projection is synchronous.
 */
final class AssertionIngestWriter {

    private static final Logger log = LoggerFactory.getLogger(AssertionIngestWriter.class);

    private final String workspaceId;
    private final AtomicStorageProvider storageProvider;
    private final AssertionExtractionContract contract;
    private final Map<String, OntologyRelationType> temporalRelationTypes;
    private final ExtractionMode mode;
    private final AssertionExtractionValidator validator = new AssertionExtractionValidator();
    private final TemporalAssertionValidator dateValidator = new TemporalAssertionValidator();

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
        write(documentId, graph, extractions, true);
    }

    /**
     * Writes assertions of a single chunk. A chunk-level resume or repair re-materializes one chunk
     * that still exists, so it must never converge a pending source replacement.
     */
    void writeChunk(
        String documentId,
        GraphAssembler.Graph graph,
        List<GraphAssembler.ChunkExtraction> extractions
    ) {
        write(documentId, graph, extractions, false);
    }

    private void write(
        String documentId,
        GraphAssembler.Graph graph,
        List<GraphAssembler.ChunkExtraction> extractions,
        boolean convergeReplacements
    ) {
        if (documentId == null || documentId.isBlank()) {
            return;
        }
        List<GraphAssembler.ChunkExtraction> chunks = extractions == null ? List.of() : extractions;
        Instant now = Instant.now();
        DocumentValiditySnapshot documentValidity = documentValidity(documentId, now);
        Map<String, String> entityTypes = entityTypes(graph);
        RelationAssertionStore assertionStore = storageProvider.relationAssertionStore();
        Set<String> edgeIds = new LinkedHashSet<>();
        // Identity keys this write actually keeps alive (newly appended or idempotently reused).
        // A replaced chunk whose new text still yields the same fact maps to the same key, and that
        // assertion must not be retracted: the fact is still supported by the current materialization.
        Set<String> retainedKeys = new LinkedHashSet<>();
        int assertionCount = 0;
        int rejected = 0;
        Set<ExtractedRelation> unsupportedDates = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        RuntimeException firstFailure = null;
        TemporalValidationException sourceTextInconsistency = null;
        int proofRepairs = 0;
        for (GraphAssembler.ChunkExtraction chunk : chunks) {
            var evidenceByRelation = dateValidator.locate(chunk.sourceText(), chunk.extraction().relations());
            String chunkSourceHash = SourceTextProof.sha256(chunk.sourceText());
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
                            now,
                            evidenceByRelation.get(relation),
                            unsupportedDates,
                            chunkSourceHash
                        );
                        if (assertion == null) {
                            rejected++;
                            continue;
                        }
                        RelationAssertion stored = assertionStore.append(assertion);
                        retainedKeys.add(stored.idempotencyKey());
                        if (stored.projectedEdgeId() == null) {
                            rejected++;
                            continue;
                        }
                        String declaredHash = relation.sourceTextSha256();
                        String storedHash = stored.attributes() == null
                            ? null
                            : (String) stored.attributes().get(SourceTextProof.RESERVED_ATTRIBUTE);
                        if (declaredHash != null && (storedHash == null || storedHash.isBlank())) {
                            // The stored assertion predates content proofs (or lost the key). Never
                            // overwrite history and never present the current text as its proof.
                            proofRepairs++;
                            log.warn(
                                "temporal_assertion_event=source_proof_repair_required workspaceId={}"
                                    + " documentId={} assertionId={}",
                                workspaceId,
                                documentId,
                                stored.assertionId()
                            );
                            rejected++;
                            continue;
                        }
                        if (declaredHash != null && !declaredHash.equals(storedHash)) {
                            // Same idempotency input now maps to different source text: H1 -> H2.
                            // Keep the stored fact, but do not claim this write proved it.
                            sourceTextInconsistency = new TemporalValidationException(
                                TemporalDiagnostics.TEMPORAL_SOURCE_TEXT_INCONSISTENT,
                                "stored assertion source text proof differs from the current chunk"
                            );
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
        List<SourceReplacement> pendingReplacements = convergeReplacements
            ? pendingReplacements(documentId)
            : List.of();
        Set<String> retractionEdges = retractReplacedSources(
            pendingReplacements, assertionStore, retainedKeys, now
        );
        edgeIds.addAll(retractionEdges);
        ProjectionOutcome outcome = project(assertionStore, edgeIds, retractionEdges, now, documentId);
        log.info(
            "temporal_assertion_event=ingested workspaceId={} documentId={} assertions={}"
                + " projections={} rejected={} fact_date_unsupported={} source_proof_repairs={}"
                + " replacements={} retraction_edges={}",
            workspaceId,
            documentId,
            assertionCount,
            outcome.projected(),
            rejected,
            unsupportedDates.size(),
            proofRepairs,
            pendingReplacements.size(),
            retractionEdges.size()
        );
        if (firstFailure != null) {
            log.warn(
                "temporal_assertion_event=ingest_failure workspaceId={} documentId={}",
                workspaceId,
                documentId,
                firstFailure
            );
        }
        if (!pendingReplacements.isEmpty()) {
            // The retraction is only complete once every affected edge reflects it. Keeping the
            // operation REGISTERED makes the next attempt redo the same idempotent work, while
            // marking it applied after a failed projection would leave the old source active in
            // the read model forever.
            requireRetractionProjections(retractionEdges, outcome);
            markReplacementsApplied(pendingReplacements, now);
        }
        if (sourceTextInconsistency != null) {
            throw sourceTextInconsistency;
        }
    }

    private List<SourceReplacement> pendingReplacements(String documentId) {
        SourceReplacementStore store = replacementStore();
        if (store == null) {
            return List.of();
        }
        return store.findPending(workspaceId, documentId);
    }

    /**
     * Returns the edge ids whose projection must be rebuilt because an assertion was retracted.
     *
     * <p>Only {@code ACTIVE} assertions are retracted, and only when this write did not keep their
     * identity alive. Every assertion ever sourced from the replaced chunks contributes its edge,
     * including already terminated ones: a retried operation has no active candidates left but the
     * projection may still hold the stale payload.</p>
     */
    private Set<String> retractReplacedSources(
        List<SourceReplacement> pending,
        RelationAssertionStore assertionStore,
        Set<String> retainedKeys,
        Instant now
    ) {
        if (pending.isEmpty()) {
            return Set.of();
        }
        Set<String> affectedEdges = new LinkedHashSet<>();
        for (SourceReplacement replacement : pending) {
            if (replacement.replacedChunkIds().isEmpty()) {
                continue;
            }
            for (RelationAssertion assertion : assertionStore.findBySourceChunks(
                workspaceId, replacement.replacedChunkIds()
            )) {
                String edgeId = projectedEdgeId(assertion);
                if (edgeId == null) {
                    continue;
                }
                affectedEdges.add(edgeId);
                if (assertion.status() != AssertionStatus.ACTIVE
                    || retainedKeys.contains(assertion.idempotencyKey())) {
                    continue;
                }
                assertionStore.markRetracted(
                    workspaceId,
                    assertion.assertionId(),
                    now,
                    RetractionAudit.sourceReplaced(replacement)
                );
            }
        }
        return affectedEdges;
    }

    private void requireRetractionProjections(Set<String> retractionEdges, ProjectionOutcome outcome) {
        List<String> failed = retractionEdges.stream()
            .filter(outcome.failures()::containsKey)
            .toList();
        if (failed.isEmpty()) {
            return;
        }
        TemporalValidationException failure = new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_PROJECTION_FAILED,
            "retracted source is not reflected in the projection of " + failed
        );
        for (String edgeId : failed) {
            failure.addSuppressed(outcome.failures().get(edgeId));
        }
        throw failure;
    }

    private void markReplacementsApplied(List<SourceReplacement> pending, Instant now) {
        SourceReplacementStore store = replacementStore();
        if (store == null) {
            return;
        }
        for (SourceReplacement replacement : pending) {
            if (!store.markApplied(workspaceId, replacement.operationId(), now)) {
                log.info(
                    "temporal_assertion_event=replacement_not_applied workspaceId={} operationId={}"
                        + " documentId={}",
                    workspaceId,
                    replacement.operationId(),
                    replacement.documentId()
                );
            }
        }
    }

    /**
     * Returns {@code null} when the provider has no replacement ledger; the writer then behaves as
     * before instead of failing every ingest.
     */
    private SourceReplacementStore replacementStore() {
        try {
            return storageProvider.sourceReplacementStore();
        } catch (TemporalValidationException exception) {
            if (TemporalDiagnostics.TEMPORAL_UNSUPPORTED.equals(exception.code())) {
                return null;
            }
            throw exception;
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
        Instant now,
        TemporalAssertionValidator.LocatedEvidence evidence,
        Set<ExtractedRelation> unsupportedDates,
        String chunkSourceHash
    ) {
        String declaredHash = relation.sourceTextSha256();
        if (declaredHash != null && !declaredHash.equals(chunkSourceHash)) {
            log.warn(
                "temporal_assertion_event=source_proof_mismatch workspaceId={} chunkId={} relationType={}",
                workspaceId,
                chunk.chunkId(),
                relationType.identityId()
            );
            return null;
        }
        Map<String, Object> attributes = new LinkedHashMap<>(relation.attributes());
        // Only this SDK entry point may set the proof key; model or ontology attributes must not.
        attributes.remove(SourceTextProof.RESERVED_ATTRIBUTE);
        if (declaredHash != null) {
            attributes.put(SourceTextProof.RESERVED_ATTRIBUTE, declaredHash);
        }
        attributes.put("keywords", relation.keywords());
        String quote = evidence == null ? null : evidence.quote();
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
                evidence == null ? 0 : evidence.span().start(),
                evidence == null ? 0 : evidence.span().end(),
                1.0d,
                chunk.filePath().isBlank() ? null : chunk.filePath()
            ))
            .sourceDocumentId(documentId)
            .sourceChunkId(chunk.chunkId())
            .referenceTime(now)
            .textSupported(true)
            .build();
        var dates = dateValidator.validate(relation, evidence, extracted, contract, documentValidity, now);
        ExtractionDecision decision = validator.validate(
            extracted,
            contract,
            Optional.ofNullable(documentValidity),
            now,
            contract.profile(extracted.relationType()).validity() == io.github.lightrag.temporal.ValidityRequirement.REQUIRED
                && contract.profile(extracted.relationType()).validitySource() == io.github.lightrag.temporal.ValiditySource.ASSERTION_ONLY
                ? ExtractionMode.STRICT : mode,
            dates.time()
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
        if (dates.unsupported()) {
            unsupportedDates.add(relation);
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

    private ProjectionOutcome project(
        RelationAssertionStore assertionStore,
        Set<String> edgeIds,
        Set<String> tombstoneEdges,
        Instant now,
        String documentId
    ) {
        if (edgeIds.isEmpty()) {
            return new ProjectionOutcome(0, Map.of());
        }
        RelationProjectionStore projectionStore = storageProvider.relationProjectionStore();
        RelationProjectionOutbox outbox = storageProvider.relationProjectionOutbox();
        EdgeProjector projector =
            new EdgeProjector(workspaceId, assertionStore, projectionStore, outbox);
        int projected = 0;
        Map<String, RuntimeException> failures = new LinkedHashMap<>();
        for (String edgeId : edgeIds) {
            try {
                Optional<RelationEdgeProjection> projection = projector.rebuild(edgeId, now);
                if (projection.isPresent()) {
                    if (projectionStore.saveIfNewer(projection.get()).accepted()) {
                        projected++;
                    }
                    continue;
                }
                if (tombstoneEdges.contains(edgeId)) {
                    // No active assertion is left on this edge. Rewriting the read model means
                    // fencing the stored key, not deleting by edge alone: the watermark must stay
                    // the stored one and the version must advance past it.
                    RelationProjectionStore.StoredKey stored =
                        projectionStore.storedKey(workspaceId, edgeId).orElse(null);
                    if (stored != null) {
                        projectionStore.delete(
                            workspaceId,
                            edgeId,
                            stored.sourceWatermark(),
                            stored.projectionVersion() + 1,
                            now
                        );
                    }
                }
            } catch (RuntimeException failure) {
                failures.put(edgeId, failure);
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
        return new ProjectionOutcome(projected, Map.copyOf(failures));
    }

    private record ProjectionOutcome(int projected, Map<String, RuntimeException> failures) {
    }

    private String projectedEdgeId(RelationAssertion assertion) {
        if (assertion.projectedEdgeId() != null && !assertion.projectedEdgeId().isBlank()) {
            return assertion.projectedEdgeId();
        }
        if (assertion.subject() == null || assertion.object() == null) {
            return null;
        }
        return FactIdentity.edgeId(
            workspaceId,
            assertion.relationType(),
            assertion.directionality(),
            assertion.subject().entityId(),
            assertion.object().entityId()
        );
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
