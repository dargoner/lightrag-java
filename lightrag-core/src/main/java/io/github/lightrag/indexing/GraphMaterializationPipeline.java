package io.github.lightrag.indexing;

import io.github.lightrag.api.CancellationCheckpoint;
import io.github.lightrag.api.ChunkExtractStatus;
import io.github.lightrag.api.ChunkGraphMaterializationResult;
import io.github.lightrag.api.ChunkGraphStatus;
import io.github.lightrag.api.ChunkMergeStatus;
import io.github.lightrag.api.DocumentChunkGraphStatus;
import io.github.lightrag.api.DocumentGraphInspection;
import io.github.lightrag.api.DocumentGraphMaterializationResult;
import io.github.lightrag.api.DocumentStatus;
import io.github.lightrag.api.FailureStage;
import io.github.lightrag.api.GraphChunkAction;
import io.github.lightrag.api.GraphExtractionExample;
import io.github.lightrag.api.KgExtractionValidator;
import io.github.lightrag.api.GraphMaterializationMode;
import io.github.lightrag.api.GraphMaterializationStatus;
import io.github.lightrag.api.SnapshotSource;
import io.github.lightrag.api.SnapshotStatus;
import io.github.lightrag.indexing.refinement.DefaultAttributionResolver;
import io.github.lightrag.indexing.refinement.DefaultExtractionGapDetector;
import io.github.lightrag.indexing.refinement.DefaultExtractionMergePolicy;
import io.github.lightrag.indexing.refinement.DefaultRefinementWindowResolver;
import io.github.lightrag.indexing.refinement.ExtractionRefinementOptions;
import io.github.lightrag.indexing.refinement.ExtractionRefinementPipeline;
import io.github.lightrag.indexing.refinement.PrimaryChunkExtraction;
import io.github.lightrag.model.ChatModel;
import io.github.lightrag.model.EmbeddingModel;
import io.github.lightrag.ontology.Ontology;
import io.github.lightrag.ontology.OntologyAttributeProjector;
import io.github.lightrag.ontology.OntologyAttributeSchema;
import io.github.lightrag.ontology.OntologyExtractionOverlay;
import io.github.lightrag.storage.AtomicStorageProvider;
import io.github.lightrag.storage.DocumentGraphJournalStore;
import io.github.lightrag.storage.DocumentGraphSnapshotStore;
import io.github.lightrag.storage.DocumentStatusStore;
import io.github.lightrag.storage.GraphStore;
import io.github.lightrag.storage.AtomicStorageProvider.AtomicStorageView;
import io.github.lightrag.storage.HybridVectorStore;
import io.github.lightrag.storage.NoopVectorStore;
import io.github.lightrag.storage.VectorStore;
import io.github.lightrag.task.TaskMetadataReporter;
import io.github.lightrag.types.Chunk;
import io.github.lightrag.types.Entity;
import io.github.lightrag.types.ExtractionResult;
import io.github.lightrag.types.Relation;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Materializes a document's knowledge graph from its chunk snapshots, and inspects or repairs the durable
 * snapshot/journal state.
 *
 * <p>Cancellation boundary semantics (pinned by {@code GraphMaterializationPipelineCancellationTest}):</p>
 * <ol>
 *   <li>Checkpoints are polled only <b>outside atomic commits</b>, and every {@code writeAtomically} call is preceded
 *       by one. "The checkpoint threw" therefore means "this call wrote nothing" as long as no commit was entered.</li>
 *   <li>Once {@code writeAtomically} is entered, that commit is not interruptible: the checkpoint is never polled
 *       inside the transaction callback, because a cancellation exception crossing the transaction/compensation
 *       boundary is exactly what scoped pre-images exist to avoid. A cancellation arriving during the commit leaves it
 *       to complete whole or to roll back under the existing compensation semantics - never half-applied.</li>
 *   <li>No checkpoint is polled after a commit, so a cancelled operation may still report a committed result. The
 *       final task state is owned by task bookkeeping, and "document status = PROCESSED while the task is marked
 *       cancelled" is declared semantics rather than a defect.</li>
 *   <li>Cancellation latency: the sequential extraction path polls between model calls, the concurrent path polls
 *       every 200 ms, and a commit takes as long as the commit itself (provider and lock waits included).</li>
 * </ol>
 *
 * <p>A rebuild performs two commits (snapshot recovery, then graph materialization), so "snapshot committed, graph not
 * yet" is an accepted inter-commit residue when cancellation lands between them; each commit individually is atomic.</p>
 *
 * <p>Extraction cancels by interrupting its worker threads, so a {@link ChatModel} used for extraction <b>must respond
 * to thread interruption</b> (HTTP clients normally do, by throwing {@code InterruptedException} or an I/O error). A
 * model that ignores interruption keeps its worker running until the model call returns naturally; that is a declared
 * limitation whose cost is retained resources, not wrong data, because the pre-commit checkpoints already guarantee
 * that nothing is written. Shutdown only bounds how long the pipeline waits (5 s plus a warning); it does not force a
 * non-cooperative thread to terminate.</p>
 */
public final class GraphMaterializationPipeline {
    private static final Logger log = LoggerFactory.getLogger(GraphMaterializationPipeline.class);

    private static final long COMPLETION_POLL_MILLIS = 200;
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 5;

    private final AtomicStorageProvider storageProvider;
    private final KnowledgeExtractor knowledgeExtractor;
    private final ExtractionRefinementPipeline extractionRefinementPipeline;
    private final EmbeddingBatcher embeddingBatcher;
    private final GraphAssembler graphAssembler;
    private final DescriptionSummarizer descriptionSummarizer;
    private final ExtractionRefinementOptions extractionRefinementOptions;
    private final Path snapshotPath;
    private final TaskMetadataReporter metadataReporter;
    private final IndexingProgressListener progressListener;
    private final int chunkExtractParallelism;
    private final CancellationCheckpoint cancellationCheckpoint;
    private final int maxSourceIdsPerEntity;
    private final int maxSourceIdsPerRelation;
    private final SourceIdLimits.Method sourceIdsLimitMethod;
    private final boolean sourceIdsCapsEnabled;
    private final int maxFilePaths;
    private final int entityExtractMaxRecords;
    private final int entityExtractMaxEntities;
    private final KgExtractionValidator kgExtractionValidator;
    private final boolean sectionContextEnabled;
    private final OntologyExtractionOverlay ontologyExtractionOverlay;
    private final Ontology attributeProjectionOntology;
    private final AssertionIngestWriter assertionIngestWriter;

    public GraphMaterializationPipeline(
        ChatModel extractionModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        ExtractionRefinementOptions extractionRefinementOptions,
        Path snapshotPath,
        TaskMetadataReporter metadataReporter,
        IndexingProgressListener progressListener
    ) {
        this(
            extractionModel,
            embeddingModel,
            storageProvider,
            extractionRefinementOptions,
            snapshotPath,
            metadataReporter,
            progressListener,
            KnowledgeExtractor.DEFAULT_ENTITY_EXTRACT_MAX_GLEANING,
            KnowledgeExtractor.DEFAULT_MAX_EXTRACT_INPUT_TOKENS,
            KnowledgeExtractor.DEFAULT_LANGUAGE,
            KnowledgeExtractor.DEFAULT_ENTITY_TYPES,
            List.of(),
            List.of()
        );
    }

    public GraphMaterializationPipeline(
        ChatModel extractionModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        ExtractionRefinementOptions extractionRefinementOptions,
        Path snapshotPath,
        TaskMetadataReporter metadataReporter,
        IndexingProgressListener progressListener,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        List<String> relationTypes,
        List<GraphExtractionExample> graphExtractionExamples
    ) {
        this(
            extractionModel,
            embeddingModel,
            storageProvider,
            extractionRefinementOptions,
            snapshotPath,
            metadataReporter,
            progressListener,
            1,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            relationTypes,
            graphExtractionExamples,
            CancellationCheckpoint.NONE
        );
    }

    /**
     * Creates the pipeline.
     *
     * @param chunkExtractParallelism number of chunks extracted concurrently; values below 1 are normalized to 1, and
     *     the effective parallelism never exceeds the chunk count. A value of 1 extracts sequentially.
     * @param cancellationCheckpoint polled between extraction steps and before every atomic commit; {@code null}
     *     behaves as {@link CancellationCheckpoint#NONE}. The extraction {@link ChatModel} must respond to thread
     *     interruption (see the class Javadoc for the cancellation contract).
     */
    public GraphMaterializationPipeline(
        ChatModel extractionModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        ExtractionRefinementOptions extractionRefinementOptions,
        Path snapshotPath,
        TaskMetadataReporter metadataReporter,
        IndexingProgressListener progressListener,
        int chunkExtractParallelism,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        List<String> relationTypes,
        List<GraphExtractionExample> graphExtractionExamples,
        CancellationCheckpoint cancellationCheckpoint
    ) {
        this(
            extractionModel,
            embeddingModel,
            storageProvider,
            extractionRefinementOptions,
            snapshotPath,
            metadataReporter,
            progressListener,
            chunkExtractParallelism,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            relationTypes,
            graphExtractionExamples,
            cancellationCheckpoint,
            null
        );
    }

    public GraphMaterializationPipeline(
        ChatModel extractionModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        ExtractionRefinementOptions extractionRefinementOptions,
        Path snapshotPath,
        TaskMetadataReporter metadataReporter,
        IndexingProgressListener progressListener,
        int chunkExtractParallelism,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        List<String> relationTypes,
        List<GraphExtractionExample> graphExtractionExamples,
        CancellationCheckpoint cancellationCheckpoint,
        DescriptionSummarizer descriptionSummarizer
    ) {
        this(
            extractionModel,
            embeddingModel,
            storageProvider,
            extractionRefinementOptions,
            snapshotPath,
            metadataReporter,
            progressListener,
            chunkExtractParallelism,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            relationTypes,
            graphExtractionExamples,
            cancellationCheckpoint,
            descriptionSummarizer,
            SourceIdLimits.DEFAULT_MAX_SOURCE_IDS,
            SourceIdLimits.DEFAULT_MAX_SOURCE_IDS,
            SourceIdLimits.Method.KEEP
        );
    }

    public GraphMaterializationPipeline(
        ChatModel extractionModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        ExtractionRefinementOptions extractionRefinementOptions,
        Path snapshotPath,
        TaskMetadataReporter metadataReporter,
        IndexingProgressListener progressListener,
        int chunkExtractParallelism,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        List<String> relationTypes,
        List<GraphExtractionExample> graphExtractionExamples,
        CancellationCheckpoint cancellationCheckpoint,
        DescriptionSummarizer descriptionSummarizer,
        int maxSourceIdsPerEntity,
        int maxSourceIdsPerRelation,
        SourceIdLimits.Method sourceIdsLimitMethod
    ) {
        this(
            extractionModel,
            embeddingModel,
            storageProvider,
            extractionRefinementOptions,
            snapshotPath,
            metadataReporter,
            progressListener,
            chunkExtractParallelism,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            relationTypes,
            graphExtractionExamples,
            cancellationCheckpoint,
            descriptionSummarizer,
            maxSourceIdsPerEntity,
            maxSourceIdsPerRelation,
            sourceIdsLimitMethod,
            FilePathLimits.DEFAULT_MAX_FILE_PATHS
        );
    }

    public GraphMaterializationPipeline(
        ChatModel extractionModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        ExtractionRefinementOptions extractionRefinementOptions,
        Path snapshotPath,
        TaskMetadataReporter metadataReporter,
        IndexingProgressListener progressListener,
        int chunkExtractParallelism,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        List<String> relationTypes,
        List<GraphExtractionExample> graphExtractionExamples,
        CancellationCheckpoint cancellationCheckpoint,
        DescriptionSummarizer descriptionSummarizer,
        int maxSourceIdsPerEntity,
        int maxSourceIdsPerRelation,
        SourceIdLimits.Method sourceIdsLimitMethod,
        int maxFilePaths
    ) {
        this(
            extractionModel,
            embeddingModel,
            storageProvider,
            extractionRefinementOptions,
            snapshotPath,
            metadataReporter,
            progressListener,
            chunkExtractParallelism,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            relationTypes,
            graphExtractionExamples,
            cancellationCheckpoint,
            descriptionSummarizer,
            maxSourceIdsPerEntity,
            maxSourceIdsPerRelation,
            sourceIdsLimitMethod,
            maxFilePaths,
            KnowledgeExtractor.DEFAULT_MAX_EXTRACTION_RECORDS,
            KnowledgeExtractor.DEFAULT_MAX_EXTRACTION_ENTITIES,
            null,
            true
        );
    }

    public GraphMaterializationPipeline(
        ChatModel extractionModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        ExtractionRefinementOptions extractionRefinementOptions,
        Path snapshotPath,
        TaskMetadataReporter metadataReporter,
        IndexingProgressListener progressListener,
        int chunkExtractParallelism,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        List<String> relationTypes,
        List<GraphExtractionExample> graphExtractionExamples,
        CancellationCheckpoint cancellationCheckpoint,
        DescriptionSummarizer descriptionSummarizer,
        int maxSourceIdsPerEntity,
        int maxSourceIdsPerRelation,
        SourceIdLimits.Method sourceIdsLimitMethod,
        int maxFilePaths,
        int entityExtractMaxRecords,
        int entityExtractMaxEntities,
        KgExtractionValidator kgExtractionValidator,
        boolean sectionContextEnabled
    ) {
        this(
            extractionModel,
            embeddingModel,
            storageProvider,
            extractionRefinementOptions,
            snapshotPath,
            metadataReporter,
            progressListener,
            chunkExtractParallelism,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            relationTypes,
            graphExtractionExamples,
            cancellationCheckpoint,
            descriptionSummarizer,
            maxSourceIdsPerEntity,
            maxSourceIdsPerRelation,
            sourceIdsLimitMethod,
            maxFilePaths,
            entityExtractMaxRecords,
            entityExtractMaxEntities,
            kgExtractionValidator,
            sectionContextEnabled,
            OntologyExtractionOverlay.empty()
        );
    }

    public GraphMaterializationPipeline(
        ChatModel extractionModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        ExtractionRefinementOptions extractionRefinementOptions,
        Path snapshotPath,
        TaskMetadataReporter metadataReporter,
        IndexingProgressListener progressListener,
        int chunkExtractParallelism,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        List<String> relationTypes,
        List<GraphExtractionExample> graphExtractionExamples,
        CancellationCheckpoint cancellationCheckpoint,
        DescriptionSummarizer descriptionSummarizer,
        int maxSourceIdsPerEntity,
        int maxSourceIdsPerRelation,
        SourceIdLimits.Method sourceIdsLimitMethod,
        int maxFilePaths,
        int entityExtractMaxRecords,
        int entityExtractMaxEntities,
        KgExtractionValidator kgExtractionValidator,
        boolean sectionContextEnabled,
        OntologyExtractionOverlay ontologyExtractionOverlay
    ) {
        this(
            extractionModel,
            embeddingModel,
            storageProvider,
            extractionRefinementOptions,
            snapshotPath,
            metadataReporter,
            progressListener,
            chunkExtractParallelism,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            relationTypes,
            graphExtractionExamples,
            cancellationCheckpoint,
            descriptionSummarizer,
            maxSourceIdsPerEntity,
            maxSourceIdsPerRelation,
            sourceIdsLimitMethod,
            maxFilePaths,
            entityExtractMaxRecords,
            entityExtractMaxEntities,
            kgExtractionValidator,
            sectionContextEnabled,
            ontologyExtractionOverlay,
            null
        );
    }

    /**
     * Creates the pipeline, optionally projecting materialized attributes onto the
     * declarations of an ontology at the final entity/relation save boundary.
     *
     * @param attributeProjectionOntology the ontology used for extraction; {@code null}
     *                                    materializes no attributes. It is derived into
     *                                    a typed schema once and handed to the extractor.
     */
    public GraphMaterializationPipeline(
        ChatModel extractionModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        ExtractionRefinementOptions extractionRefinementOptions,
        Path snapshotPath,
        TaskMetadataReporter metadataReporter,
        IndexingProgressListener progressListener,
        int chunkExtractParallelism,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        List<String> relationTypes,
        List<GraphExtractionExample> graphExtractionExamples,
        CancellationCheckpoint cancellationCheckpoint,
        DescriptionSummarizer descriptionSummarizer,
        int maxSourceIdsPerEntity,
        int maxSourceIdsPerRelation,
        SourceIdLimits.Method sourceIdsLimitMethod,
        int maxFilePaths,
        int entityExtractMaxRecords,
        int entityExtractMaxEntities,
        KgExtractionValidator kgExtractionValidator,
        boolean sectionContextEnabled,
        OntologyExtractionOverlay ontologyExtractionOverlay,
        Ontology attributeProjectionOntology
    ) {
        this(
            extractionModel,
            embeddingModel,
            storageProvider,
            extractionRefinementOptions,
            snapshotPath,
            metadataReporter,
            progressListener,
            chunkExtractParallelism,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            relationTypes,
            graphExtractionExamples,
            cancellationCheckpoint,
            descriptionSummarizer,
            maxSourceIdsPerEntity,
            maxSourceIdsPerRelation,
            sourceIdsLimitMethod,
            maxFilePaths,
            entityExtractMaxRecords,
            entityExtractMaxEntities,
            kgExtractionValidator,
            sectionContextEnabled,
            ontologyExtractionOverlay,
            attributeProjectionOntology,
            null
        );
    }

    /**
     * Creates the pipeline bound to the workspace behind {@code storageProvider}. Rebuilds persist
     * temporal assertions and their predicate-edge projections only when the workspace is known.
     */
    public GraphMaterializationPipeline(
        ChatModel extractionModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        ExtractionRefinementOptions extractionRefinementOptions,
        Path snapshotPath,
        TaskMetadataReporter metadataReporter,
        IndexingProgressListener progressListener,
        int chunkExtractParallelism,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        List<String> relationTypes,
        List<GraphExtractionExample> graphExtractionExamples,
        CancellationCheckpoint cancellationCheckpoint,
        DescriptionSummarizer descriptionSummarizer,
        int maxSourceIdsPerEntity,
        int maxSourceIdsPerRelation,
        SourceIdLimits.Method sourceIdsLimitMethod,
        int maxFilePaths,
        int entityExtractMaxRecords,
        int entityExtractMaxEntities,
        KgExtractionValidator kgExtractionValidator,
        boolean sectionContextEnabled,
        OntologyExtractionOverlay ontologyExtractionOverlay,
        Ontology attributeProjectionOntology,
        String workspaceId
    ) {
        this.attributeProjectionOntology = attributeProjectionOntology;
        this.kgExtractionValidator = kgExtractionValidator;
        this.sectionContextEnabled = sectionContextEnabled;
        this.ontologyExtractionOverlay = ontologyExtractionOverlay == null
            ? OntologyExtractionOverlay.empty()
            : ontologyExtractionOverlay;
        this.entityExtractMaxRecords = entityExtractMaxRecords >= 1
            ? entityExtractMaxRecords
            : KnowledgeExtractor.DEFAULT_MAX_EXTRACTION_RECORDS;
        this.entityExtractMaxEntities = entityExtractMaxEntities >= 1
            ? entityExtractMaxEntities
            : KnowledgeExtractor.DEFAULT_MAX_EXTRACTION_ENTITIES;
        this.maxFilePaths = maxFilePaths > 0 ? maxFilePaths : FilePathLimits.DEFAULT_MAX_FILE_PATHS;
        this.maxSourceIdsPerEntity = maxSourceIdsPerEntity > 0
            ? maxSourceIdsPerEntity
            : SourceIdLimits.DEFAULT_MAX_SOURCE_IDS;
        this.maxSourceIdsPerRelation = maxSourceIdsPerRelation > 0
            ? maxSourceIdsPerRelation
            : SourceIdLimits.DEFAULT_MAX_SOURCE_IDS;
        this.sourceIdsLimitMethod = sourceIdsLimitMethod == null ? SourceIdLimits.Method.KEEP : sourceIdsLimitMethod;
        this.chunkExtractParallelism = Math.max(1, chunkExtractParallelism);
        this.cancellationCheckpoint = cancellationCheckpoint == null ? CancellationCheckpoint.NONE : cancellationCheckpoint;
        this.storageProvider = Objects.requireNonNull(storageProvider, "storageProvider");
        this.extractionRefinementOptions = extractionRefinementOptions == null
            ? ExtractionRefinementOptions.disabled()
            : extractionRefinementOptions;
        this.snapshotPath = snapshotPath;
        this.descriptionSummarizer = descriptionSummarizer != null
            ? descriptionSummarizer
            : DescriptionSummarizer.forModel(Objects.requireNonNull(extractionModel, "extractionModel"), entityExtractionLanguage);
        this.metadataReporter = metadataReporter == null ? TaskMetadataReporter.noop() : metadataReporter;
        this.progressListener = progressListener == null ? IndexingProgressListener.noop() : progressListener;
        var attributeSchema = this.attributeProjectionOntology == null
            ? OntologyAttributeSchema.empty()
            : OntologyAttributeSchema.from(this.attributeProjectionOntology);
        this.knowledgeExtractor = new KnowledgeExtractor(
            Objects.requireNonNull(extractionModel, "extractionModel"),
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            relationTypes,
            graphExtractionExamples,
            this.extractionRefinementOptions.allowDeterministicAttributionFallback(),
            this.entityExtractMaxRecords,
            this.entityExtractMaxEntities,
            this.kgExtractionValidator,
            this.sectionContextEnabled,
            this.ontologyExtractionOverlay,
            attributeSchema
        );
        this.embeddingBatcher = new EmbeddingBatcher(Objects.requireNonNull(embeddingModel, "embeddingModel"), Integer.MAX_VALUE);
        this.graphAssembler = new GraphAssembler();
        this.extractionRefinementPipeline = new ExtractionRefinementPipeline(
            this.extractionRefinementOptions,
            new DefaultExtractionGapDetector(),
            new DefaultRefinementWindowResolver(),
            (window, ignored) -> {
                this.cancellationCheckpoint.check();
                return this.knowledgeExtractor.extractWindow(window);
            },
            new DefaultAttributionResolver(this.extractionRefinementOptions.allowDeterministicAttributionFallback()),
            new DefaultExtractionMergePolicy()
        );
        this.sourceIdsCapsEnabled = GraphSnapshotCapabilities.resolveCapsEnabled(
            this.storageProvider,
            this.maxSourceIdsPerEntity,
            this.maxSourceIdsPerRelation
        );
        this.assertionIngestWriter = AssertionIngestWriter.create(
            workspaceId,
            this.storageProvider,
            this.attributeProjectionOntology,
            this.ontologyExtractionOverlay.mode()
        );
    }

    public DocumentGraphInspection inspect(String documentId) {
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.SNAPSHOT_LOADING, "loading graph materialization state");
        var state = loadState(documentId);
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.SNAPSHOT_LOADING, "loaded graph materialization state");
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.GRAPH_INSPECTION, "inspecting graph materialization state");
        var inspection = toInspection(state);
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.GRAPH_INSPECTION, inspection.summary());
        return inspection;
    }

    public DocumentGraphMaterializationResult materialize(String documentId, GraphMaterializationMode mode) {
        cancellationCheckpoint.check();
        var normalizedDocumentId = requireNonBlank(documentId, "documentId");
        var requestedMode = Objects.requireNonNull(mode, "mode");
        var inspection = inspect(normalizedDocumentId);
        var executedMode = resolveMode(inspection, requestedMode);
        var state = loadState(normalizedDocumentId);
        var snapshotRecovered = false;
        var effectiveState = state;

        if (executedMode == GraphMaterializationMode.REBUILD) {
            progressListener.onStageStarted(io.github.lightrag.api.TaskStage.SNAPSHOT_RECOVERY, "rebuilding graph snapshot from stored chunks");
            effectiveState = rebuildSnapshot(normalizedDocumentId, state);
            snapshotRecovered = true;
            progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.SNAPSHOT_RECOVERY, "rebuilt graph snapshot from stored chunks");
        } else {
            progressListener.onStageSkipped(io.github.lightrag.api.TaskStage.SNAPSHOT_RECOVERY, "snapshot recovery not required");
        }

        materializeDocumentState(effectiveState, executedMode);
        var after = toInspection(loadState(normalizedDocumentId));
        metadataReporter.updateMetadata(Map.of(
            "documentId", normalizedDocumentId,
            "requestedMode", requestedMode.name(),
            "executedMode", executedMode.name(),
            "finalStatus", after.graphStatus().name()
        ));
        return new DocumentGraphMaterializationResult(
            normalizedDocumentId,
            requestedMode,
            executedMode,
            after.graphStatus(),
            effectiveState.snapshotVersion(),
            after.expectedEntityCount(),
            after.expectedRelationCount(),
            after.expectedEntityCount() - after.missingEntityKeys().size(),
            after.expectedRelationCount() - after.missingRelationKeys().size(),
            !snapshotRecovered,
            snapshotRecovered,
            after.summary(),
            null
        );
    }

    public DocumentChunkGraphStatus getChunkStatus(String documentId, String chunkId) {
        var state = loadState(documentId);
        return toChunkStatus(state, requireNonBlank(chunkId, "chunkId"));
    }

    public List<DocumentChunkGraphStatus> listChunkStatuses(String documentId) {
        var state = loadState(documentId);
        return state.chunkSnapshots().stream()
            .sorted(java.util.Comparator.comparingInt(DocumentGraphSnapshotStore.ChunkGraphSnapshot::chunkOrder))
            .map(snapshot -> toChunkStatus(state, snapshot.chunkId()))
            .toList();
    }

    public ChunkGraphMaterializationResult resumeChunk(String documentId, String chunkId) {
        return materializeChunk(requireNonBlank(documentId, "documentId"), requireNonBlank(chunkId, "chunkId"), GraphChunkAction.RESUME);
    }

    public ChunkGraphMaterializationResult repairChunk(String documentId, String chunkId) {
        return materializeChunk(requireNonBlank(documentId, "documentId"), requireNonBlank(chunkId, "chunkId"), GraphChunkAction.REPAIR);
    }

    private ChunkGraphMaterializationResult materializeChunk(String documentId, String chunkId, GraphChunkAction action) {
        cancellationCheckpoint.check();
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.SNAPSHOT_LOADING, "loading chunk graph state");
        var state = loadState(documentId);
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.SNAPSHOT_LOADING, "loaded chunk graph state");
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.GRAPH_INSPECTION, "inspecting chunk graph state");
        var before = toChunkStatus(state, chunkId);
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.GRAPH_INSPECTION, "inspected chunk graph state");
        if (before.graphStatus() == ChunkGraphStatus.MATERIALIZED) {
            metadataReporter.updateMetadata(Map.of(
                "documentId", documentId,
                "chunkId", chunkId,
                "requestedAction", action.name(),
                "finalStatus", ChunkGraphStatus.MATERIALIZED.name()
            ));
            return new ChunkGraphMaterializationResult(
                documentId,
                chunkId,
                action,
                ChunkGraphStatus.MATERIALIZED,
                before.expectedEntityCount(),
                before.expectedRelationCount(),
                before.expectedEntityCount(),
                before.expectedRelationCount(),
                "chunk graph already materialized",
                null
            );
        }

        var chunkSnapshot = state.chunkSnapshotsById().get(chunkId);
        if (chunkSnapshot == null) {
            throw new NoSuchElementException("chunk graph snapshot does not exist: " + chunkId);
        }
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.ENTITY_MATERIALIZATION, "materializing chunk entities");
        var chunkGraph = assembleChunkGraph(chunkSnapshot, filePathsByChunkId(state.storedChunks()));
        writeChunkMaterialization(state, chunkSnapshot, chunkGraph, action);
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.ENTITY_MATERIALIZATION, "materialized chunk entities");
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.RELATION_MATERIALIZATION, "materializing chunk relations");
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.RELATION_MATERIALIZATION, "materialized chunk relations");
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.VECTOR_REPAIR, "repairing chunk graph vectors");
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.VECTOR_REPAIR, "repaired chunk graph vectors");
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.FINALIZING, "finalizing chunk graph materialization");
        persistSnapshotIfConfigured();
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.FINALIZING, "chunk graph materialization finalized");

        var after = toChunkStatus(loadState(documentId), chunkId);
        metadataReporter.updateMetadata(Map.of(
            "documentId", documentId,
            "chunkId", chunkId,
            "requestedAction", action.name(),
            "finalStatus", after.graphStatus().name()
        ));
        return new ChunkGraphMaterializationResult(
            documentId,
            chunkId,
            action,
            after.graphStatus(),
            after.expectedEntityCount(),
            after.expectedRelationCount(),
            after.materializedEntityCount(),
            after.materializedRelationCount(),
            "chunk graph materialized",
            after.errorMessage()
        );
    }

    private void materializeDocumentState(MaterializationState state, GraphMaterializationMode mode) {
        cancellationCheckpoint.check();
        if (state.chunkSnapshots().isEmpty()) {
            throw new IllegalStateException("document graph snapshot does not exist: " + state.documentId());
        }
        long started = System.nanoTime();
        log.info(
            "LightRAG graph materializeDocumentState started: documentId={}, mode={}, chunks={}, expectedEntities={}, expectedRelations={}",
            state.documentId(),
            mode,
            state.chunkSnapshots().size(),
            state.expectedGraph().entities().size(),
            state.expectedGraph().relations().size()
        );
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.ENTITY_MATERIALIZATION, "materializing document entities");
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.RELATION_MATERIALIZATION, "materializing document relations");
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.VECTOR_REPAIR, "repairing graph vectors");
        long writeStarted = System.nanoTime();
        cancellationCheckpoint.check();
        storageProvider.writeAtomically(storage -> {
            long saveGraphStarted = System.nanoTime();
            saveGraph(state.expectedGraph(), storage);
            long saveGraphAt = System.nanoTime();
            saveEntityVectors(state.expectedGraph().entities(), storage);
            long entityVectorsAt = System.nanoTime();
            saveRelationVectors(state.expectedGraph().relations(), storage);
            long relationVectorsAt = System.nanoTime();
            storage.documentStatusStore().save(new DocumentStatusStore.StatusRecord(
                state.documentId(),
                DocumentStatus.PROCESSED,
                "graph materialized in %s mode".formatted(mode.name()),
                null,
                statusMetadata(state.storedChunks())
            ));
            long statusAt = System.nanoTime();
            appendSuccessJournals(state, mode);
            long journalsAt = System.nanoTime();
            log.info(
                "LightRAG graph materializeDocumentState write phases completed: documentId={}, saveGraphMs={}, entityVectorsMs={}, relationVectorsMs={}, statusMs={}, journalsMs={}",
                state.documentId(),
                elapsedMillis(saveGraphStarted, saveGraphAt),
                elapsedMillis(saveGraphAt, entityVectorsAt),
                elapsedMillis(entityVectorsAt, relationVectorsAt),
                elapsedMillis(relationVectorsAt, statusAt),
                elapsedMillis(statusAt, journalsAt)
            );
            return null;
        });
        if (assertionIngestWriter != null) {
            assertionIngestWriter.write(
                state.documentId(),
                state.expectedGraph(),
                toChunkExtractions(state.chunkSnapshots(), filePathsByChunkId(state.storedChunks()), textsByChunkId(state.storedChunks()))
            );
        }
        long writeAt = System.nanoTime();
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.ENTITY_MATERIALIZATION, "materialized document entities");
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.RELATION_MATERIALIZATION, "materialized document relations");
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.VECTOR_REPAIR, "repaired graph vectors");
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.FINALIZING, "finalizing graph materialization");
        persistSnapshotIfConfigured();
        long finalizedAt = System.nanoTime();
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.FINALIZING, "graph materialization finalized");
        log.info(
            "LightRAG graph materializeDocumentState completed: documentId={}, mode={}, writeAtomicMs={}, finalizingMs={}, totalMs={}",
            state.documentId(),
            mode,
            elapsedMillis(writeStarted, writeAt),
            elapsedMillis(writeAt, finalizedAt),
            elapsedMillis(started, finalizedAt)
        );
    }

    private MaterializationState rebuildSnapshot(String documentId, MaterializationState currentState) {
        cancellationCheckpoint.check();
        long started = System.nanoTime();
        var storedChunks = storageProvider.chunkStore().listByDocument(documentId).stream()
            .map(chunk -> new Chunk(chunk.id(), chunk.documentId(), chunk.text(), chunk.tokenCount(), chunk.order(), chunk.metadata()))
            .toList();
        long chunksListedAt = System.nanoTime();
        if (storedChunks.isEmpty()) {
            throw new IllegalStateException("cannot rebuild graph snapshot because stored chunks do not exist: " + documentId);
        }
        log.info(
            "LightRAG graph rebuildSnapshot chunks loaded: documentId={}, chunks={}, listChunksMs={}",
            documentId,
            storedChunks.size(),
            elapsedMillis(started, chunksListedAt)
        );
        var rebuiltExtractions = refineExtractions(storedChunks);
        long refinedAt = System.nanoTime();
        var now = Instant.now();
        var version = currentState.snapshotVersion() + 1;
        var documentSnapshot = new DocumentGraphSnapshotStore.DocumentGraphSnapshot(
            documentId,
            version,
            SnapshotStatus.READY,
            SnapshotSource.RECOVERED_FROM_STORAGE,
            storedChunks.size(),
            now,
            now,
            null
        );
        var chunkSnapshots = toChunkSnapshots(documentId, rebuiltExtractions, storedChunks, now);
        long snapshotBuiltAt = System.nanoTime();
        cancellationCheckpoint.check();
        storageProvider.writeAtomically(storage -> {
            storage.documentGraphSnapshotStore().saveDocument(documentSnapshot);
            storage.documentGraphSnapshotStore().saveChunks(documentId, chunkSnapshots);
            storage.documentGraphJournalStore().delete(documentId);
            return null;
        });
        long writtenAt = System.nanoTime();
        log.info(
            "LightRAG graph rebuildSnapshot completed: documentId={}, chunks={}, refineExtractionsMs={}, buildSnapshotMs={}, writeAtomicMs={}, totalMs={}",
            documentId,
            storedChunks.size(),
            elapsedMillis(chunksListedAt, refinedAt),
            elapsedMillis(refinedAt, snapshotBuiltAt),
            elapsedMillis(snapshotBuiltAt, writtenAt),
            elapsedMillis(started, writtenAt)
        );
        return loadState(documentId);
    }

    private void writeChunkMaterialization(
        MaterializationState state,
        DocumentGraphSnapshotStore.ChunkGraphSnapshot chunkSnapshot,
        GraphAssembler.Graph chunkGraph,
        GraphChunkAction action
    ) {
        cancellationCheckpoint.check();
        storageProvider.writeAtomically(storage -> {
            saveGraph(chunkGraph, storage);
            saveEntityVectors(chunkGraph.entities(), storage);
            saveRelationVectors(chunkGraph.relations(), storage);
            storage.documentStatusStore().save(new DocumentStatusStore.StatusRecord(
                state.documentId(),
                DocumentStatus.PROCESSED,
                "chunk graph materialized for %s".formatted(chunkSnapshot.chunkId()),
                null
            ));
            appendChunkJournal(state, chunkSnapshot, chunkGraph, action);
            appendDocumentJournalFromState(state.documentId(), action == GraphChunkAction.REPAIR
                ? GraphMaterializationMode.REPAIR
                : GraphMaterializationMode.RESUME);
            return null;
        });
        if (assertionIngestWriter != null) {
            assertionIngestWriter.writeChunk(
                state.documentId(),
                chunkGraph,
                toChunkExtractions(
                    List.of(chunkSnapshot),
                    filePathsByChunkId(state.storedChunks()),
                    textsByChunkId(state.storedChunks())
                )
            );
        }
    }

    private void appendSuccessJournals(MaterializationState state, GraphMaterializationMode mode) {
        var now = Instant.now();
        storageProvider.documentGraphJournalStore().appendDocument(new DocumentGraphJournalStore.DocumentGraphJournal(
            state.documentId(),
            state.snapshotVersion(),
            GraphMaterializationStatus.MERGED,
            mode,
            state.expectedEntityIds().size(),
            state.expectedRelationIds().size(),
            state.expectedEntityIds().size(),
            state.expectedRelationIds().size(),
            FailureStage.FINALIZING,
            now,
            now,
            null
        ));
        storageProvider.documentGraphJournalStore().appendChunks(state.documentId(), state.chunkSnapshots().stream()
            .map(snapshot -> {
                var chunkGraph = assembleChunkGraph(snapshot);
                var entityKeys = chunkGraph.entities().stream().map(Entity::id).toList();
                var relationKeys = chunkGraph.relations().stream().map(Relation::id).toList();
                return new DocumentGraphJournalStore.ChunkGraphJournal(
                    state.documentId(),
                    snapshot.chunkId(),
                    state.snapshotVersion(),
                    ChunkMergeStatus.SUCCEEDED,
                    ChunkGraphStatus.MATERIALIZED,
                    entityKeys,
                    relationKeys,
                    entityKeys,
                    relationKeys,
                    FailureStage.FINALIZING,
                    now,
                    null
                );
            })
            .toList());
    }

    private void appendChunkJournal(
        MaterializationState state,
        DocumentGraphSnapshotStore.ChunkGraphSnapshot chunkSnapshot,
        GraphAssembler.Graph chunkGraph,
        GraphChunkAction action
    ) {
        var entityKeys = chunkGraph.entities().stream().map(Entity::id).toList();
        var relationKeys = chunkGraph.relations().stream().map(Relation::id).toList();
        storageProvider.documentGraphJournalStore().appendChunks(state.documentId(), List.of(
            new DocumentGraphJournalStore.ChunkGraphJournal(
                state.documentId(),
                chunkSnapshot.chunkId(),
                state.snapshotVersion(),
                ChunkMergeStatus.SUCCEEDED,
                ChunkGraphStatus.MATERIALIZED,
                entityKeys,
                relationKeys,
                entityKeys,
                relationKeys,
                FailureStage.FINALIZING,
                Instant.now(),
                null
            )
        ));
    }

    private void appendDocumentJournalFromState(String documentId, GraphMaterializationMode mode) {
        var inspection = toInspection(loadState(documentId));
        storageProvider.documentGraphJournalStore().appendDocument(new DocumentGraphJournalStore.DocumentGraphJournal(
            documentId,
            inspection.snapshotVersion(),
            inspection.graphStatus(),
            mode,
            inspection.expectedEntityCount(),
            inspection.expectedRelationCount(),
            inspection.expectedEntityCount() - inspection.missingEntityKeys().size(),
            inspection.expectedRelationCount() - inspection.missingRelationKeys().size(),
            inspection.graphStatus() == GraphMaterializationStatus.MERGED
                ? FailureStage.FINALIZING
                : FailureStage.RELATION_MATERIALIZATION,
            Instant.now(),
            Instant.now(),
            inspection.graphStatus() == GraphMaterializationStatus.MERGED ? null : inspection.summary()
        ));
    }

    private DocumentGraphInspection toInspection(MaterializationState state) {
        var missingEntities = difference(state.expectedEntityIds(), state.actualEntityIds());
        var missingRelations = difference(state.expectedRelationIds(), state.actualRelationIds());
        var orphanEntities = difference(state.actualEntityIds(), state.expectedEntityIds());
        var orphanRelations = difference(state.actualRelationIds(), state.expectedRelationIds());
        var graphStatus = determineDocumentGraphStatus(state, missingEntities, missingRelations, orphanEntities, orphanRelations);
        var recommendedMode = determineRecommendedMode(state, graphStatus, missingEntities, missingRelations, orphanEntities, orphanRelations);
        return new DocumentGraphInspection(
            state.documentId(),
            state.documentStatus().status(),
            graphStatus,
            state.snapshotStatus(),
            state.snapshotVersion(),
            state.expectedEntityIds().size(),
            state.expectedRelationIds().size(),
            state.expectedEntityIds().size() - missingEntities.size(),
            state.expectedRelationIds().size() - missingRelations.size(),
            missingEntities,
            missingRelations,
            orphanEntities,
            orphanRelations,
            recommendedMode,
            state.snapshotStatus() != SnapshotStatus.FAILED || !state.storedChunks().isEmpty(),
            summarizeDocumentState(graphStatus, missingEntities, missingRelations, orphanEntities, orphanRelations)
        );
    }

    private DocumentChunkGraphStatus toChunkStatus(MaterializationState state, String chunkId) {
        var chunkSnapshot = state.chunkSnapshotsById().get(chunkId);
        if (chunkSnapshot == null) {
            throw new NoSuchElementException("chunk graph snapshot does not exist: " + chunkId);
        }
        var expectedChunkGraph = assembleChunkGraph(chunkSnapshot);
        var expectedEntities = expectedChunkGraph.entities().stream().map(Entity::id).toList();
        var expectedRelations = expectedChunkGraph.relations().stream().map(Relation::id).toList();
        var actualEntities = state.actualEntitiesByChunkId().getOrDefault(chunkId, Set.of()).stream().sorted().toList();
        var actualRelations = state.actualRelationsByChunkId().getOrDefault(chunkId, Set.of()).stream().sorted().toList();
        var missingEntities = difference(expectedEntities, actualEntities);
        var missingRelations = difference(expectedRelations, actualRelations);
        var journal = state.latestChunkJournalById().get(chunkId);
        var graphStatus = determineChunkGraphStatus(chunkSnapshot, actualEntities, actualRelations, missingEntities, missingRelations, journal);
        return new DocumentChunkGraphStatus(
            state.documentId(),
            chunkId,
            chunkSnapshot.chunkOrder(),
            chunkSnapshot.extractStatus(),
            journal == null ? ChunkMergeStatus.NOT_STARTED : journal.mergeStatus(),
            graphStatus,
            expectedEntities.size(),
            expectedRelations.size(),
            actualEntities.size(),
            actualRelations.size(),
            missingEntities,
            missingRelations,
            chunkSnapshot.extractStatus() == ChunkExtractStatus.SUCCEEDED,
            determineRecommendedAction(graphStatus, actualEntities, actualRelations, missingEntities, missingRelations),
            journal == null ? chunkSnapshot.errorMessage() : journal.errorMessage()
        );
    }

    private MaterializationState loadState(String documentId) {
        var normalizedDocumentId = requireNonBlank(documentId, "documentId");
        var chunkSnapshots = storageProvider.documentGraphSnapshotStore().listChunks(normalizedDocumentId);
        var documentSnapshot = storageProvider.documentGraphSnapshotStore().loadDocument(normalizedDocumentId).orElse(null);
        var latestDocumentJournal = latest(storageProvider.documentGraphJournalStore().listDocumentJournals(normalizedDocumentId), DocumentGraphJournalStore.DocumentGraphJournal::updatedAt);
        var latestChunkJournals = latestByKey(
            storageProvider.documentGraphJournalStore().listChunkJournals(normalizedDocumentId),
            DocumentGraphJournalStore.ChunkGraphJournal::chunkId,
            DocumentGraphJournalStore.ChunkGraphJournal::updatedAt
        );
        var storedChunks = storageProvider.chunkStore().listByDocument(normalizedDocumentId).stream()
            .map(chunk -> new Chunk(chunk.id(), chunk.documentId(), chunk.text(), chunk.tokenCount(), chunk.order(), chunk.metadata()))
            .toList();
        var expectedGraph = chunkSnapshots.isEmpty()
            ? new GraphAssembler.Graph(List.of(), List.of())
            : graphAssembler.assemble(toChunkExtractions(chunkSnapshots, filePathsByChunkId(storedChunks)));
        var chunkIds = chunkSnapshots.stream().map(DocumentGraphSnapshotStore.ChunkGraphSnapshot::chunkId)
            .collect(Collectors.toCollection(LinkedHashSet::new));
        var actualEntities = storageProvider.graphStore().allEntities().stream()
            .filter(entity -> intersects(entity.sourceChunkIds(), chunkIds))
            .toList();
        var actualRelations = storageProvider.graphStore().allRelations().stream()
            .filter(relation -> intersects(relation.sourceChunkIds(), chunkIds))
            .toList();
        return new MaterializationState(
            normalizedDocumentId,
            documentSnapshot,
            chunkSnapshots,
            latestDocumentJournal,
            latestChunkJournals,
            storageProvider.documentStatusStore().load(normalizedDocumentId)
                .orElse(new DocumentStatusStore.StatusRecord(normalizedDocumentId, DocumentStatus.FAILED, "", "document status does not exist")),
            expectedGraph,
            actualEntities,
            actualRelations,
            storedChunks
        );
    }

    private GraphMaterializationMode resolveMode(DocumentGraphInspection inspection, GraphMaterializationMode requestedMode) {
        if (requestedMode != GraphMaterializationMode.AUTO) {
            return requestedMode;
        }
        return inspection.recommendedMode() == GraphMaterializationMode.AUTO
            ? GraphMaterializationMode.RESUME
            : inspection.recommendedMode();
    }

    private List<GraphAssembler.ChunkExtraction> refineExtractions(List<Chunk> chunks) {
        cancellationCheckpoint.check();
        long started = System.nanoTime();
        var parallelism = Math.min(chunkExtractParallelism, Math.max(1, chunks.size()));
        log.info(
            "LightRAG graph refineExtractions started: chunks={}, mode={}, parallelism={}",
            chunks.size(),
            parallelism <= 1 || chunks.size() <= 1 ? "SEQUENTIAL" : "CONCURRENT",
            parallelism
        );
        var primaryExtractions = parallelism <= 1 || chunks.size() <= 1
            ? extractPrimarySequentially(chunks)
            : extractPrimaryConcurrently(chunks);
        long extractedAt = System.nanoTime();
        var refined = extractionRefinementPipeline.refine(primaryExtractions);
        refined = validateRefinedExtractions(refined, chunks);
        long refinedAt = System.nanoTime();
        log.info(
            "LightRAG graph refineExtractions completed: chunks={}, extractionMs={}, refinementMs={}, totalMs={}",
            chunks.size(),
            elapsedMillis(started, extractedAt),
            elapsedMillis(extractedAt, refinedAt),
            elapsedMillis(started, refinedAt)
        );
        return refined;
    }

    private List<GraphAssembler.ChunkExtraction> validateRefinedExtractions(
        List<GraphAssembler.ChunkExtraction> refined,
        List<Chunk> chunks
    ) {
        if (kgExtractionValidator == null) {
            return refined;
        }
        var textByChunkId = chunks.stream()
            .collect(java.util.stream.Collectors.toMap(
                Chunk::id,
                Chunk::text,
                (left, right) -> left,
                java.util.LinkedHashMap::new
            ));
        long entitiesBefore = refined.stream()
            .mapToLong(extraction -> extraction.extraction().entities().size())
            .sum();
        long relationsBefore = refined.stream()
            .mapToLong(extraction -> extraction.extraction().relations().size())
            .sum();
        List<GraphAssembler.ChunkExtraction> validated = new ArrayList<>(refined.size());
        for (GraphAssembler.ChunkExtraction extraction : refined) {
            var result = kgExtractionValidator.validate(
                extraction.chunkId(),
                textByChunkId.getOrDefault(extraction.chunkId(), ""),
                extraction.extraction()
            );
            validated.add(new GraphAssembler.ChunkExtraction(
                extraction.chunkId(),
                result,
                extraction.llmCacheIds(),
                extraction.filePath(),
                extraction.sourceText()
            ));
        }
        long entitiesAfter = validated.stream()
            .mapToLong(extraction -> extraction.extraction().entities().size())
            .sum();
        long relationsAfter = validated.stream()
            .mapToLong(extraction -> extraction.extraction().relations().size())
            .sum();
        log.info(
            "LightRAG ontology validation completed: chunks={}, entitiesBefore={}, entitiesAfter={},"
                + " relationsBefore={}, relationsAfter={}",
            refined.size(),
            entitiesBefore,
            entitiesAfter,
            relationsBefore,
            relationsAfter
        );
        return List.copyOf(validated);
    }

    private List<PrimaryChunkExtraction> extractPrimarySequentially(List<Chunk> chunks) {
        var primaryExtractions = new ArrayList<PrimaryChunkExtraction>(chunks.size());
        for (int index = 0; index < chunks.size(); index++) {
            cancellationCheckpoint.check();
            primaryExtractions.add(primaryChunkExtraction(chunks.get(index), index));
        }
        return List.copyOf(primaryExtractions);
    }

    private List<PrimaryChunkExtraction> extractPrimaryConcurrently(List<Chunk> chunks) {
        ExecutorService executor = Executors.newFixedThreadPool(Math.min(chunkExtractParallelism, chunks.size()));
        var completionService = new ExecutorCompletionService<IndexedPrimaryExtraction>(executor);
        var pendingTasks = new LinkedHashMap<Future<IndexedPrimaryExtraction>, Integer>();
        try {
            var results = new PrimaryChunkExtraction[chunks.size()];
            for (int index = 0; index < chunks.size(); index++) {
                final int taskIndex = index;
                pendingTasks.put(
                    completionService.submit(() -> {
                        cancellationCheckpoint.check();
                        return new IndexedPrimaryExtraction(taskIndex, primaryChunkExtraction(chunks.get(taskIndex), taskIndex));
                    }),
                    taskIndex
                );
            }
            while (!pendingTasks.isEmpty()) {
                cancellationCheckpoint.check();
                var completed = completionService.poll(COMPLETION_POLL_MILLIS, TimeUnit.MILLISECONDS);
                if (completed == null) {
                    continue;
                }
                pendingTasks.remove(completed);
                var extraction = completed.get();
                results[extraction.index()] = extraction.extraction();
            }
            return List.of(results);
        } catch (ExecutionException exception) {
            cancelPending(pendingTasks.keySet());
            rethrowTaskFailure(exception.getCause());
            throw new IllegalStateException("chunk extraction failed", exception.getCause());
        } catch (InterruptedException exception) {
            cancelPending(pendingTasks.keySet());
            Thread.currentThread().interrupt();
            throw new RuntimeException("chunk extraction interrupted", exception);
        } catch (RuntimeException exception) {
            cancelPending(pendingTasks.keySet());
            throw exception;
        } finally {
            shutdownExecutor(executor);
        }
    }

    private PrimaryChunkExtraction primaryChunkExtraction(Chunk chunk, int index) {
        log.info(
            "LightRAG graph refineExtractions chunk extraction started: chunkId={}, order={}, index={}, thread={}",
            chunk.id(),
            chunk.order(),
            index,
            Thread.currentThread().getName()
        );
        long chunkStarted = System.nanoTime();
        var extraction = knowledgeExtractor.extractWithCacheIds(chunk);
        long chunkFinished = System.nanoTime();
        log.info(
            "LightRAG graph refineExtractions chunk extracted: chunkId={}, order={}, index={}, entities={}, relations={}, cacheIds={}, elapsedMs={}, thread={}",
            chunk.id(),
            chunk.order(),
            index,
            extraction.extraction().entities().size(),
            extraction.extraction().relations().size(),
            extraction.cacheIds().size(),
            elapsedMillis(chunkStarted, chunkFinished),
            Thread.currentThread().getName()
        );
        return new PrimaryChunkExtraction(chunk, extraction.extraction(), extraction.cacheIds());
    }

    private static void cancelPending(Collection<? extends Future<?>> futures) {
        for (var future : futures) {
            future.cancel(true);
        }
    }

    private static void shutdownExecutor(ExecutorService executor) {
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                log.warn(
                    "LightRAG graph extraction workers did not terminate within {}s; in-flight ChatModel calls are expected to honour thread interruption (see the contract on the ChatModel parameter)",
                    SHUTDOWN_TIMEOUT_SECONDS
                );
            }
        } catch (InterruptedException interruption) {
            Thread.currentThread().interrupt();
        }
    }

    private static void rethrowTaskFailure(Throwable failure) {
        if (failure instanceof RuntimeException runtimeException) {
            throw runtimeException;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new IllegalStateException("chunk extraction failed", failure);
    }

    // Package-private so attribute-conservation tests can prove the snapshot save/restore round-trip.
    List<DocumentGraphSnapshotStore.ChunkGraphSnapshot> toChunkSnapshots(
        String documentId,
        List<GraphAssembler.ChunkExtraction> extractions,
        List<Chunk> chunks,
        Instant now
    ) {
        var chunksById = chunks.stream().collect(Collectors.toMap(Chunk::id, Function.identity()));
        return extractions.stream()
            .map(extraction -> {
                var chunk = chunksById.get(extraction.chunkId());
                return new DocumentGraphSnapshotStore.ChunkGraphSnapshot(
                    documentId,
                    extraction.chunkId(),
                    chunk.order(),
                    Integer.toHexString(chunk.text().hashCode()),
                    ChunkExtractStatus.SUCCEEDED,
                    extraction.extraction().entities().stream()
                        .map(entity -> new DocumentGraphSnapshotStore.ExtractedEntityRecord(
                            entity.name(),
                            normalizedEntityType(entity.type()),
                            entity.description(),
                            entity.aliases(),
                            entity.attributes()
                        ))
                        .toList(),
                    extraction.extraction().relations().stream()
                        .map(relation -> new DocumentGraphSnapshotStore.ExtractedRelationRecord(
                            relation.sourceEntityName(),
                            relation.targetEntityName(),
                            relation.keywords(),
                            relation.description(),
                            relation.weight(),
                            relation.attributes(),
                            relation.validFromText(), relation.validToText(),
                            relation.validFromQuote(), relation.validToQuote(),
                            relation.evidenceQuote(), relation.sourceSpan(),
                            relation.sourceTextSha256()
                        ))
                        .toList(),
                    now,
                    null
                );
            })
            .sorted(java.util.Comparator.comparingInt(DocumentGraphSnapshotStore.ChunkGraphSnapshot::chunkOrder))
            .toList();
    }

    static List<GraphAssembler.ChunkExtraction> toChunkExtractions(List<DocumentGraphSnapshotStore.ChunkGraphSnapshot> chunkSnapshots) {
        return toChunkExtractions(chunkSnapshots, Map.of());
    }

    static List<GraphAssembler.ChunkExtraction> toChunkExtractions(
        List<DocumentGraphSnapshotStore.ChunkGraphSnapshot> chunkSnapshots,
        Map<String, String> filePathsByChunkId
    ) {
        return toChunkExtractions(chunkSnapshots, filePathsByChunkId, Map.of());
    }

    static List<GraphAssembler.ChunkExtraction> toChunkExtractions(
        List<DocumentGraphSnapshotStore.ChunkGraphSnapshot> chunkSnapshots,
        Map<String, String> filePathsByChunkId, Map<String, String> textsByChunkId
    ) {
        return chunkSnapshots.stream()
            .map(snapshot -> new GraphAssembler.ChunkExtraction(
                snapshot.chunkId(),
                new ExtractionResult(
                    snapshot.entities().stream()
                        .map(entity -> new io.github.lightrag.types.ExtractedEntity(
                            entity.name(),
                            entity.type(),
                            entity.description() == null ? "" : entity.description(),
                            entity.aliases(),
                            entity.attributes()
                        ))
                        .toList(),
                    snapshot.relations().stream()
                        .map(relation -> new io.github.lightrag.types.ExtractedRelation(
                            relation.sourceEntityName(),
                            relation.targetEntityName(),
                            relation.keywords(),
                            relation.description() == null ? "" : relation.description(),
                            relation.weight(),
                            relation.attributes(),
                            relation.validFromText(), relation.validToText(),
                            relation.validFromQuote(), relation.validToQuote(),
                            relation.evidenceQuote(), relation.sourceSpan(),
                            relation.sourceTextSha256()
                        ))
                        .toList(),
                    List.of()
                ),
                List.of(),
                filePathsByChunkId.getOrDefault(snapshot.chunkId(), ""),
                textsByChunkId.getOrDefault(snapshot.chunkId(), "")
            ))
            .toList();
    }

    private static Map<String, String> textsByChunkId(List<Chunk> chunks) {
        var texts = new LinkedHashMap<String, String>();
        for (var chunk : chunks) {
            texts.put(chunk.id(), chunk.text());
        }
        return texts;
    }

    private static Map<String, String> filePathsByChunkId(List<Chunk> chunks) {
        var filePaths = new LinkedHashMap<String, String>();
        for (var chunk : chunks) {
            filePaths.put(chunk.id(), MetadataKeys.filePathOf(chunk));
        }
        return filePaths;
    }

    private GraphAssembler.Graph assembleChunkGraph(DocumentGraphSnapshotStore.ChunkGraphSnapshot chunkSnapshot) {
        return graphAssembler.assemble(toChunkExtractions(List.of(chunkSnapshot)));
    }

    private GraphAssembler.Graph assembleChunkGraph(
        DocumentGraphSnapshotStore.ChunkGraphSnapshot chunkSnapshot,
        Map<String, String> filePathsByChunkId
    ) {
        return graphAssembler.assemble(toChunkExtractions(List.of(chunkSnapshot), filePathsByChunkId));
    }

    // Package-private so attribute-conservation tests can drive the real save boundary.
    void saveGraph(GraphAssembler.Graph graph, AtomicStorageProvider.AtomicStorageView storage) {
        var entities = graph.entities();
        var relations = graph.relations();
        var graphStore = storage.graphStore();
        if (!entities.isEmpty()) {
            long entityStarted = System.nanoTime();
            var existingEntitiesById = new LinkedHashMap<String, GraphStore.EntityRecord>();
            for (var entity : graphStore.loadEntities(distinctIds(entities.stream().map(Entity::id).toList()))) {
                existingEntitiesById.put(entity.id(), entity);
            }
            long entityLoadedAt = System.nanoTime();
            var entitiesById = new LinkedHashMap<String, List<Entity>>();
            for (var entity : entities) {
                entitiesById.computeIfAbsent(entity.id(), ignored -> new ArrayList<>()).add(entity);
            }
            var mergedEntities = new LinkedHashMap<String, GraphStore.EntityRecord>();
            for (var group : entitiesById.values()) {
                mergedEntities.put(
                    group.get(0).id(),
                    mergeEntityBatch(
                        existingEntitiesById.get(group.get(0).id()),
                        group,
                        graph.entityTypeCounts().getOrDefault(group.get(0).id(), Map.of())
                    )
                );
            }
            long entityMergedAt = System.nanoTime();
            // All entity merge/vote branches converge here: project once, right before persistence.
            graphStore.saveEntities(projectEntityRecords(List.copyOf(mergedEntities.values())));
            long entitySavedAt = System.nanoTime();
            log.info(
                "LightRAG graph saveGraph entities completed: inputEntities={}, distinctEntities={}, existingEntities={}, loadMs={}, mergeMs={}, saveMs={}, totalMs={}",
                entities.size(),
                mergedEntities.size(),
                existingEntitiesById.size(),
                elapsedMillis(entityStarted, entityLoadedAt),
                elapsedMillis(entityLoadedAt, entityMergedAt),
                elapsedMillis(entityMergedAt, entitySavedAt),
                elapsedMillis(entityStarted, entitySavedAt)
            );
        }
        if (!relations.isEmpty()) {
            long relationStarted = System.nanoTime();
            var existingRelationsById = new LinkedHashMap<String, GraphStore.RelationRecord>();
            for (var relation : graphStore.loadRelations(distinctIds(relations.stream().map(Relation::id).toList()))) {
                existingRelationsById.put(relation.id(), relation);
            }
            long relationLoadedAt = System.nanoTime();
            var mergedRelations = new LinkedHashMap<String, GraphStore.RelationRecord>();
            for (var relation : relations) {
                var current = mergedRelations.get(relation.id());
                var mergedRelation = current != null
                    ? mergeRelation(current, relation)
                    : existingRelationsById.containsKey(relation.id())
                        ? mergeRelation(existingRelationsById.get(relation.id()), relation)
                        : mergeNewRelation(relation);
                mergedRelations.remove(relation.id());
                mergedRelations.put(relation.id(), mergedRelation);
            }
            long relationMergedAt = System.nanoTime();
            // All relation merge branches (new/existing/merged/early-return) converge here.
            graphStore.saveRelations(projectRelationRecords(List.copyOf(mergedRelations.values())));
            long relationSavedAt = System.nanoTime();
            log.info(
                "LightRAG graph saveGraph relations completed: inputRelations={}, distinctRelations={}, existingRelations={}, loadMs={}, mergeMs={}, saveMs={}, totalMs={}",
                relations.size(),
                mergedRelations.size(),
                existingRelationsById.size(),
                elapsedMillis(relationStarted, relationLoadedAt),
                elapsedMillis(relationLoadedAt, relationMergedAt),
                elapsedMillis(relationMergedAt, relationSavedAt),
                elapsedMillis(relationStarted, relationSavedAt)
            );
        }
    }

    private static List<String> distinctIds(List<String> ids) {
        return new ArrayList<>(new LinkedHashSet<>(ids));
    }

    private void saveEntityVectors(List<Entity> entities, AtomicStorageView storage) {
        if (entities.isEmpty() || storage.vectorStore() instanceof NoopVectorStore) {
            return;
        }
        long started = System.nanoTime();
        var vectors = toVectorRecords(entities.stream().map(Entity::id).toList(), embeddingBatcher.embedAll(
            entities.stream().map(GraphMaterializationPipeline::entitySummary).toList()
        ));
        EmbeddingSpaceGuard.verifyOrRecord(storage, embeddingBatcher.cacheIdentity(), vectors);
        var vectorStore = storage.vectorStore();
        long embeddedAt = System.nanoTime();
        if (vectorStore instanceof HybridVectorStore hybridVectorStore) {
            hybridVectorStore.saveAllEnriched(StorageSnapshots.ENTITY_NAMESPACE, HybridVectorPayloads.entityPayloads(entities, vectors));
            long savedAt = System.nanoTime();
            log.info(
                "LightRAG graph saveEntityVectors completed: entities={}, embedMs={}, saveMs={}, totalMs={}",
                entities.size(),
                elapsedMillis(started, embeddedAt),
                elapsedMillis(embeddedAt, savedAt),
                elapsedMillis(started, savedAt)
            );
            return;
        }
        vectorStore.saveAll(StorageSnapshots.ENTITY_NAMESPACE, vectors);
        long savedAt = System.nanoTime();
        log.info(
            "LightRAG graph saveEntityVectors completed: entities={}, embedMs={}, saveMs={}, totalMs={}",
            entities.size(),
            elapsedMillis(started, embeddedAt),
            elapsedMillis(embeddedAt, savedAt),
            elapsedMillis(started, savedAt)
        );
    }

    private void saveRelationVectors(List<Relation> relations, AtomicStorageView storage) {
        if (relations.isEmpty() || storage.vectorStore() instanceof NoopVectorStore) {
            return;
        }
        long started = System.nanoTime();
        var vectors = toVectorRecords(relations.stream().map(Relation::id).toList(), embeddingBatcher.embedAll(
            relations.stream().map(GraphMaterializationPipeline::relationSummary).toList()
        ));
        EmbeddingSpaceGuard.verifyOrRecord(storage, embeddingBatcher.cacheIdentity(), vectors);
        var vectorStore = storage.vectorStore();
        long embeddedAt = System.nanoTime();
        if (vectorStore instanceof HybridVectorStore hybridVectorStore) {
            hybridVectorStore.saveAllEnriched(StorageSnapshots.RELATION_NAMESPACE, HybridVectorPayloads.relationPayloads(relations, vectors));
            long savedAt = System.nanoTime();
            log.info(
                "LightRAG graph saveRelationVectors completed: relations={}, embedMs={}, saveMs={}, totalMs={}",
                relations.size(),
                elapsedMillis(started, embeddedAt),
                elapsedMillis(embeddedAt, savedAt),
                elapsedMillis(started, savedAt)
            );
            return;
        }
        vectorStore.saveAll(StorageSnapshots.RELATION_NAMESPACE, vectors);
        long savedAt = System.nanoTime();
        log.info(
            "LightRAG graph saveRelationVectors completed: relations={}, embedMs={}, saveMs={}, totalMs={}",
            relations.size(),
            elapsedMillis(started, embeddedAt),
            elapsedMillis(embeddedAt, savedAt),
            elapsedMillis(started, savedAt)
        );
    }

    private void persistSnapshotIfConfigured() {
        StorageSnapshots.persistIfConfigured(storageProvider, snapshotPath);
    }

    private static GraphMaterializationStatus determineDocumentGraphStatus(
        MaterializationState state,
        List<String> missingEntities,
        List<String> missingRelations,
        List<String> orphanEntities,
        List<String> orphanRelations
    ) {
        if (state.chunkSnapshots().isEmpty()) {
            return GraphMaterializationStatus.MISSING;
        }
        if (missingEntities.isEmpty() && missingRelations.isEmpty() && orphanEntities.isEmpty() && orphanRelations.isEmpty()) {
            return GraphMaterializationStatus.MERGED;
        }
        if (!state.actualEntityIds().isEmpty() || !state.actualRelationIds().isEmpty()) {
            return GraphMaterializationStatus.PARTIAL;
        }
        if (state.latestDocumentJournal() != null && state.latestDocumentJournal().status() == GraphMaterializationStatus.FAILED) {
            return GraphMaterializationStatus.FAILED;
        }
        return GraphMaterializationStatus.MISSING;
    }

    /**
     * Chooses the repair strategy for a document.
     *
     * <p>The chunk-snapshot mismatch check compares chunk-id <em>sets</em>: adding or removing even a single chunk
     * escalates to a full {@link GraphMaterializationMode#REBUILD} rather than a per-chunk repair. This is a
     * safety-first trade — a set mismatch means the persisted snapshot no longer corresponds to the current chunking,
     * and arguing a minimal per-chunk repair correct costs more than re-extraction — so expect rebuilds to be more
     * frequent than strictly necessary. The comparison is order-insensitive, and an empty stored chunk set is never a
     * mismatch.</p>
     */
    private static GraphMaterializationMode determineRecommendedMode(
        MaterializationState state,
        GraphMaterializationStatus graphStatus,
        List<String> missingEntities,
        List<String> missingRelations,
        List<String> orphanEntities,
        List<String> orphanRelations
    ) {
        if (state.chunkSnapshots().isEmpty()) {
            return GraphMaterializationMode.REBUILD;
        }
        if (state.chunkSnapshotMismatch()) {
            return GraphMaterializationMode.REBUILD;
        }
        if (graphStatus == GraphMaterializationStatus.MERGED) {
            return GraphMaterializationMode.AUTO;
        }
        if (!orphanEntities.isEmpty() || !orphanRelations.isEmpty()) {
            return GraphMaterializationMode.REPAIR;
        }
        if (!missingEntities.isEmpty() || !missingRelations.isEmpty()) {
            return state.actualEntityIds().isEmpty() && state.actualRelationIds().isEmpty()
                ? GraphMaterializationMode.RESUME
                : GraphMaterializationMode.REPAIR;
        }
        return GraphMaterializationMode.RESUME;
    }

    private static String summarizeDocumentState(
        GraphMaterializationStatus graphStatus,
        List<String> missingEntities,
        List<String> missingRelations,
        List<String> orphanEntities,
        List<String> orphanRelations
    ) {
        return "graphStatus=%s missingEntities=%d missingRelations=%d orphanEntities=%d orphanRelations=%d".formatted(
            graphStatus.name(),
            missingEntities.size(),
            missingRelations.size(),
            orphanEntities.size(),
            orphanRelations.size()
        );
    }

    private static Map<String, Object> statusMetadata(List<Chunk> chunks) {
        var ids = chunks.stream().map(Chunk::id).toList();
        return Map.of(
            "chunks_count", ids.size(),
            "chunks_list", ids
        );
    }

    private static ChunkGraphStatus determineChunkGraphStatus(
        DocumentGraphSnapshotStore.ChunkGraphSnapshot chunkSnapshot,
        List<String> actualEntities,
        List<String> actualRelations,
        List<String> missingEntities,
        List<String> missingRelations,
        DocumentGraphJournalStore.ChunkGraphJournal journal
    ) {
        if (chunkSnapshot.extractStatus() == ChunkExtractStatus.FAILED) {
            return ChunkGraphStatus.FAILED;
        }
        if (missingEntities.isEmpty() && missingRelations.isEmpty()) {
            return ChunkGraphStatus.MATERIALIZED;
        }
        if (!actualEntities.isEmpty() || !actualRelations.isEmpty()) {
            return ChunkGraphStatus.PARTIAL;
        }
        if (journal != null && journal.graphStatus() == ChunkGraphStatus.FAILED) {
            return ChunkGraphStatus.FAILED;
        }
        return ChunkGraphStatus.MISSING;
    }

    private static GraphChunkAction determineRecommendedAction(
        ChunkGraphStatus graphStatus,
        List<String> actualEntities,
        List<String> actualRelations,
        List<String> missingEntities,
        List<String> missingRelations
    ) {
        if (graphStatus == ChunkGraphStatus.MATERIALIZED) {
            return GraphChunkAction.NONE;
        }
        if (!actualEntities.isEmpty() || !actualRelations.isEmpty()) {
            return GraphChunkAction.REPAIR;
        }
        if (!missingEntities.isEmpty() || !missingRelations.isEmpty()) {
            return GraphChunkAction.RESUME;
        }
        return GraphChunkAction.NONE;
    }

    private static List<String> difference(Collection<String> left, Collection<String> right) {
        var rightSet = new LinkedHashSet<>(right);
        return left.stream()
            .filter(value -> !rightSet.contains(value))
            .sorted()
            .toList();
    }

    private static boolean intersects(List<String> sourceChunkIds, Set<String> expectedChunkIds) {
        for (var sourceChunkId : sourceChunkIds) {
            if (expectedChunkIds.contains(sourceChunkId)) {
                return true;
            }
        }
        return false;
    }

    private static <T, K> Map<K, T> latestByKey(List<T> values, Function<T, K> keyExtractor, Function<T, Instant> timeExtractor) {
        var latest = new LinkedHashMap<K, T>();
        for (var value : values) {
            var key = keyExtractor.apply(value);
            var existing = latest.get(key);
            if (existing == null || timeExtractor.apply(existing).isBefore(timeExtractor.apply(value))) {
                latest.put(key, value);
            }
        }
        return Map.copyOf(latest);
    }

    private static <T> T latest(List<T> values, Function<T, Instant> timeExtractor) {
        T latest = null;
        for (var value : values) {
            if (latest == null || timeExtractor.apply(latest).isBefore(timeExtractor.apply(value))) {
                latest = value;
            }
        }
        return latest;
    }

    private static List<VectorStore.VectorRecord> toVectorRecords(List<String> ids, List<List<Double>> embeddings) {
        if (ids.size() != embeddings.size()) {
            throw new IllegalStateException("embedding count does not match indexed item count");
        }
        var vectors = new ArrayList<VectorStore.VectorRecord>(ids.size());
        for (int index = 0; index < ids.size(); index++) {
            vectors.add(new VectorStore.VectorRecord(ids.get(index), embeddings.get(index)));
        }
        return List.copyOf(vectors);
    }

    private static long elapsedMillis(long startedNanos, long endedNanos) {
        return Math.max(0L, (endedNanos - startedNanos) / 1_000_000L);
    }

    /**
     * Final, once-per-record attribute projection for entities, applied after the
     * merge/type-vote and immediately before {@code saveGraph}'s entity save.
     */
    List<GraphStore.EntityRecord> projectEntityRecords(List<GraphStore.EntityRecord> records) {
        return records.stream().map(record -> {
            var projected = OntologyAttributeProjector.projectEntity(
                record.type(),
                record.attributes(),
                attributeProjectionOntology
            );
            if (projected.equals(record.attributes())) {
                return record;
            }
            return new GraphStore.EntityRecord(
                record.id(),
                record.name(),
                record.type(),
                record.description(),
                record.aliases(),
                record.sourceChunkIds(),
                record.filePath(),
                projected
            );
        }).toList();
    }

    /**
     * Final, once-per-record attribute projection for relations, applied after the
     * final relation merge and immediately before {@code saveGraph}'s relation save.
     */
    List<GraphStore.RelationRecord> projectRelationRecords(List<GraphStore.RelationRecord> records) {
        return records.stream().map(record -> {
            var projected = OntologyAttributeProjector.projectRelation(
                record.keywords(),
                record.attributes(),
                attributeProjectionOntology
            );
            if (projected.equals(record.attributes())) {
                return record;
            }
            return new GraphStore.RelationRecord(
                record.id(),
                record.srcId(),
                record.tgtId(),
                record.keywords(),
                record.description(),
                record.weight(),
                record.sourceId(),
                record.filePath(),
                projected
            );
        }).toList();
    }

    private GraphStore.EntityRecord mergeEntity(GraphStore.EntityRecord existing, Entity incoming) {
        return IndexingPipeline.mergeEntityWithCaps(
            existing,
            incoming,
            sourceIdsCapsEnabled,
            maxSourceIdsPerEntity,
            sourceIdsLimitMethod,
            maxFilePaths,
            descriptionSummarizer
        );
    }

    private GraphStore.EntityRecord mergeEntityBatch(
        GraphStore.EntityRecord existing,
        List<Entity> incoming,
        Map<String, Integer> batchTypeCounts
    ) {
        var merged = existing == null ? mergeNewEntity(incoming.get(0)) : mergeEntity(existing, incoming.get(0));
        for (int index = 1; index < incoming.size(); index++) {
            merged = mergeEntity(merged, incoming.get(index));
        }
        var votedType = IndexingPipeline.voteEntityType(
            batchTypeCounts.isEmpty() ? IndexingPipeline.countEntityTypes(incoming) : batchTypeCounts,
            existing == null ? null : existing.type()
        );
        return votedType.equals(merged.type())
            ? merged
            : new GraphStore.EntityRecord(merged.id(), merged.name(), votedType, merged.description(),
                merged.aliases(), merged.sourceChunkIds(), merged.filePath(), merged.attributes());
    }

    private GraphStore.RelationRecord mergeRelation(GraphStore.RelationRecord existing, Relation incoming) {
        return IndexingPipeline.mergeRelationWithCaps(
            existing,
            incoming,
            sourceIdsCapsEnabled,
            maxSourceIdsPerRelation,
            sourceIdsLimitMethod,
            maxFilePaths,
            descriptionSummarizer
        );
    }

    private GraphStore.EntityRecord mergeNewEntity(Entity entity) {
        return IndexingPipeline.newEntityRecord(
            entity,
            sourceIdsCapsEnabled,
            maxSourceIdsPerEntity,
            sourceIdsLimitMethod,
            maxFilePaths,
            descriptionSummarizer
        );
    }

    private GraphStore.RelationRecord mergeNewRelation(Relation relation) {
        return IndexingPipeline.newRelationRecord(
            relation,
            sourceIdsCapsEnabled,
            maxSourceIdsPerRelation,
            sourceIdsLimitMethod,
            maxFilePaths,
            descriptionSummarizer
        );
    }

    private static String entitySummary(Entity entity) {
        return "%s\n%s\n%s\n%s".formatted(
            entity.name(),
            entity.type(),
            entity.description(),
            String.join(", ", entity.aliases())
        );
    }

    private static String relationSummary(Relation relation) {
        return "%s\n%s\n%s\n%s".formatted(
            relation.srcId(),
            relation.keywords(),
            relation.tgtId(),
            relation.description()
        );
    }

    private static String normalizedEntityType(String type) {
        if (type == null || type.isBlank()) {
            return "Other";
        }
        return type.strip();
    }

    private static List<String> union(List<String> left, List<String> right) {
        var merged = new LinkedHashSet<String>();
        merged.addAll(left);
        merged.addAll(right);
        return List.copyOf(merged);
    }

    private static String requireNonBlank(String value, String label) {
        Objects.requireNonNull(value, label);
        var normalized = value.strip();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
        return normalized;
    }

    private record IndexedPrimaryExtraction(int index, PrimaryChunkExtraction extraction) {
    }

    private record MaterializationState(
        String documentId,
        DocumentGraphSnapshotStore.DocumentGraphSnapshot documentSnapshot,
        List<DocumentGraphSnapshotStore.ChunkGraphSnapshot> chunkSnapshots,
        DocumentGraphJournalStore.DocumentGraphJournal latestDocumentJournal,
        Map<String, DocumentGraphJournalStore.ChunkGraphJournal> latestChunkJournalById,
        DocumentStatusStore.StatusRecord documentStatus,
        GraphAssembler.Graph expectedGraph,
        List<GraphStore.EntityRecord> actualEntities,
        List<GraphStore.RelationRecord> actualRelations,
        List<Chunk> storedChunks
    ) {
        private MaterializationState {
            chunkSnapshots = List.copyOf(chunkSnapshots);
            latestChunkJournalById = Map.copyOf(latestChunkJournalById);
            actualEntities = List.copyOf(actualEntities);
            actualRelations = List.copyOf(actualRelations);
            storedChunks = List.copyOf(storedChunks);
        }

        private Map<String, DocumentGraphSnapshotStore.ChunkGraphSnapshot> chunkSnapshotsById() {
            return chunkSnapshots.stream().collect(Collectors.toMap(
                DocumentGraphSnapshotStore.ChunkGraphSnapshot::chunkId,
                Function.identity(),
                (left, right) -> right,
                LinkedHashMap::new
            ));
        }

        private Set<String> storedChunkIds() {
            return storedChunks.stream().map(Chunk::id)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        }

        private Set<String> chunkSnapshotIds() {
            return chunkSnapshots.stream()
                .map(DocumentGraphSnapshotStore.ChunkGraphSnapshot::chunkId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        }

        private boolean chunkSnapshotMismatch() {
            var currentChunkIds = storedChunkIds();
            return !currentChunkIds.isEmpty() && !currentChunkIds.equals(chunkSnapshotIds());
        }

        private Set<String> expectedEntityIds() {
            return expectedGraph.entities().stream().map(Entity::id)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        }

        private Set<String> expectedRelationIds() {
            return expectedGraph.relations().stream().map(Relation::id)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        }

        private Set<String> actualEntityIds() {
            return actualEntities.stream().map(GraphStore.EntityRecord::id)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        }

        private Set<String> actualRelationIds() {
            return actualRelations.stream().map(GraphStore.RelationRecord::id)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        }

        private Map<String, Set<String>> actualEntitiesByChunkId() {
            var grouped = new LinkedHashMap<String, Set<String>>();
            for (var entity : actualEntities) {
                for (var chunkId : entity.sourceChunkIds()) {
                    grouped.computeIfAbsent(chunkId, ignored -> new LinkedHashSet<>()).add(entity.id());
                }
            }
            return grouped;
        }

        private Map<String, Set<String>> actualRelationsByChunkId() {
            var grouped = new LinkedHashMap<String, Set<String>>();
            for (var relation : actualRelations) {
                for (var chunkId : relation.sourceChunkIds()) {
                    grouped.computeIfAbsent(chunkId, ignored -> new LinkedHashSet<>()).add(relation.id());
                }
            }
            return grouped;
        }

        private SnapshotStatus snapshotStatus() {
            return documentSnapshot == null ? SnapshotStatus.FAILED : documentSnapshot.status();
        }

        private int snapshotVersion() {
            return documentSnapshot == null ? 0 : documentSnapshot.version();
        }
    }
}
