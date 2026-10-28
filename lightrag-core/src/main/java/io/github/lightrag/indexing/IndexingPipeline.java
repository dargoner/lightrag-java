package io.github.lightrag.indexing;

import io.github.lightrag.api.DocumentStatus;
import io.github.lightrag.api.ChunkExtractStatus;
import io.github.lightrag.api.ChunkGraphStatus;
import io.github.lightrag.api.ChunkMergeStatus;
import io.github.lightrag.api.FailureStage;
import io.github.lightrag.api.GraphExtractionExample;
import io.github.lightrag.api.KgExtractionValidator;
import io.github.lightrag.api.GraphMaterializationMode;
import io.github.lightrag.api.GraphMaterializationStatus;
import io.github.lightrag.api.PreChunkedIngestRequest;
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
import io.github.lightrag.ontology.AttributeValues;
import io.github.lightrag.ontology.Ontology;
import io.github.lightrag.ontology.OntologyAttributeProjector;
import io.github.lightrag.ontology.OntologyAttributeSchema;
import io.github.lightrag.ontology.OntologyExtractionOverlay;
import io.github.lightrag.storage.AtomicStorageProvider;
import io.github.lightrag.storage.ChunkStore;
import io.github.lightrag.storage.DocumentGraphJournalStore;
import io.github.lightrag.storage.DocumentGraphSnapshotStore;
import io.github.lightrag.storage.DocumentStatusStore;
import io.github.lightrag.storage.GraphStore;
import io.github.lightrag.storage.NoopVectorStore;
import io.github.lightrag.storage.VectorStore;
import io.github.lightrag.types.Document;
import io.github.lightrag.types.PreChunkedChunk;
import io.github.lightrag.types.PreChunkedDocument;
import io.github.lightrag.types.Entity;
import io.github.lightrag.types.RawDocumentSource;
import io.github.lightrag.types.Relation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public final class IndexingPipeline {
    private static final Logger log = LoggerFactory.getLogger(IndexingPipeline.class);
    private final AtomicStorageProvider storageProvider;
    private final DocumentIngestor documentIngestor;
    private final KnowledgeExtractor knowledgeExtractor;
    private final ChatModel summaryModel;
    private final DescriptionSummarizer descriptionSummarizer;
    private final GraphAssembler graphAssembler;
    private final EmbeddingBatcher embeddingBatcher;
    private final ExtractionRefinementPipeline extractionRefinementPipeline;
    private final DocumentParsingOrchestrator documentParsingOrchestrator;
    private final Path snapshotPath;
    private final int maxParallelInsert;
    private final int chunkExtractParallelism;
    private final int entityExtractMaxGleaning;
    private final int maxExtractInputTokens;
    private final int entityExtractMaxRecords;
    private final int entityExtractMaxEntities;
    private final String entityExtractionLanguage;
    private final List<String> entityTypes;
    private final boolean graphExtractionEnabled;
    private final List<String> relationTypes;
    private final List<GraphExtractionExample> graphExtractionExamples;
    private final ExtractionRefinementOptions extractionRefinementOptions;
    private final IndexingProgressListener progressListener;
    private final int maxSourceIdsPerEntity;
    private final int maxSourceIdsPerRelation;
    private final SourceIdLimits.Method sourceIdsLimitMethod;
    private final boolean sourceIdsCapsEnabled;
    private final int maxFilePaths;
    private final KgExtractionValidator kgExtractionValidator;
    private final boolean sectionContextEnabled;
    private final OntologyExtractionOverlay ontologyExtractionOverlay;
    private final Ontology attributeProjectionOntology;
    private final AssertionIngestWriter assertionIngestWriter;
    private final Object storageMutationMonitor = new Object();

    public IndexingPipeline(
        ChatModel chatModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        Path snapshotPath,
        Chunker chunker,
        DocumentParsingOrchestrator documentParsingOrchestrator,
        int embeddingBatchSize,
        int maxParallelInsert,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        boolean embeddingSemanticMergeEnabled,
        double embeddingSemanticMergeThreshold,
        ExtractionRefinementOptions extractionRefinementOptions
    ) {
        this(
            chatModel,
            chatModel,
            embeddingModel,
            storageProvider,
            snapshotPath,
            chunker,
            documentParsingOrchestrator,
            embeddingBatchSize,
            maxParallelInsert,
            1,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            true,
            List.of(),
            List.of(),
            embeddingSemanticMergeEnabled,
            embeddingSemanticMergeThreshold,
            extractionRefinementOptions,
            IndexingProgressListener.noop()
        );
    }

    public IndexingPipeline(
        ChatModel extractionModel,
        ChatModel summaryModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        Path snapshotPath,
        Chunker chunker,
        DocumentParsingOrchestrator documentParsingOrchestrator,
        int embeddingBatchSize,
        int maxParallelInsert,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        boolean embeddingSemanticMergeEnabled,
        double embeddingSemanticMergeThreshold,
        ExtractionRefinementOptions extractionRefinementOptions
    ) {
        this(
            extractionModel,
            summaryModel,
            embeddingModel,
            storageProvider,
            snapshotPath,
            chunker,
            documentParsingOrchestrator,
            embeddingBatchSize,
            maxParallelInsert,
            1,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            true,
            List.of(),
            List.of(),
            embeddingSemanticMergeEnabled,
            embeddingSemanticMergeThreshold,
            extractionRefinementOptions,
            IndexingProgressListener.noop()
        );
    }

    public IndexingPipeline(
        ChatModel extractionModel,
        ChatModel summaryModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        Path snapshotPath,
        Chunker chunker,
        DocumentParsingOrchestrator documentParsingOrchestrator,
        int embeddingBatchSize,
        int maxParallelInsert,
        int chunkExtractParallelism,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        boolean embeddingSemanticMergeEnabled,
        double embeddingSemanticMergeThreshold,
        ExtractionRefinementOptions extractionRefinementOptions,
        IndexingProgressListener progressListener
    ) {
        this(
            extractionModel,
            summaryModel,
            embeddingModel,
            storageProvider,
            snapshotPath,
            chunker,
            documentParsingOrchestrator,
            embeddingBatchSize,
            maxParallelInsert,
            chunkExtractParallelism,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            true,
            List.of(),
            List.of(),
            embeddingSemanticMergeEnabled,
            embeddingSemanticMergeThreshold,
            extractionRefinementOptions,
            progressListener
        );
    }

    public IndexingPipeline(
        ChatModel extractionModel,
        ChatModel summaryModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        Path snapshotPath,
        Chunker chunker,
        DocumentParsingOrchestrator documentParsingOrchestrator,
        int embeddingBatchSize,
        int maxParallelInsert,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        boolean graphExtractionEnabled,
        List<String> relationTypes,
        List<GraphExtractionExample> graphExtractionExamples,
        boolean embeddingSemanticMergeEnabled,
        double embeddingSemanticMergeThreshold,
        ExtractionRefinementOptions extractionRefinementOptions,
        IndexingProgressListener progressListener
    ) {
        this(
            extractionModel,
            summaryModel,
            embeddingModel,
            storageProvider,
            snapshotPath,
            chunker,
            documentParsingOrchestrator,
            embeddingBatchSize,
            maxParallelInsert,
            1,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            graphExtractionEnabled,
            relationTypes,
            graphExtractionExamples,
            embeddingSemanticMergeEnabled,
            embeddingSemanticMergeThreshold,
            extractionRefinementOptions,
            progressListener
        );
    }

    public IndexingPipeline(
        ChatModel chatModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        Path snapshotPath,
        Chunker chunker,
        DocumentParsingOrchestrator documentParsingOrchestrator,
        int embeddingBatchSize,
        int maxParallelInsert,
        int chunkExtractParallelism,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        boolean embeddingSemanticMergeEnabled,
        double embeddingSemanticMergeThreshold,
        ExtractionRefinementOptions extractionRefinementOptions
    ) {
        this(
            chatModel,
            chatModel,
            embeddingModel,
            storageProvider,
            snapshotPath,
            chunker,
            documentParsingOrchestrator,
            embeddingBatchSize,
            maxParallelInsert,
            chunkExtractParallelism,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            true,
            List.of(),
            List.of(),
            embeddingSemanticMergeEnabled,
            embeddingSemanticMergeThreshold,
            extractionRefinementOptions,
            IndexingProgressListener.noop()
        );
    }

    public IndexingPipeline(
        ChatModel extractionModel,
        ChatModel summaryModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        Path snapshotPath,
        Chunker chunker,
        DocumentParsingOrchestrator documentParsingOrchestrator,
        int embeddingBatchSize,
        int maxParallelInsert,
        int chunkExtractParallelism,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        boolean embeddingSemanticMergeEnabled,
        double embeddingSemanticMergeThreshold,
        ExtractionRefinementOptions extractionRefinementOptions
    ) {
        this(
            extractionModel,
            summaryModel,
            embeddingModel,
            storageProvider,
            snapshotPath,
            chunker,
            documentParsingOrchestrator,
            embeddingBatchSize,
            maxParallelInsert,
            chunkExtractParallelism,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            true,
            List.of(),
            List.of(),
            embeddingSemanticMergeEnabled,
            embeddingSemanticMergeThreshold,
            extractionRefinementOptions,
            IndexingProgressListener.noop()
        );
    }

    public IndexingPipeline(
        ChatModel extractionModel,
        ChatModel summaryModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        Path snapshotPath,
        Chunker chunker,
        DocumentParsingOrchestrator documentParsingOrchestrator,
        int embeddingBatchSize,
        int maxParallelInsert,
        int chunkExtractParallelism,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        boolean graphExtractionEnabled,
        List<String> relationTypes,
        List<GraphExtractionExample> graphExtractionExamples,
        boolean embeddingSemanticMergeEnabled,
        double embeddingSemanticMergeThreshold,
        ExtractionRefinementOptions extractionRefinementOptions,
        IndexingProgressListener progressListener
    ) {
        this(
            extractionModel,
            summaryModel,
            embeddingModel,
            storageProvider,
            snapshotPath,
            chunker,
            documentParsingOrchestrator,
            embeddingBatchSize,
            maxParallelInsert,
            chunkExtractParallelism,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            graphExtractionEnabled,
            relationTypes,
            graphExtractionExamples,
            embeddingSemanticMergeEnabled,
            embeddingSemanticMergeThreshold,
            extractionRefinementOptions,
            progressListener,
            null
        );
    }

    public IndexingPipeline(
        ChatModel extractionModel,
        ChatModel summaryModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        Path snapshotPath,
        Chunker chunker,
        DocumentParsingOrchestrator documentParsingOrchestrator,
        int embeddingBatchSize,
        int maxParallelInsert,
        int chunkExtractParallelism,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        boolean graphExtractionEnabled,
        List<String> relationTypes,
        List<GraphExtractionExample> graphExtractionExamples,
        boolean embeddingSemanticMergeEnabled,
        double embeddingSemanticMergeThreshold,
        ExtractionRefinementOptions extractionRefinementOptions,
        IndexingProgressListener progressListener,
        DescriptionSummarizer descriptionSummarizer
    ) {
        this(
            extractionModel,
            summaryModel,
            embeddingModel,
            storageProvider,
            snapshotPath,
            chunker,
            documentParsingOrchestrator,
            embeddingBatchSize,
            maxParallelInsert,
            chunkExtractParallelism,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            graphExtractionEnabled,
            relationTypes,
            graphExtractionExamples,
            embeddingSemanticMergeEnabled,
            embeddingSemanticMergeThreshold,
            extractionRefinementOptions,
            progressListener,
            descriptionSummarizer,
            SourceIdLimits.DEFAULT_MAX_SOURCE_IDS,
            SourceIdLimits.DEFAULT_MAX_SOURCE_IDS,
            SourceIdLimits.Method.KEEP
        );
    }

    public IndexingPipeline(
        ChatModel extractionModel,
        ChatModel summaryModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        Path snapshotPath,
        Chunker chunker,
        DocumentParsingOrchestrator documentParsingOrchestrator,
        int embeddingBatchSize,
        int maxParallelInsert,
        int chunkExtractParallelism,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        boolean graphExtractionEnabled,
        List<String> relationTypes,
        List<GraphExtractionExample> graphExtractionExamples,
        boolean embeddingSemanticMergeEnabled,
        double embeddingSemanticMergeThreshold,
        ExtractionRefinementOptions extractionRefinementOptions,
        IndexingProgressListener progressListener,
        DescriptionSummarizer descriptionSummarizer,
        int maxSourceIdsPerEntity,
        int maxSourceIdsPerRelation,
        SourceIdLimits.Method sourceIdsLimitMethod
    ) {
        this(
            extractionModel,
            summaryModel,
            embeddingModel,
            storageProvider,
            snapshotPath,
            chunker,
            documentParsingOrchestrator,
            embeddingBatchSize,
            maxParallelInsert,
            chunkExtractParallelism,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            graphExtractionEnabled,
            relationTypes,
            graphExtractionExamples,
            embeddingSemanticMergeEnabled,
            embeddingSemanticMergeThreshold,
            extractionRefinementOptions,
            progressListener,
            descriptionSummarizer,
            maxSourceIdsPerEntity,
            maxSourceIdsPerRelation,
            sourceIdsLimitMethod,
            FilePathLimits.DEFAULT_MAX_FILE_PATHS
        );
    }

    public IndexingPipeline(
        ChatModel extractionModel,
        ChatModel summaryModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        Path snapshotPath,
        Chunker chunker,
        DocumentParsingOrchestrator documentParsingOrchestrator,
        int embeddingBatchSize,
        int maxParallelInsert,
        int chunkExtractParallelism,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        boolean graphExtractionEnabled,
        List<String> relationTypes,
        List<GraphExtractionExample> graphExtractionExamples,
        boolean embeddingSemanticMergeEnabled,
        double embeddingSemanticMergeThreshold,
        ExtractionRefinementOptions extractionRefinementOptions,
        IndexingProgressListener progressListener,
        DescriptionSummarizer descriptionSummarizer,
        int maxSourceIdsPerEntity,
        int maxSourceIdsPerRelation,
        SourceIdLimits.Method sourceIdsLimitMethod,
        int maxFilePaths
    ) {
        this(
            extractionModel,
            summaryModel,
            embeddingModel,
            storageProvider,
            snapshotPath,
            chunker,
            documentParsingOrchestrator,
            embeddingBatchSize,
            maxParallelInsert,
            chunkExtractParallelism,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            graphExtractionEnabled,
            relationTypes,
            graphExtractionExamples,
            embeddingSemanticMergeEnabled,
            embeddingSemanticMergeThreshold,
            extractionRefinementOptions,
            progressListener,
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

    public IndexingPipeline(
        ChatModel extractionModel,
        ChatModel summaryModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        Path snapshotPath,
        Chunker chunker,
        DocumentParsingOrchestrator documentParsingOrchestrator,
        int embeddingBatchSize,
        int maxParallelInsert,
        int chunkExtractParallelism,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        boolean graphExtractionEnabled,
        List<String> relationTypes,
        List<GraphExtractionExample> graphExtractionExamples,
        boolean embeddingSemanticMergeEnabled,
        double embeddingSemanticMergeThreshold,
        ExtractionRefinementOptions extractionRefinementOptions,
        IndexingProgressListener progressListener,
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
            summaryModel,
            embeddingModel,
            storageProvider,
            snapshotPath,
            chunker,
            documentParsingOrchestrator,
            embeddingBatchSize,
            maxParallelInsert,
            chunkExtractParallelism,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            graphExtractionEnabled,
            relationTypes,
            graphExtractionExamples,
            embeddingSemanticMergeEnabled,
            embeddingSemanticMergeThreshold,
            extractionRefinementOptions,
            progressListener,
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

    public IndexingPipeline(
        ChatModel extractionModel,
        ChatModel summaryModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        Path snapshotPath,
        Chunker chunker,
        DocumentParsingOrchestrator documentParsingOrchestrator,
        int embeddingBatchSize,
        int maxParallelInsert,
        int chunkExtractParallelism,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        boolean graphExtractionEnabled,
        List<String> relationTypes,
        List<GraphExtractionExample> graphExtractionExamples,
        boolean embeddingSemanticMergeEnabled,
        double embeddingSemanticMergeThreshold,
        ExtractionRefinementOptions extractionRefinementOptions,
        IndexingProgressListener progressListener,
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
            summaryModel,
            embeddingModel,
            storageProvider,
            snapshotPath,
            chunker,
            documentParsingOrchestrator,
            embeddingBatchSize,
            maxParallelInsert,
            chunkExtractParallelism,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            graphExtractionEnabled,
            relationTypes,
            graphExtractionExamples,
            embeddingSemanticMergeEnabled,
            embeddingSemanticMergeThreshold,
            extractionRefinementOptions,
            progressListener,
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
    public IndexingPipeline(
        ChatModel extractionModel,
        ChatModel summaryModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        Path snapshotPath,
        Chunker chunker,
        DocumentParsingOrchestrator documentParsingOrchestrator,
        int embeddingBatchSize,
        int maxParallelInsert,
        int chunkExtractParallelism,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        boolean graphExtractionEnabled,
        List<String> relationTypes,
        List<GraphExtractionExample> graphExtractionExamples,
        boolean embeddingSemanticMergeEnabled,
        double embeddingSemanticMergeThreshold,
        ExtractionRefinementOptions extractionRefinementOptions,
        IndexingProgressListener progressListener,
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
            summaryModel,
            embeddingModel,
            storageProvider,
            snapshotPath,
            chunker,
            documentParsingOrchestrator,
            embeddingBatchSize,
            maxParallelInsert,
            chunkExtractParallelism,
            entityExtractMaxGleaning,
            maxExtractInputTokens,
            entityExtractionLanguage,
            entityTypes,
            graphExtractionEnabled,
            relationTypes,
            graphExtractionExamples,
            embeddingSemanticMergeEnabled,
            embeddingSemanticMergeThreshold,
            extractionRefinementOptions,
            progressListener,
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
     * Creates the pipeline bound to the workspace behind {@code storageProvider}. The workspace id
     * is required to persist temporal assertions and their predicate-edge projections; without it
     * the pipeline stays graph-only.
     */
    public IndexingPipeline(
        ChatModel extractionModel,
        ChatModel summaryModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        Path snapshotPath,
        Chunker chunker,
        DocumentParsingOrchestrator documentParsingOrchestrator,
        int embeddingBatchSize,
        int maxParallelInsert,
        int chunkExtractParallelism,
        int entityExtractMaxGleaning,
        int maxExtractInputTokens,
        String entityExtractionLanguage,
        List<String> entityTypes,
        boolean graphExtractionEnabled,
        List<String> relationTypes,
        List<GraphExtractionExample> graphExtractionExamples,
        boolean embeddingSemanticMergeEnabled,
        double embeddingSemanticMergeThreshold,
        ExtractionRefinementOptions extractionRefinementOptions,
        IndexingProgressListener progressListener,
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
        this.storageProvider = Objects.requireNonNull(storageProvider, "storageProvider");
        this.snapshotPath = snapshotPath;
        var effectiveEmbeddingBatchSize = embeddingBatchSize <= 0 ? Integer.MAX_VALUE : embeddingBatchSize;
        this.maxParallelInsert = Math.max(1, maxParallelInsert);
        this.chunkExtractParallelism = Math.max(1, chunkExtractParallelism);
        this.entityExtractMaxGleaning = Math.max(0, entityExtractMaxGleaning);
        this.maxExtractInputTokens = maxExtractInputTokens <= 0
            ? KnowledgeExtractor.DEFAULT_MAX_EXTRACT_INPUT_TOKENS
            : maxExtractInputTokens;
        this.entityExtractionLanguage = entityExtractionLanguage == null || entityExtractionLanguage.isBlank()
            ? KnowledgeExtractor.DEFAULT_LANGUAGE
            : entityExtractionLanguage.strip();
        this.entityTypes = entityTypes == null || entityTypes.isEmpty()
            ? KnowledgeExtractor.DEFAULT_ENTITY_TYPES
            : List.copyOf(entityTypes);
        this.graphExtractionEnabled = graphExtractionEnabled;
        this.relationTypes = relationTypes == null ? List.of() : List.copyOf(relationTypes);
        this.graphExtractionExamples = graphExtractionExamples == null ? List.of() : List.copyOf(graphExtractionExamples);
        this.extractionRefinementOptions = extractionRefinementOptions == null
            ? ExtractionRefinementOptions.disabled()
            : extractionRefinementOptions;
        this.embeddingBatcher = new EmbeddingBatcher(Objects.requireNonNull(embeddingModel, "embeddingModel"), effectiveEmbeddingBatchSize);
        var effectiveChunker = chunker == null
            ? new FixedWindowChunker(FixedWindowChunker.DEFAULT_WINDOW_SIZE, FixedWindowChunker.DEFAULT_OVERLAP)
            : chunker;
        this.documentIngestor = new DocumentIngestor(
            storageProvider,
            effectiveChunker,
            chunkPreparationStrategy(effectiveChunker, embeddingSemanticMergeEnabled, embeddingSemanticMergeThreshold),
            new ChunkingOrchestrator(embeddingModel, effectiveEmbeddingBatchSize)
        );
        this.summaryModel = Objects.requireNonNull(summaryModel, "summaryModel");
        this.descriptionSummarizer = descriptionSummarizer != null
            ? descriptionSummarizer
            : DescriptionSummarizer.forModel(this.summaryModel, this.entityExtractionLanguage);
        var attributeSchema = this.attributeProjectionOntology == null
            ? OntologyAttributeSchema.empty()
            : OntologyAttributeSchema.from(this.attributeProjectionOntology);
        this.knowledgeExtractor = new KnowledgeExtractor(
            Objects.requireNonNull(extractionModel, "extractionModel"),
            this.entityExtractMaxGleaning,
            this.maxExtractInputTokens,
            this.entityExtractionLanguage,
            this.entityTypes,
            this.relationTypes,
            this.graphExtractionExamples,
            this.extractionRefinementOptions.allowDeterministicAttributionFallback(),
            this.entityExtractMaxRecords,
            this.entityExtractMaxEntities,
            this.kgExtractionValidator,
            this.sectionContextEnabled,
            this.ontologyExtractionOverlay,
            attributeSchema
        );
        this.graphAssembler = new GraphAssembler();
        this.extractionRefinementPipeline = new ExtractionRefinementPipeline(
            this.extractionRefinementOptions,
            new DefaultExtractionGapDetector(),
            new DefaultRefinementWindowResolver(),
            (window, ignored) -> this.knowledgeExtractor.extractWindow(window),
            new DefaultAttributionResolver(this.extractionRefinementOptions.allowDeterministicAttributionFallback()),
            new DefaultExtractionMergePolicy()
        );
        this.documentParsingOrchestrator = documentParsingOrchestrator == null
            ? new DocumentParsingOrchestrator(new PlainTextParsingProvider())
            : documentParsingOrchestrator;
        this.progressListener = progressListener == null ? IndexingProgressListener.noop() : progressListener;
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

    /** The caps flag resolved from the storage provider; the deletion pipeline mirrors it. */
    boolean sourceIdsCapsEnabled() {
        return sourceIdsCapsEnabled;
    }

    public IndexingPipeline(
        ChatModel chatModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        Path snapshotPath
    ) {
        this(
            chatModel,
            chatModel,
            embeddingModel,
            storageProvider,
            snapshotPath
        );
    }

    public IndexingPipeline(
        ChatModel extractionModel,
        ChatModel summaryModel,
        EmbeddingModel embeddingModel,
        AtomicStorageProvider storageProvider,
        Path snapshotPath
    ) {
        this(
            extractionModel,
            summaryModel,
            embeddingModel,
            storageProvider,
            snapshotPath,
            null,
            null,
            Integer.MAX_VALUE,
            1,
            1,
            KnowledgeExtractor.DEFAULT_ENTITY_EXTRACT_MAX_GLEANING,
            KnowledgeExtractor.DEFAULT_MAX_EXTRACT_INPUT_TOKENS,
            KnowledgeExtractor.DEFAULT_LANGUAGE,
            KnowledgeExtractor.DEFAULT_ENTITY_TYPES,
            false,
            0.80d,
            ExtractionRefinementOptions.disabled()
        );
    }

    public void ingest(List<Document> documents) {
        var sources = List.copyOf(Objects.requireNonNull(documents, "documents"));
        if (sources.size() <= 1 || maxParallelInsert <= 1) {
            for (var document : sources) {
                ingestSequentially(document);
            }
            return;
        }
        ingestConcurrently(sources);
    }

    private void ingestPreChunked(List<PreChunkedDocument> documents) {
        var sources = List.copyOf(Objects.requireNonNull(documents, "documents"));
        if (sources.size() <= 1 || maxParallelInsert <= 1) {
            for (var document : sources) {
                ingestPreChunkedSequentially(document);
            }
            return;
        }
        ingestPreChunkedConcurrently(sources);
    }

    public void ingestPreChunkedChunks(List<PreChunkedChunk> chunks) {
        var request = PreChunkedIngestRequest.ofChunks(chunks);
        ingestPreChunked(toPreChunkedDocuments(request.chunks()));
    }

    public void ingestSources(List<RawDocumentSource> sources, io.github.lightrag.api.DocumentIngestOptions options) {
        var rawSources = List.copyOf(Objects.requireNonNull(sources, "sources"));
        var resolvedOptions = Objects.requireNonNull(options, "options");
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.PARSING, "parsing source documents");
        for (var source : rawSources) {
            saveStatus(pendingStatus(source.sourceId()));
        }
        var parsedDocuments = new java.util.ArrayList<ParsedDocument>(rawSources.size());
        for (int index = 0; index < rawSources.size(); index++) {
            var source = rawSources.get(index);
            try {
                parsedDocuments.add(documentParsingOrchestrator.parse(source, resolvedOptions));
            } catch (RuntimeException | Error failure) {
                saveFailureStatus(source.sourceId(), failure);
                markPendingRawSourcesFailed(rawSources.subList(0, index), "document parsing aborted because another document failed");
                markPendingRawSourcesFailed(
                    rawSources.subList(index + 1, rawSources.size()),
                    "document parsing aborted because another document failed"
                );
                persistSnapshotIfConfigured();
                throw failure;
            }
        }
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.PARSING, "parsed %d source documents".formatted(parsedDocuments.size()));
        if (parsedDocuments.size() <= 1 || maxParallelInsert <= 1) {
            for (var parsed : parsedDocuments) {
                ingestParsedSequentially(parsed, resolvedOptions);
            }
            return;
        }
        ingestParsedConcurrently(parsedDocuments, resolvedOptions);
    }

    private void ingestSequentially(Document document) {
        var source = Objects.requireNonNull(document, "document");
        saveStatus(pendingStatus(source.id()));
        try {
            commitComputedIngest(computeDocument(source));
            persistSnapshotIfConfigured();
        } catch (RuntimeException | Error failure) {
            markDocumentFailed(source.id(), failure);
            persistSnapshotIfConfigured();
            throw failure;
        }
    }

    private void ingestParsedSequentially(ParsedDocument parsedDocument, io.github.lightrag.api.DocumentIngestOptions options) {
        var source = Objects.requireNonNull(parsedDocument, "parsedDocument");
        saveStatus(pendingStatus(source.documentId()));
        try {
            commitComputedIngest(computeDocument(source, options));
            persistSnapshotIfConfigured();
        } catch (RuntimeException | Error failure) {
            markDocumentFailed(source.documentId(), failure);
            persistSnapshotIfConfigured();
            throw failure;
        }
    }

    private void ingestPreChunkedSequentially(PreChunkedDocument document) {
        var source = Objects.requireNonNull(document, "document");
        saveStatus(pendingStatus(source.documentId()));
        try {
            commitComputedIngest(computeDocument(source), true);
            persistSnapshotIfConfigured();
        } catch (RuntimeException | Error failure) {
            markPreChunkedDocumentFailed(source, failure);
            persistSnapshotIfConfigured();
            throw failure;
        }
    }

    private void ingestConcurrently(List<Document> documents) {
        ExecutorService executor = Executors.newFixedThreadPool(Math.min(maxParallelInsert, documents.size()));
        var completionService = new ExecutorCompletionService<ComputedIngest>(executor);
        var pendingTasks = new LinkedHashMap<Future<ComputedIngest>, Document>();
        try {
            for (var document : documents) {
                saveStatus(pendingStatus(document.id()));
                pendingTasks.put(completionService.submit(() -> computeDocument(document)), document);
            }
            while (!pendingTasks.isEmpty()) {
                var completed = completionService.take();
                var source = pendingTasks.remove(completed);
                try {
                    commitComputedIngest(completed.get());
                    persistSnapshotIfConfigured();
                } catch (ExecutionException exception) {
                    cancelPending(pendingTasks.keySet());
                    markDocumentFailed(source.id(), exception.getCause());
                    drainWorkersThen(executor, () -> markPendingDocumentsFailed(
                        pendingTasks.values(),
                        "ingest aborted because another document failed"
                    ));
                    persistSnapshotIfConfigured();
                    rethrowTaskFailure(exception.getCause());
                } catch (RuntimeException | Error failure) {
                    cancelPending(pendingTasks.keySet());
                    markDocumentFailed(source.id(), failure);
                    drainWorkersThen(executor, () -> markPendingDocumentsFailed(
                        pendingTasks.values(),
                        "ingest aborted because another document failed"
                    ));
                    persistSnapshotIfConfigured();
                    throw failure;
                }
            }
        } catch (InterruptedException exception) {
            cancelPending(pendingTasks.keySet());
            Thread.currentThread().interrupt();
            markPendingDocumentsFailed(pendingTasks.values(), "document ingest interrupted");
            persistSnapshotIfConfigured();
            throw new RuntimeException("document ingest interrupted", exception);
        } finally {
            shutdownExecutor(executor);
        }
    }

    private void ingestParsedConcurrently(
        List<ParsedDocument> parsedDocuments,
        io.github.lightrag.api.DocumentIngestOptions options
    ) {
        ExecutorService executor = Executors.newFixedThreadPool(Math.min(maxParallelInsert, parsedDocuments.size()));
        var completionService = new ExecutorCompletionService<ComputedIngest>(executor);
        var pendingTasks = new LinkedHashMap<Future<ComputedIngest>, ParsedDocument>();
        try {
            for (var parsed : parsedDocuments) {
                saveStatus(pendingStatus(parsed.documentId()));
                pendingTasks.put(completionService.submit(() -> computeDocument(parsed, options)), parsed);
            }
            while (!pendingTasks.isEmpty()) {
                var completed = completionService.take();
                var source = pendingTasks.remove(completed);
                try {
                    commitComputedIngest(completed.get());
                    persistSnapshotIfConfigured();
                } catch (ExecutionException exception) {
                    cancelPending(pendingTasks.keySet());
                    markDocumentFailed(source.documentId(), exception.getCause());
                    drainWorkersThen(executor, () -> markPendingParsedDocumentsFailed(
                        pendingTasks.values(),
                        "ingest aborted because another document failed"
                    ));
                    persistSnapshotIfConfigured();
                    rethrowTaskFailure(exception.getCause());
                } catch (RuntimeException | Error failure) {
                    cancelPending(pendingTasks.keySet());
                    markDocumentFailed(source.documentId(), failure);
                    drainWorkersThen(executor, () -> markPendingParsedDocumentsFailed(
                        pendingTasks.values(),
                        "ingest aborted because another document failed"
                    ));
                    persistSnapshotIfConfigured();
                    throw failure;
                }
            }
        } catch (InterruptedException exception) {
            cancelPending(pendingTasks.keySet());
            Thread.currentThread().interrupt();
            markPendingParsedDocumentsFailed(pendingTasks.values(), "document ingest interrupted");
            persistSnapshotIfConfigured();
            throw new RuntimeException("document ingest interrupted", exception);
        } finally {
            shutdownExecutor(executor);
        }
    }

    private void ingestPreChunkedConcurrently(List<PreChunkedDocument> documents) {
        ExecutorService executor = Executors.newFixedThreadPool(Math.min(maxParallelInsert, documents.size()));
        var completionService = new ExecutorCompletionService<ComputedIngest>(executor);
        var pendingTasks = new LinkedHashMap<Future<ComputedIngest>, PreChunkedDocument>();
        try {
            for (var document : documents) {
                saveStatus(pendingStatus(document.documentId()));
                pendingTasks.put(completionService.submit(() -> computeDocument(document)), document);
            }
            while (!pendingTasks.isEmpty()) {
                var completed = completionService.take();
                var source = pendingTasks.remove(completed);
                try {
                    commitComputedIngest(completed.get(), true);
                    persistSnapshotIfConfigured();
                } catch (ExecutionException exception) {
                    cancelPending(pendingTasks.keySet());
                    markPreChunkedDocumentFailed(source, exception.getCause());
                    drainWorkersThen(executor, () -> markPendingPreChunkedDocumentsFailed(
                        pendingTasks.values(),
                        "ingest aborted because another document failed"
                    ));
                    persistSnapshotIfConfigured();
                    rethrowTaskFailure(exception.getCause());
                } catch (RuntimeException | Error failure) {
                    cancelPending(pendingTasks.keySet());
                    markPreChunkedDocumentFailed(source, failure);
                    drainWorkersThen(executor, () -> markPendingPreChunkedDocumentsFailed(
                        pendingTasks.values(),
                        "ingest aborted because another document failed"
                    ));
                    persistSnapshotIfConfigured();
                    throw failure;
                }
            }
        } catch (InterruptedException exception) {
            cancelPending(pendingTasks.keySet());
            Thread.currentThread().interrupt();
            markPendingPreChunkedDocumentsFailed(pendingTasks.values(), "document ingest interrupted");
            persistSnapshotIfConfigured();
            throw new RuntimeException("document ingest interrupted", exception);
        } finally {
            shutdownExecutor(executor);
        }
    }

    private void markPendingDocumentsFailed(Collection<Document> documents, String errorMessage) {
        for (var document : documents) {
            markDocumentFailed(document.id(), errorMessage);
        }
    }

    private void markPendingParsedDocumentsFailed(Collection<ParsedDocument> documents, String errorMessage) {
        for (var document : documents) {
            markDocumentFailed(document.documentId(), errorMessage);
        }
    }

    private void markPendingRawSourcesFailed(Collection<RawDocumentSource> sources, String errorMessage) {
        for (var source : sources) {
            markDocumentFailed(source.sourceId(), errorMessage);
        }
    }

    private List<PreChunkedDocument> toPreChunkedDocuments(List<PreChunkedChunk> chunks) {
        var grouped = new LinkedHashMap<String, DocumentChunks>();
        for (var item : chunks) {
            var source = Objects.requireNonNull(item, "chunk");
            var group = grouped.computeIfAbsent(source.documentId(), documentId -> new DocumentChunks(
                source.documentId(),
                source.title(),
                source.documentMetadata()
            ));
            group.add(source);
        }
        var documents = new ArrayList<PreChunkedDocument>(grouped.size());
        for (var group : grouped.values()) {
            documents.add(group.toDocument());
        }
        return List.copyOf(documents);
    }

    private void markPendingPreChunkedDocumentsFailed(Collection<PreChunkedDocument> documents, String errorMessage) {
        for (var document : documents) {
            markPreChunkedDocumentFailed(document, errorMessage);
        }
    }

    private ComputedIngest computeDocument(Document document) {
        var source = Objects.requireNonNull(document, "document");
        progressListener.onDocumentStarted(source.id(), "document processing started");
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.CHUNKING, "chunking document " + source.id());
        var prepared = documentIngestor.prepare(List.of(source));
        persistBaseDocumentState(source.id(), prepared);
        progressListener.onDocumentChunked(
            source.id(),
            prepared.chunks().size(),
            "chunked %d chunks for %s".formatted(prepared.chunks().size(), source.id())
        );
        progressListener.onStageSucceeded(
            io.github.lightrag.api.TaskStage.CHUNKING,
            "chunked %d chunks for %s".formatted(prepared.chunks().size(), source.id())
        );
        var chunks = prepared.chunks();
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.VECTOR_INDEXING, "embedding chunks for " + source.id());
        var chunkVectors = chunkVectors(chunks);
        persistChunkVectorState(chunks, chunkVectors);
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.VECTOR_INDEXING, "embedded chunk vectors for " + source.id());
        if (!graphExtractionEnabled || skipKnowledgeGraph(source.metadata())) {
            return withoutKnowledgeGraph(source, prepared, chunkVectors);
        }
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.GRAPH_ASSEMBLY, "assembling graph for " + source.id());
        var refinedExtractions = refineExtractions(chunks);
        var graph = graphAssembler.assemble(refinedExtractions);
        var chunkGraphKeys = chunkGraphKeys(refinedExtractions);
        persistExtractionSnapshotState(source.id(), prepared, refinedExtractions, graph, chunkGraphKeys);
        progressListener.onDocumentGraphReady(
            source.id(),
            graph.entities().size(),
            graph.relations().size(),
            "persisted graph snapshots for " + source.id()
        );
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.GRAPH_ASSEMBLY, "persisted graph snapshots for " + source.id());
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.VECTOR_INDEXING, "embedding graph vectors for " + source.id());
        var graphVectors = graphVectors(graph);
        progressListener.onDocumentVectorsReady(
            source.id(),
            chunkVectors.size(),
            graphVectors.entityVectors().size(),
            graphVectors.relationVectors().size(),
            "embedded document vectors for " + source.id()
        );
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.VECTOR_INDEXING, "embedded graph vectors for " + source.id());
        return new ComputedIngest(
            source,
            prepared,
            refinedExtractions,
            chunkVectors,
            graph,
            graphVectors.entityVectors(),
            graphVectors.relationVectors(),
            chunkGraphKeys
        );
    }

    private ComputedIngest computeDocument(
        ParsedDocument parsedDocument,
        io.github.lightrag.api.DocumentIngestOptions options
    ) {
        var source = Objects.requireNonNull(parsedDocument, "parsedDocument");
        progressListener.onDocumentStarted(source.documentId(), "document processing started");
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.CHUNKING, "chunking document " + source.documentId());
        var prepared = documentIngestor.prepareParsed(source, Objects.requireNonNull(options, "options"));
        persistBaseDocumentState(source.documentId(), prepared);
        progressListener.onDocumentChunked(
            source.documentId(),
            prepared.chunks().size(),
            "chunked %d chunks for %s".formatted(prepared.chunks().size(), source.documentId())
        );
        progressListener.onStageSucceeded(
            io.github.lightrag.api.TaskStage.CHUNKING,
            "chunked %d chunks for %s".formatted(prepared.chunks().size(), source.documentId())
        );
        var chunks = prepared.chunks();
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.VECTOR_INDEXING, "embedding chunks for " + source.documentId());
        var chunkVectors = chunkVectors(chunks);
        persistChunkVectorState(chunks, chunkVectors);
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.VECTOR_INDEXING, "embedded chunk vectors for " + source.documentId());
        if (!graphExtractionEnabled || options.processOptions().skipKnowledgeGraph()) {
            return withoutKnowledgeGraph(toDocument(source), prepared, chunkVectors);
        }
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.GRAPH_ASSEMBLY, "assembling graph for " + source.documentId());
        var refinedExtractions = refineExtractions(chunks);
        var graph = graphAssembler.assemble(refinedExtractions);
        var chunkGraphKeys = chunkGraphKeys(refinedExtractions);
        persistExtractionSnapshotState(source.documentId(), prepared, refinedExtractions, graph, chunkGraphKeys);
        progressListener.onDocumentGraphReady(
            source.documentId(),
            graph.entities().size(),
            graph.relations().size(),
            "persisted graph snapshots for " + source.documentId()
        );
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.GRAPH_ASSEMBLY, "persisted graph snapshots for " + source.documentId());
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.VECTOR_INDEXING, "embedding graph vectors for " + source.documentId());
        var graphVectors = graphVectors(graph);
        progressListener.onDocumentVectorsReady(
            source.documentId(),
            chunkVectors.size(),
            graphVectors.entityVectors().size(),
            graphVectors.relationVectors().size(),
            "embedded document vectors for " + source.documentId()
        );
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.VECTOR_INDEXING, "embedded graph vectors for " + source.documentId());
        return new ComputedIngest(
            toDocument(source),
            prepared,
            refinedExtractions,
            chunkVectors,
            graph,
            graphVectors.entityVectors(),
            graphVectors.relationVectors(),
            chunkGraphKeys
        );
    }

    private ComputedIngest computeDocument(PreChunkedDocument preChunkedDocument) {
        var source = Objects.requireNonNull(preChunkedDocument, "preChunkedDocument");
        progressListener.onDocumentStarted(source.documentId(), "document processing started");
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.CHUNKING, "accepting pre-chunked document " + source.documentId());
        var prepared = documentIngestor.preparePreChunked(List.of(source));
        progressListener.onDocumentChunked(
            source.documentId(),
            prepared.chunks().size(),
            "accepted %d pre-chunked chunks for %s".formatted(prepared.chunks().size(), source.documentId())
        );
        progressListener.onStageSucceeded(
            io.github.lightrag.api.TaskStage.CHUNKING,
            "accepted %d pre-chunked chunks for %s".formatted(prepared.chunks().size(), source.documentId())
        );
        var chunks = prepared.chunks();
        publishPendingChunkTasks(source.documentId(), chunks);
        persistBaseDocumentState(source.documentId(), prepared);
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.VECTOR_INDEXING, "embedding chunks for " + source.documentId());
        var chunkVectors = chunkVectors(chunks);
        persistChunkVectorState(chunks, chunkVectors);
        for (var chunk : chunks) {
            progressListener.onChunkVectorsReady(
                source.documentId(),
                chunk.id(),
                1,
                "embedded chunk vector for " + chunk.id()
            );
        }
        if (!graphExtractionEnabled || skipKnowledgeGraph(source.metadata())) {
            return withoutKnowledgeGraph(
                new Document(source.documentId(), source.title(), "", source.metadata()),
                prepared,
                chunkVectors
            );
        }
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.VECTOR_INDEXING, "embedded chunk vectors for " + source.documentId());
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.GRAPH_ASSEMBLY, "assembling graph for " + source.documentId());
        var refinedExtractions = refineExtractions(chunks, true);
        var graph = graphAssembler.assemble(refinedExtractions);
        var chunkGraphKeys = chunkGraphKeys(refinedExtractions);
        persistExtractionSnapshotState(source.documentId(), prepared, refinedExtractions, graph, chunkGraphKeys);
        progressListener.onDocumentGraphReady(
            source.documentId(),
            graph.entities().size(),
            graph.relations().size(),
            "persisted graph snapshots for " + source.documentId()
        );
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.GRAPH_ASSEMBLY, "persisted graph snapshots for " + source.documentId());
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.VECTOR_INDEXING, "embedding graph vectors for " + source.documentId());
        var graphVectors = graphVectors(graph);
        progressListener.onDocumentVectorsReady(
            source.documentId(),
            chunkVectors.size(),
            graphVectors.entityVectors().size(),
            graphVectors.relationVectors().size(),
            "embedded document vectors for " + source.documentId()
        );
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.VECTOR_INDEXING, "embedded graph vectors for " + source.documentId());
        return new ComputedIngest(
            new Document(source.documentId(), source.title(), "", source.metadata()),
            prepared,
            refinedExtractions,
            chunkVectors,
            graph,
            graphVectors.entityVectors(),
            graphVectors.relationVectors(),
            chunkGraphKeys
        );
    }

    private void publishPendingChunkTasks(String documentId, List<io.github.lightrag.types.Chunk> chunks) {
        for (var chunk : chunks) {
            progressListener.onChunkPending(
                documentId,
                chunk.id(),
                io.github.lightrag.api.TaskEventScope.VECTOR,
                "chunk vector pending for " + chunk.id()
            );
            progressListener.onChunkPending(
                documentId,
                chunk.id(),
                io.github.lightrag.api.TaskEventScope.GRAPH,
                "chunk graph pending for " + chunk.id()
            );
        }
    }

    private List<GraphAssembler.ChunkExtraction> refineExtractions(List<io.github.lightrag.types.Chunk> chunks) {
        return refineExtractions(chunks, false);
    }

    private List<GraphAssembler.ChunkExtraction> refineExtractions(List<io.github.lightrag.types.Chunk> chunks, boolean publishChunkEvents) {
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.PRIMARY_EXTRACTION, "extracting entities and relations");
        log.info(
            "chunk_extract_event=stage_start mode={} chunkCount={} parallelism={}",
            chunkExtractParallelism <= 1 || chunks.size() <= 1 ? "SEQUENTIAL" : "CONCURRENT",
            chunks.size(),
            Math.min(chunkExtractParallelism, Math.max(1, chunks.size()))
        );
        var primaryExtractions = chunkExtractParallelism <= 1 || chunks.size() <= 1
            ? extractPrimarySequentially(chunks, publishChunkEvents)
            : extractPrimaryConcurrently(chunks, publishChunkEvents);
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.PRIMARY_EXTRACTION, "primary extraction completed");
        List<GraphAssembler.ChunkExtraction> refined;
        if (!extractionRefinementOptions.enabled()) {
            progressListener.onStageSkipped(io.github.lightrag.api.TaskStage.REFINEMENT_EXTRACTION, "contextual refinement disabled");
            refined = extractionRefinementPipeline.refine(primaryExtractions);
        } else {
            progressListener.onStageStarted(io.github.lightrag.api.TaskStage.REFINEMENT_EXTRACTION, "running contextual refinement");
            refined = extractionRefinementPipeline.refine(primaryExtractions);
            progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.REFINEMENT_EXTRACTION, "contextual refinement completed");
        }
        refined = validateRefinedExtractions(refined, chunks);
        if (publishChunkEvents) {
            var chunksById = chunks.stream().collect(java.util.stream.Collectors.toMap(
                io.github.lightrag.types.Chunk::id,
                java.util.function.Function.identity(),
                (left, right) -> left,
                LinkedHashMap::new
            ));
            for (var extraction : refined) {
                var chunk = chunksById.get(extraction.chunkId());
                progressListener.onChunkGraphReady(
                    chunk == null ? null : chunk.documentId(),
                    extraction.chunkId(),
                    extraction.extraction().entities().size(),
                    extraction.extraction().relations().size(),
                    "chunk graph ready for " + extraction.chunkId()
                );
            }
        }
        return refined;
    }

    private List<GraphAssembler.ChunkExtraction> validateRefinedExtractions(
        List<GraphAssembler.ChunkExtraction> refined,
        List<io.github.lightrag.types.Chunk> chunks
    ) {
        if (kgExtractionValidator == null) {
            return refined;
        }
        var textByChunkId = chunks.stream()
            .collect(java.util.stream.Collectors.toMap(
                io.github.lightrag.types.Chunk::id,
                io.github.lightrag.types.Chunk::text,
                (left, right) -> left,
                java.util.LinkedHashMap::new
            ));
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
        return List.copyOf(validated);
    }

    private List<PrimaryChunkExtraction> extractPrimarySequentially(List<io.github.lightrag.types.Chunk> chunks, boolean publishChunkEvents) {
        return chunks.stream()
            .map(chunk -> {
                var extraction = extractChunkWithDiagnostics(chunk, publishChunkEvents);
                return new PrimaryChunkExtraction(chunk, extraction.extraction(), extraction.cacheIds());
            })
            .toList();
    }

    private List<PrimaryChunkExtraction> extractPrimaryConcurrently(List<io.github.lightrag.types.Chunk> chunks, boolean publishChunkEvents) {
        ExecutorService executor = Executors.newFixedThreadPool(Math.min(chunkExtractParallelism, chunks.size()));
        var completionService = new ExecutorCompletionService<IndexedPrimaryExtraction>(executor);
        var pendingTasks = new LinkedHashMap<Future<IndexedPrimaryExtraction>, Integer>();
        try {
            var results = new PrimaryChunkExtraction[chunks.size()];
            for (int index = 0; index < chunks.size(); index++) {
                final int taskIndex = index;
                var chunk = chunks.get(index);
                pendingTasks.put(
                    completionService.submit(() -> new IndexedPrimaryExtraction(
                        taskIndex,
                        primaryChunkExtraction(chunk, publishChunkEvents)
                    )),
                    taskIndex
                );
            }
            while (!pendingTasks.isEmpty()) {
                var completed = completionService.take();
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
        } finally {
            shutdownExecutor(executor);
        }
    }

    private PrimaryChunkExtraction primaryChunkExtraction(io.github.lightrag.types.Chunk chunk, boolean publishChunkEvents) {
        var extraction = extractChunkWithDiagnostics(chunk, publishChunkEvents);
        return new PrimaryChunkExtraction(chunk, extraction.extraction(), extraction.cacheIds());
    }

    private KnowledgeExtractor.ExtractionRun extractChunkWithDiagnostics(
        io.github.lightrag.types.Chunk chunk,
        boolean publishChunkEvents
    ) {
        logChunkExtractionStarted(chunk);
        long startedAtNanos = System.nanoTime();
        if (publishChunkEvents) {
            progressListener.onChunkStarted(chunk.documentId(), chunk.id(), "chunk processing started");
        }
        try {
            var extraction = knowledgeExtractor.extractWithCacheIds(chunk);
            if (publishChunkEvents) {
                progressListener.onChunkPrimaryExtracted(
                    chunk.documentId(),
                    chunk.id(),
                    extraction.extraction().entities().size(),
                    extraction.extraction().relations().size(),
                    "chunk primary extraction ready for " + chunk.id()
                );
            }
            return extraction;
        } finally {
            logChunkExtractionFinished(chunk, startedAtNanos);
        }
    }

    private void logChunkExtractionStarted(io.github.lightrag.types.Chunk chunk) {
        log.info(
            "chunk_extract_event=start chunkId={} documentId={} thread={}",
            chunk == null ? null : chunk.id(),
            chunk == null ? null : chunk.documentId(),
            Thread.currentThread().getName()
        );
    }

    private void logChunkExtractionFinished(io.github.lightrag.types.Chunk chunk, long startedAtNanos) {
        log.info(
            "chunk_extract_event=finish chunkId={} documentId={} thread={} elapsedMs={}",
            chunk == null ? null : chunk.id(),
            chunk == null ? null : chunk.documentId(),
            Thread.currentThread().getName(),
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos)
        );
    }

    private static void cancelPending(Collection<? extends Future<?>> futures) {
        for (var future : futures) {
            future.cancel(true);
        }
    }

    // Cancelled workers may still persist progress after an abort, so terminal statuses are only
    // written once the pool drained; otherwise a sibling can end up stuck in PROCESSING.
    private static void drainWorkersThen(ExecutorService executor, Runnable afterDrain) {
        shutdownExecutor(executor);
        afterDrain.run();
    }

    private static void shutdownExecutor(ExecutorService executor) {
        executor.shutdownNow();
        try {
            executor.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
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
        throw new IllegalStateException("document ingest failed", failure);
    }

    private ComputedIngest withoutKnowledgeGraph(
        Document source,
        DocumentIngestor.PreparedIngest prepared,
        List<VectorStore.VectorRecord> chunkVectors
    ) {
        var emptyExtractions = List.<GraphAssembler.ChunkExtraction>of();
        var emptyGraph = new GraphAssembler.Graph(List.of(), List.of());
        persistExtractionSnapshotState(source.id(), prepared, emptyExtractions, emptyGraph, Map.of());
        progressListener.onDocumentGraphReady(source.id(), 0, 0, "knowledge graph skipped for " + source.id());
        return new ComputedIngest(
            source,
            prepared,
            emptyExtractions,
            chunkVectors,
            emptyGraph,
            List.of(),
            List.of(),
            Map.of()
        );
    }

    private static boolean skipKnowledgeGraph(Map<String, String> metadata) {
        var processOptions = metadata.get(io.github.lightrag.api.DocumentIngestOptions.METADATA_PROCESS_OPTIONS);
        return processOptions != null && processOptions.indexOf('!') >= 0;
    }

    private void commitComputedIngest(ComputedIngest computed) {
        commitComputedIngest(computed, false);
    }

    private void commitComputedIngest(ComputedIngest computed, boolean publishChunkEvents) {
        progressListener.onStageStarted(io.github.lightrag.api.TaskStage.COMMITTING, "materializing graph and final vectors");
        synchronized (storageMutationMonitor) {
            storageProvider.writeAtomically(storage -> {
                saveChunkLlmCacheMetadata(computed.prepared().chunks(), computed.extractions(), storage.chunkStore());
                saveGraph(computed.graph(), storage);
                var spaceSample = computed.entityVectors().isEmpty() ? computed.relationVectors() : computed.entityVectors();
                EmbeddingSpaceGuard.verifyOrRecord(storage, embeddingBatcher.cacheIdentity(), spaceSample);
                GraphVectorIndexer.saveEntityVectors(computed.graph().entities(), computed.entityVectors(), storage.vectorStore());
                GraphVectorIndexer.saveRelationVectors(computed.graph().relations(), computed.relationVectors(), storage.vectorStore());
                finalizeDocumentGraphState(computed, storage);
                storage.documentStatusStore().save(processedStatus(computed));
                return null;
            });
        }
        progressListener.onStageSucceeded(io.github.lightrag.api.TaskStage.COMMITTING, "materialized graph and committed final state");
        if (assertionIngestWriter != null) {
            assertionIngestWriter.write(
                computed.source().id(), computed.graph(), computed.extractions()
            );
        }
        if (publishChunkEvents) {
            for (var chunk : computed.prepared().chunks()) {
                progressListener.onChunkSucceeded(
                    computed.source().id(),
                    chunk.id(),
                    "chunk committed"
                );
            }
        }
        progressListener.onDocumentCommitted(computed.source().id(), "document committed");
    }

    private void saveFailureStatus(String documentId, Throwable failure) {
        markDocumentFailed(documentId, failure == null ? null : failure.getMessage());
    }

    private void markDocumentFailed(String documentId, Throwable failure) {
        markDocumentFailed(documentId, failure == null ? null : failure.getMessage());
    }

    private void markDocumentFailed(String documentId, String errorMessage) {
        saveStatus(failedStatus(documentId, errorMessage));
        progressListener.onDocumentFailed(documentId, errorMessage);
    }

    private void markPreChunkedDocumentFailed(PreChunkedDocument document, Throwable failure) {
        markPreChunkedDocumentFailed(document, failure == null ? null : failure.getMessage());
    }

    private void markPreChunkedDocumentFailed(PreChunkedDocument document, String errorMessage) {
        var source = Objects.requireNonNull(document, "document");
        saveStatus(failedStatus(source.documentId(), errorMessage, statusMetadata(source.chunks())));
        progressListener.onDocumentFailed(source.documentId(), errorMessage);
        for (var chunk : source.chunks()) {
            progressListener.onChunkFailed(source.documentId(), chunk.id(), errorMessage);
        }
    }

    private void saveStatus(DocumentStatusStore.StatusRecord statusRecord) {
        synchronized (storageMutationMonitor) {
            storageProvider.writeAtomically(storage -> {
                storage.documentStatusStore().save(statusRecord);
                return null;
            });
        }
    }

    private void persistBaseDocumentState(String documentId, DocumentIngestor.PreparedIngest prepared) {
        synchronized (storageMutationMonitor) {
            storageProvider.writeAtomically(storage -> {
                documentIngestor.persist(prepared, storage);
                storage.documentStatusStore().save(processingStatus(documentId, prepared.chunks()));
                return null;
            });
        }
    }

    private void persistChunkVectorState(
        List<io.github.lightrag.types.Chunk> chunks,
        List<VectorStore.VectorRecord> chunkVectors
    ) {
        synchronized (storageMutationMonitor) {
            storageProvider.writeAtomically(storage -> {
                EmbeddingSpaceGuard.verifyOrRecord(storage, embeddingBatcher.cacheIdentity(), chunkVectors);
                GraphVectorIndexer.saveChunkVectors(chunks, chunkVectors, storage.vectorStore());
                return null;
            });
        }
    }

    private boolean vectorWritesDisabled() {
        return storageProvider.vectorStore() instanceof NoopVectorStore;
    }

    // Package-private so attribute-conservation tests can drive the real save boundary.
    void saveGraph(GraphAssembler.Graph graph, AtomicStorageProvider.AtomicStorageView storage) {
        long startedAtNanos = System.nanoTime();
        var graphStore = storage.graphStore();
        var entities = graph.entities();
        var relations = graph.relations();
        if (!entities.isEmpty()) {
            var existingEntitiesById = new LinkedHashMap<String, GraphStore.EntityRecord>();
            for (var entity : graphStore.loadEntities(distinctIds(entities.stream().map(Entity::id).toList()))) {
                existingEntitiesById.put(entity.id(), entity);
            }
            // All entity merge/vote branches converge here: project once, right before persistence.
            graphStore.saveEntities(projectEntityRecords(
                mergeEntitiesByKey(entities, graph.entityTypeCounts(), existingEntitiesById)
            ));
        }

        if (!relations.isEmpty()) {
            var existingRelationsById = new LinkedHashMap<String, GraphStore.RelationRecord>();
            for (var relation : graphStore.loadRelations(distinctIds(relations.stream().map(Relation::id).toList()))) {
                existingRelationsById.put(relation.id(), relation);
            }
            // All relation merge branches (new/existing/merged/early-return) converge here.
            graphStore.saveRelations(projectRelationRecords(
                mergeRelationsByKey(relations, existingRelationsById)
            ));
        }
        if (log.isDebugEnabled()) {
            log.debug(
                "Persisted graph batch with {} entities and {} relations using mergeParallelism={} in {} ms",
                entities.size(),
                relations.size(),
                graphMergeParallelism(Math.max(entities.size(), relations.size())),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos)
            );
        }
    }

    /**
     * Final, once-per-record attribute projection for entities. Runs after every
     * merge and type-vote branch, immediately before persistence: with no ontology
     * the attributes pass through unchanged, and with an ontology the declared keys
     * of the final type are kept while undeclared keys are dropped.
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
     * Final, once-per-record attribute projection for relations. Runs after the
     * final relation merge and immediately before persistence; keywords are the
     * final relation keyword list, so a re-voted keyword set re-projects.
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

    private List<GraphStore.EntityRecord> mergeEntitiesByKey(
        List<Entity> entities,
        Map<String, Map<String, Integer>> entityTypeCountsByEntityId,
        Map<String, GraphStore.EntityRecord> existingEntitiesById
    ) {
        var grouped = new LinkedHashMap<String, List<Entity>>();
        for (var entity : entities) {
            grouped.computeIfAbsent(entity.id(), ignored -> new ArrayList<>()).add(entity);
        }
        return mergeGroupedConcurrently(
            grouped,
            (id, group) -> mergeEntityGroup(
                existingEntitiesById.get(id),
                group,
                entityTypeCountsByEntityId.getOrDefault(id, Map.of())
            )
        );
    }

    private List<GraphStore.RelationRecord> mergeRelationsByKey(
        List<Relation> relations,
        Map<String, GraphStore.RelationRecord> existingRelationsById
    ) {
        var grouped = new LinkedHashMap<String, List<Relation>>();
        for (var relation : relations) {
            grouped.computeIfAbsent(relation.id(), ignored -> new ArrayList<>()).add(relation);
        }
        return mergeGroupedConcurrently(
            grouped,
            (id, group) -> mergeRelationGroup(existingRelationsById.get(id), group)
        );
    }

    private <I, O> List<O> mergeGroupedConcurrently(
        LinkedHashMap<String, List<I>> grouped,
        GroupMerger<I, O> merger
    ) {
        var entries = List.copyOf(grouped.entrySet());
        var parallelism = graphMergeParallelism(entries.size());
        if (parallelism <= 1 || entries.size() <= 1) {
            var merged = new ArrayList<O>(entries.size());
            for (var entry : entries) {
                merged.add(merger.merge(entry.getKey(), entry.getValue()));
            }
            return List.copyOf(merged);
        }

        ExecutorService executor = Executors.newFixedThreadPool(parallelism);
        var completionService = new ExecutorCompletionService<IndexedMerge<O>>(executor);
        var pendingTasks = new LinkedHashMap<Future<IndexedMerge<O>>, Integer>();
        try {
            for (int index = 0; index < entries.size(); index++) {
                var taskIndex = index;
                var entry = entries.get(index);
                pendingTasks.put(
                    completionService.submit(() -> new IndexedMerge<>(
                        taskIndex,
                        merger.merge(entry.getKey(), entry.getValue())
                    )),
                    taskIndex
                );
            }
            var merged = new Object[entries.size()];
            while (!pendingTasks.isEmpty()) {
                var completed = completionService.take();
                pendingTasks.remove(completed);
                var result = completed.get();
                merged[result.index()] = result.value();
            }
            var ordered = new ArrayList<O>(entries.size());
            for (var item : merged) {
                @SuppressWarnings("unchecked")
                var typed = (O) item;
                ordered.add(typed);
            }
            return List.copyOf(ordered);
        } catch (ExecutionException exception) {
            cancelPending(pendingTasks.keySet());
            rethrowTaskFailure(exception.getCause());
            throw new IllegalStateException("graph merge failed", exception.getCause());
        } catch (InterruptedException exception) {
            cancelPending(pendingTasks.keySet());
            Thread.currentThread().interrupt();
            throw new RuntimeException("graph merge interrupted", exception);
        } finally {
            shutdownExecutor(executor);
        }
    }

    private int graphMergeParallelism(int itemCount) {
        return Math.min(Math.max(1, chunkExtractParallelism * 2), Math.max(1, itemCount));
    }

    private static List<String> distinctIds(List<String> ids) {
        return new java.util.ArrayList<>(new LinkedHashSet<>(ids));
    }

    private static void saveChunkLlmCacheMetadata(
        List<io.github.lightrag.types.Chunk> chunks,
        List<GraphAssembler.ChunkExtraction> extractions,
        ChunkStore chunkStore
    ) {
        var cacheIdsByChunkId = new LinkedHashMap<String, List<String>>();
        for (var extraction : extractions) {
            if (!extraction.llmCacheIds().isEmpty()) {
                cacheIdsByChunkId.put(extraction.chunkId(), extraction.llmCacheIds());
            }
        }
        if (cacheIdsByChunkId.isEmpty()) {
            return;
        }
        for (var chunk : chunks) {
            var cacheIds = cacheIdsByChunkId.get(chunk.id());
            if (cacheIds == null || cacheIds.isEmpty()) {
                continue;
            }
            var metadata = new LinkedHashMap<String, String>(chunk.metadata());
            metadata.put(DeletionPipeline.CHUNK_METADATA_LLM_CACHE_LIST, String.join(",", cacheIds));
            chunkStore.save(new ChunkStore.ChunkRecord(
                chunk.id(),
                chunk.documentId(),
                chunk.text(),
                chunk.tokenCount(),
                chunk.order(),
                metadata
            ));
        }
    }

    private void persistSnapshotIfConfigured() {
        synchronized (storageMutationMonitor) {
            StorageSnapshots.persistIfConfigured(storageProvider, snapshotPath);
        }
    }

    private DocumentStatusStore.StatusRecord failedStatus(String documentId, String errorMessage) {
        return failedStatus(documentId, errorMessage, existingStatusMetadata(documentId));
    }

    private DocumentStatusStore.StatusRecord failedStatus(
        String documentId,
        String errorMessage,
        Map<String, Object> fallbackMetadata
    ) {
        var metadata = new LinkedHashMap<String, Object>(Objects.requireNonNull(fallbackMetadata, "fallbackMetadata"));
        if (!metadata.containsKey("chunks_list")) {
            var chunks = storageProvider.chunkStore().listByDocument(documentId).stream()
                .map(ChunkStore.ChunkRecord::id)
                .toList();
            if (!chunks.isEmpty()) {
                metadata.putAll(statusMetadataFromChunkIds(chunks));
            }
        }
        return new DocumentStatusStore.StatusRecord(
            documentId,
            DocumentStatus.FAILED,
            "",
            errorMessage,
            metadata
        );
    }

    private Map<String, Object> existingStatusMetadata(String documentId) {
        return storageProvider.documentStatusStore().load(documentId)
            .map(DocumentStatusStore.StatusRecord::metadata)
            .orElseGet(Map::of);
    }

    private static DocumentStatusStore.StatusRecord pendingStatus(String documentId) {
        return new DocumentStatusStore.StatusRecord(documentId, DocumentStatus.PENDING, "", null);
    }

    private static DocumentStatusStore.StatusRecord processingStatus(
        String documentId,
        List<io.github.lightrag.types.Chunk> chunks
    ) {
        return new DocumentStatusStore.StatusRecord(
            documentId,
            DocumentStatus.PROCESSING,
            "",
            null,
            statusMetadata(chunks)
        );
    }

    private static DocumentStatusStore.StatusRecord processedStatus(ComputedIngest computed) {
        return new DocumentStatusStore.StatusRecord(
            computed.source().id(),
            DocumentStatus.PROCESSED,
            "processed %d chunks".formatted(computed.prepared().chunks().size()),
            null,
            statusMetadata(computed.prepared().chunks())
        );
    }

    private static Map<String, Object> statusMetadata(List<io.github.lightrag.types.Chunk> chunks) {
        return statusMetadataFromChunkIds(chunks.stream().map(io.github.lightrag.types.Chunk::id).toList());
    }

    private static Map<String, Object> statusMetadataFromChunkIds(List<String> chunkIds) {
        var ids = List.copyOf(Objects.requireNonNull(chunkIds, "chunkIds"));
        return Map.of(
            "chunks_count", ids.size(),
            "chunks_list", ids
        );
    }

    private static Document toDocument(ParsedDocument parsed) {
        return new Document(
            parsed.documentId(),
            parsed.title(),
            parsed.plainText(),
            parsed.metadata()
        );
    }

    private static List<VectorStore.VectorRecord> toVectorRecords(List<String> ids, List<List<Double>> embeddings) {
        if (ids.size() != embeddings.size()) {
            throw new IllegalStateException("embedding count does not match indexed item count");
        }

        return java.util.stream.IntStream.range(0, ids.size())
            .mapToObj(index -> new VectorStore.VectorRecord(ids.get(index), embeddings.get(index)))
            .toList();
    }

    private List<VectorStore.VectorRecord> chunkVectors(List<io.github.lightrag.types.Chunk> chunks) {
        if (chunks.isEmpty() || vectorWritesDisabled()) {
            return List.of();
        }
        var embeddings = embeddingBatcher.embedAll(chunks.stream().map(GraphVectorIndexer::chunkEmbeddingText).toList());
        return toVectorRecords(chunks.stream().map(io.github.lightrag.types.Chunk::id).toList(), embeddings);
    }

    List<VectorStore.VectorRecord> entityVectors(List<Entity> entities) {
        if (entities.isEmpty() || vectorWritesDisabled()) {
            return List.of();
        }
        var embeddings = embeddingBatcher.embedAll(entities.stream().map(GraphVectorIndexer::entityEmbeddingText).toList());
        var vectors = toVectorRecords(entities.stream().map(Entity::id).toList(), embeddings);
        EmbeddingSpaceGuard.verifyOrRecord(storageProvider, embeddingBatcher.cacheIdentity(), vectors);
        return vectors;
    }

    List<VectorStore.VectorRecord> relationVectors(List<Relation> relations) {
        if (relations.isEmpty() || vectorWritesDisabled()) {
            return List.of();
        }
        var embeddings = embeddingBatcher.embedAll(relations.stream().map(GraphVectorIndexer::relationEmbeddingText).toList());
        var vectors = toVectorRecords(relations.stream().map(Relation::id).toList(), embeddings);
        EmbeddingSpaceGuard.verifyOrRecord(storageProvider, embeddingBatcher.cacheIdentity(), vectors);
        return vectors;
    }

    private GraphVectors graphVectors(GraphAssembler.Graph graph) {
        var entities = graph.entities();
        var relations = graph.relations();
        if (entities.isEmpty() && relations.isEmpty()) {
            return new GraphVectors(List.of(), List.of());
        }
        if (vectorWritesDisabled()) {
            return new GraphVectors(List.of(), List.of());
        }
        var texts = new ArrayList<String>(entities.size() + relations.size());
        for (var entity : entities) {
            texts.add(GraphVectorIndexer.entityEmbeddingText(entity));
        }
        for (var relation : relations) {
            texts.add(GraphVectorIndexer.relationEmbeddingText(relation));
        }
        var embeddings = embeddingBatcher.embedAll(texts);
        var entityVectors = new ArrayList<VectorStore.VectorRecord>(entities.size());
        for (int index = 0; index < entities.size(); index++) {
            entityVectors.add(new VectorStore.VectorRecord(entities.get(index).id(), embeddings.get(index)));
        }
        var relationVectors = new ArrayList<VectorStore.VectorRecord>(relations.size());
        var relationOffset = entities.size();
        for (int index = 0; index < relations.size(); index++) {
            relationVectors.add(new VectorStore.VectorRecord(relations.get(index).id(), embeddings.get(relationOffset + index)));
        }
        return new GraphVectors(List.copyOf(entityVectors), List.copyOf(relationVectors));
    }

    private DocumentChunkPreparationStrategy chunkPreparationStrategy(
        Chunker chunker,
        boolean embeddingSemanticMergeEnabled,
        double embeddingSemanticMergeThreshold
    ) {
        if (!embeddingSemanticMergeEnabled) {
            return new DefaultChunkPreparationStrategy();
        }
        if (!(chunker instanceof SmartChunker)) {
            throw new IllegalStateException("embedding semantic merge requires SmartChunker");
        }
        return new SmartChunkerEmbeddingPreparationStrategy(
            new SemanticChunkRefiner(),
            new EmbeddingChunkSimilarityScorer(embeddingBatcher),
            embeddingSemanticMergeThreshold
        );
    }

    private GraphStore.EntityRecord mergeEntity(GraphStore.EntityRecord existing, Entity incoming) {
        return mergeEntityWithCaps(
            existing,
            incoming,
            sourceIdsCapsEnabled,
            maxSourceIdsPerEntity,
            sourceIdsLimitMethod,
            maxFilePaths,
            descriptionSummarizer
        );
    }

    /**
     * The complete storage-level entity merge: source-id cap, the description summary, the voted type,
     * and the file-path accumulation under the shared file-path cap (upstream {@code operate.py:1788-1791}
     * writes/merges entity {@code file_path}, {@code :1939-1973} caps it). Shared by both graph pipelines
     * so the merge has one implementation.
     */
    static GraphStore.EntityRecord mergeEntityWithCaps(
        GraphStore.EntityRecord existing,
        Entity incoming,
        boolean capsEnabled,
        int limit,
        SourceIdLimits.Method method,
        int maxFilePaths,
        DescriptionSummarizer summarizer
    ) {
        var fragments = DescriptionFragments.combine(
            DescriptionFragments.split(existing.description()),
            DescriptionFragments.split(incoming.description())
        );
        var summary = summarizer.summarize("Entity", existing.name(), fragments);
        var mergedChunkIds = union(existing.sourceChunkIds(), incoming.sourceChunkIds());
        var sourceChunkIds = capsEnabled
            ? SourceIdLimits.apply(mergedChunkIds, limit, method)
            : mergedChunkIds;
        // File paths accumulate like relations (operate.py:1939-1973 for entities, :3067-3120 for edges).
        var filePaths = FilePathLimits.apply(
            union(existing.filePaths(), incoming.filePaths()),
            maxFilePaths,
            method
        );
        return new GraphStore.EntityRecord(
            existing.id(),
            existing.name(),
            voteEntityType(List.of(incoming.type()), existing.type()),
            summary.description(),
            union(existing.aliases(), incoming.aliases()),
            sourceChunkIds,
            RelationCanonicalizer.joinValues(filePaths),
            AttributeValues.merge(existing.attributes(), incoming.attributes())
        );
    }

    // Upstream counts every batch row first and appends the stored type last (operate.py:2576-2583,
    // :2471); its stable sort lets the first-seen type win ties, so the batch type beats the stored
    // type on a tie. The counts arrive per row from the assembler (Graph#entityTypeCounts), which is
    // exactly the upstream tally; the stored type still counts exactly once.
    static String voteEntityType(Map<String, Integer> incomingTypeCounts, String storedType) {
        var counts = new LinkedHashMap<String, Integer>();
        for (var entry : incomingTypeCounts.entrySet()) {
            if (!entry.getKey().isEmpty() && entry.getValue() != null && entry.getValue() > 0) {
                counts.merge(entry.getKey(), entry.getValue(), Integer::sum);
            }
        }
        if (storedType != null && !storedType.isEmpty()) {
            counts.merge(storedType, 1, Integer::sum);
        }
        return counts.entrySet().stream()
            .max(Map.Entry.comparingByValue())
            .map(Map.Entry::getKey)
            .orElse(storedType == null ? "" : storedType);
    }

    static String voteEntityType(List<String> incomingTypes, String storedType) {
        var counts = new LinkedHashMap<String, Integer>();
        for (var type : incomingTypes) {
            if (!type.isEmpty()) {
                counts.merge(type, 1, Integer::sum);
            }
        }
        return voteEntityType(counts, storedType);
    }

    private GraphStore.EntityRecord mergeEntityGroup(
        GraphStore.EntityRecord existing,
        List<Entity> incoming,
        Map<String, Integer> batchTypeCounts
    ) {
        if (incoming.isEmpty()) {
            return Objects.requireNonNull(existing, "existing");
        }
        var merged = existing == null ? mergeNewEntity(incoming.get(0)) : mergeEntity(existing, incoming.get(0));
        for (int index = 1; index < incoming.size(); index++) {
            merged = mergeEntity(merged, incoming.get(index));
        }
        var votedType = voteEntityType(
            batchTypeCounts.isEmpty() ? countEntityTypes(incoming) : batchTypeCounts,
            existing == null ? null : existing.type()
        );
        return votedType.equals(merged.type())
            ? merged
            : new GraphStore.EntityRecord(merged.id(), merged.name(), votedType, merged.description(),
                merged.aliases(), merged.sourceChunkIds(), merged.filePath(), merged.attributes());
    }

    static Map<String, Integer> countEntityTypes(List<Entity> entities) {
        var counts = new LinkedHashMap<String, Integer>();
        for (var entity : entities) {
            if (!entity.type().isEmpty()) {
                counts.merge(entity.type(), 1, Integer::sum);
            }
        }
        return counts;
    }

    private GraphStore.RelationRecord mergeRelation(GraphStore.RelationRecord existing, Relation incoming) {
        return mergeRelationWithCaps(
            existing,
            incoming,
            sourceIdsCapsEnabled,
            maxSourceIdsPerRelation,
            sourceIdsLimitMethod,
            maxFilePaths,
            descriptionSummarizer
        );
    }

    /**
     * The complete storage-level relation merge: source-id cap, upstream's KEEP weight-base filter, the
     * weight sum with its evidence floor, the file-path accumulation, and the description summary.
     * Shared by both graph pipelines so the merge has one implementation.
     *
     * <p>Upstream returns the stored edge verbatim when the filter leaves no surviving row
     * ({@code operate.py:2932-2951}): the batch then adds no description, keyword, weight or file path.
     * The stored scalar stands in for upstream's {@code existing_full_source_ids} slot — upstream's own
     * no-tracking fallback; the tracking-store fork is documented on
     * {@link SourceIdLimits#retainIncomingEvidence}.</p>
     */
    static GraphStore.RelationRecord mergeRelationWithCaps(
        GraphStore.RelationRecord existing,
        Relation incoming,
        boolean capsEnabled,
        int limit,
        SourceIdLimits.Method method,
        int maxFilePaths,
        DescriptionSummarizer summarizer
    ) {
        var mergedChunkIds = union(existing.sourceChunkIds(), incoming.sourceChunkIds());
        // The cap runs on the merged list before the evidence floor, so the floor counts the capped
        // list exactly like upstream (apply_source_ids_limit -> join -> evidence_count, operate.py:2904-3000).
        var chunkIds = capsEnabled ? SourceIdLimits.apply(mergedChunkIds, limit, method) : mergedChunkIds;
        // Weight base: the KEEP cap's evicted rows are dropped before the sum, FIFO keeps them
        // (operate.py:2916-2929); 250 brand-new sources under a 200 cap add 200, never 250.
        var retainedIncoming = capsEnabled
            ? SourceIdLimits.retainIncomingEvidence(incoming.sourceChunkIds(), existing.sourceChunkIds(), chunkIds, method)
            : incoming.sourceChunkIds();
        if (retainedIncoming.isEmpty()) {
            return existing;
        }
        var fragments = DescriptionFragments.combine(
            DescriptionFragments.split(existing.description()),
            DescriptionFragments.split(incoming.description())
        );
        var summary = summarizer.summarize("Relation", relationName(existing), fragments);
        // incoming.weight() is deliberately unused: it is this batch's own sum over contributing chunks
        // and would double-count chunks already reflected in the stored scalar; the added weight is
        // re-derived from the surviving source ids.
        var weight = RelationEvidence.merge(existing.weight(), retainedIncoming, existing.sourceChunkIds(), chunkIds);
        // File paths accumulate after the KEEP filter and before the record: the early return above
        // already left them untouched (operate.py:3065-3120).
        var filePaths = FilePathLimits.apply(
            union(existing.filePaths(), incoming.filePaths()),
            maxFilePaths,
            method
        );
        return new GraphStore.RelationRecord(
            existing.id(),
            existing.srcId(),
            existing.tgtId(),
            existing.keywords(),
            summary.description(),
            weight,
            RelationCanonicalizer.joinValues(chunkIds),
            RelationCanonicalizer.joinValues(filePaths),
            AttributeValues.merge(existing.attributes(), incoming.attributes())
        );
    }

    /**
     * The stored shape of a first-seen relation: the same cap, KEEP filter and weight derivation the
     * merge applies to a stored edge ({@code operate.py:2916-2929}, {@code :2980-3000}) — one batch of
     * 250 chunks under the 200 KEEP cap stores 200 ids and weighs 200, never 250.
     */
    static GraphStore.RelationRecord newRelationRecord(
        Relation relation,
        boolean capsEnabled,
        int limit,
        SourceIdLimits.Method method,
        int maxFilePaths,
        DescriptionSummarizer summarizer
    ) {
        var summary = summarizer.summarize(
            "Relation",
            relation.srcId() + "->" + relation.tgtId(),
            DescriptionFragments.split(relation.description())
        );
        var sourceChunkIds = capsEnabled
            ? SourceIdLimits.apply(relation.sourceChunkIds(), limit, method)
            : relation.sourceChunkIds();
        var retained = capsEnabled
            ? SourceIdLimits.retainIncomingEvidence(relation.sourceChunkIds(), List.of(), sourceChunkIds, method)
            : relation.sourceChunkIds();
        var weight = RelationEvidence.merge(0d, retained, List.of(), sourceChunkIds);
        var filePaths = FilePathLimits.apply(relation.filePaths(), maxFilePaths, method);
        return new GraphStore.RelationRecord(
            relation.id(),
            relation.srcId(),
            relation.tgtId(),
            relation.keywords(),
            summary.description(),
            weight,
            RelationCanonicalizer.joinValues(sourceChunkIds),
            RelationCanonicalizer.joinValues(filePaths),
            relation.attributes()
        );
    }

    static GraphStore.EntityRecord newEntityRecord(
        Entity entity,
        boolean capsEnabled,
        int limit,
        SourceIdLimits.Method method,
        int maxFilePaths,
        DescriptionSummarizer summarizer
    ) {
        var summary = summarizer.summarize(
            "Entity",
            entity.name(),
            DescriptionFragments.split(entity.description())
        );
        var sourceChunkIds = capsEnabled
            ? SourceIdLimits.apply(entity.sourceChunkIds(), limit, method)
            : entity.sourceChunkIds();
        var filePaths = FilePathLimits.apply(entity.filePaths(), maxFilePaths, method);
        return new GraphStore.EntityRecord(
            entity.id(),
            entity.name(),
            entity.type(),
            summary.description(),
            entity.aliases(),
            sourceChunkIds,
            RelationCanonicalizer.joinValues(filePaths),
            entity.attributes()
        );
    }

    private static String relationName(GraphStore.RelationRecord existing) {
        return existing.srcId() + "->" + existing.tgtId();
    }

    private GraphStore.RelationRecord mergeRelationGroup(
        GraphStore.RelationRecord existing,
        List<Relation> incoming
    ) {
        if (incoming.isEmpty()) {
            return Objects.requireNonNull(existing, "existing");
        }
        var merged = existing == null ? mergeNewRelation(incoming.get(0)) : mergeRelation(existing, incoming.get(0));
        for (int index = 1; index < incoming.size(); index++) {
            merged = mergeRelation(merged, incoming.get(index));
        }
        return merged;
    }

    private GraphStore.EntityRecord mergeNewEntity(Entity entity) {
        return newEntityRecord(entity, sourceIdsCapsEnabled, maxSourceIdsPerEntity, sourceIdsLimitMethod, maxFilePaths, descriptionSummarizer);
    }

    private GraphStore.RelationRecord mergeNewRelation(Relation relation) {
        return newRelationRecord(
            relation,
            sourceIdsCapsEnabled,
            maxSourceIdsPerRelation,
            sourceIdsLimitMethod,
            maxFilePaths,
            descriptionSummarizer
        );
    }

    private static String normalizedEntityType(String type) {
        if (type == null || type.isBlank()) {
            return "Other";
        }
        return type.strip();
    }

    private void persistExtractionSnapshotState(
        String documentId,
        DocumentIngestor.PreparedIngest prepared,
        List<GraphAssembler.ChunkExtraction> extractions,
        GraphAssembler.Graph graph,
        Map<String, ChunkGraphKeys> chunkGraphKeys
    ) {
        synchronized (storageMutationMonitor) {
            storageProvider.writeAtomically(storage -> {
                initializeDocumentGraphState(documentId, prepared, extractions, graph, chunkGraphKeys, storage);
                return null;
            });
        }
    }

    private void initializeDocumentGraphState(
        String documentId,
        DocumentIngestor.PreparedIngest prepared,
        List<GraphAssembler.ChunkExtraction> extractions,
        GraphAssembler.Graph graph,
        Map<String, ChunkGraphKeys> chunkGraphKeys,
        AtomicStorageProvider.AtomicStorageView storage
    ) {
        var now = Instant.now();
        var snapshotVersion = storage.documentGraphSnapshotStore().loadDocument(documentId)
            .map(DocumentGraphSnapshotStore.DocumentGraphSnapshot::version)
            .orElse(0) + 1;
        var documentSnapshot = new DocumentGraphSnapshotStore.DocumentGraphSnapshot(
            documentId,
            snapshotVersion,
            SnapshotStatus.READY,
            SnapshotSource.PRIMARY_EXTRACTION,
            prepared.chunks().size(),
            now,
            now,
            null
        );
        var chunkSnapshots = toChunkGraphSnapshots(documentId, prepared.chunks(), extractions, now);
        var documentJournal = new DocumentGraphJournalStore.DocumentGraphJournal(
            documentId,
            snapshotVersion,
            GraphMaterializationStatus.NOT_STARTED,
            GraphMaterializationMode.AUTO,
            graph.entities().size(),
            graph.relations().size(),
            0,
            0,
            null,
            now,
            now,
            null
        );
        var chunkJournals = toInitialChunkGraphJournals(documentId, snapshotVersion, extractions, chunkGraphKeys, now);
        storage.documentGraphSnapshotStore().saveDocument(documentSnapshot);
        storage.documentGraphSnapshotStore().saveChunks(documentId, chunkSnapshots);
        storage.documentGraphJournalStore().delete(documentId);
        storage.documentGraphJournalStore().appendDocument(documentJournal);
        storage.documentGraphJournalStore().appendChunks(documentId, chunkJournals);
    }

    private void finalizeDocumentGraphState(
        ComputedIngest computed,
        AtomicStorageProvider.AtomicStorageView storage
    ) {
        var documentId = computed.source().id();
        var now = Instant.now();
        var snapshotVersion = storage.documentGraphSnapshotStore().loadDocument(documentId)
            .map(DocumentGraphSnapshotStore.DocumentGraphSnapshot::version)
            .orElseThrow(() -> new IllegalStateException("missing graph snapshot for " + documentId));
        storage.documentGraphJournalStore().appendDocument(new DocumentGraphJournalStore.DocumentGraphJournal(
            documentId,
            snapshotVersion,
            GraphMaterializationStatus.MERGED,
            GraphMaterializationMode.AUTO,
            computed.graph().entities().size(),
            computed.graph().relations().size(),
            computed.graph().entities().size(),
            computed.graph().relations().size(),
            FailureStage.FINALIZING,
            now,
            now,
            null
        ));
        storage.documentGraphJournalStore().appendChunks(
            documentId,
            toSuccessfulChunkGraphJournals(documentId, snapshotVersion, computed.extractions(), computed.chunkGraphKeys(), now)
        );
    }

    private List<DocumentGraphSnapshotStore.ChunkGraphSnapshot> toChunkGraphSnapshots(
        String documentId,
        List<io.github.lightrag.types.Chunk> chunks,
        List<GraphAssembler.ChunkExtraction> extractions,
        Instant now
    ) {
        var chunksById = chunks.stream().collect(java.util.stream.Collectors.toMap(io.github.lightrag.types.Chunk::id, chunk -> chunk));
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

    private List<DocumentGraphJournalStore.ChunkGraphJournal> toInitialChunkGraphJournals(
        String documentId,
        int snapshotVersion,
        List<GraphAssembler.ChunkExtraction> extractions,
        Map<String, ChunkGraphKeys> chunkGraphKeys,
        Instant now
    ) {
        return extractions.stream()
            .map(extraction -> {
                var keys = requireChunkGraphKeys(extraction.chunkId(), chunkGraphKeys);
                return new DocumentGraphJournalStore.ChunkGraphJournal(
                    documentId,
                    extraction.chunkId(),
                    snapshotVersion,
                    ChunkMergeStatus.NOT_STARTED,
                    ChunkGraphStatus.NOT_MATERIALIZED,
                    keys.entityKeys(),
                    keys.relationKeys(),
                    List.of(),
                    List.of(),
                    null,
                    now,
                    null
                );
            })
            .toList();
    }

    private List<DocumentGraphJournalStore.ChunkGraphJournal> toSuccessfulChunkGraphJournals(
        String documentId,
        int snapshotVersion,
        List<GraphAssembler.ChunkExtraction> extractions,
        Map<String, ChunkGraphKeys> chunkGraphKeys,
        Instant now
    ) {
        return extractions.stream()
            .map(extraction -> {
                var keys = requireChunkGraphKeys(extraction.chunkId(), chunkGraphKeys);
                return new DocumentGraphJournalStore.ChunkGraphJournal(
                    documentId,
                    extraction.chunkId(),
                    snapshotVersion,
                    ChunkMergeStatus.SUCCEEDED,
                    ChunkGraphStatus.MATERIALIZED,
                    keys.entityKeys(),
                    keys.relationKeys(),
                    keys.entityKeys(),
                    keys.relationKeys(),
                    FailureStage.FINALIZING,
                    now,
                    null
                );
            })
            .toList();
    }

    private Map<String, ChunkGraphKeys> chunkGraphKeys(List<GraphAssembler.ChunkExtraction> extractions) {
        if (extractions.isEmpty()) {
            return Map.of();
        }
        var keysByChunkId = new LinkedHashMap<String, ChunkGraphKeys>(extractions.size());
        for (var extraction : extractions) {
            var chunkGraph = graphAssembler.assemble(List.of(extraction));
            keysByChunkId.put(
                extraction.chunkId(),
                new ChunkGraphKeys(
                    chunkGraph.entities().stream().map(Entity::id).toList(),
                    chunkGraph.relations().stream().map(Relation::id).toList()
                )
            );
        }
        return java.util.Collections.unmodifiableMap(keysByChunkId);
    }

    private static ChunkGraphKeys requireChunkGraphKeys(
        String chunkId,
        Map<String, ChunkGraphKeys> chunkGraphKeys
    ) {
        var keys = chunkGraphKeys.get(chunkId);
        if (keys == null) {
            throw new IllegalStateException("missing chunk graph keys for " + chunkId);
        }
        return keys;
    }

    private static List<String> union(List<String> left, List<String> right) {
        var merged = new LinkedHashSet<String>();
        merged.addAll(left);
        merged.addAll(right);
        return List.copyOf(merged);
    }

    private record GraphVectors(
        List<VectorStore.VectorRecord> entityVectors,
        List<VectorStore.VectorRecord> relationVectors
    ) {
    }

    private record ChunkGraphKeys(List<String> entityKeys, List<String> relationKeys) {
        private ChunkGraphKeys {
            entityKeys = List.copyOf(Objects.requireNonNull(entityKeys, "entityKeys"));
            relationKeys = List.copyOf(Objects.requireNonNull(relationKeys, "relationKeys"));
        }
    }

    private record IndexedMerge<T>(int index, T value) {
        private IndexedMerge {
            value = Objects.requireNonNull(value, "value");
        }
    }

    @FunctionalInterface
    private interface GroupMerger<I, O> {
        O merge(String id, List<I> incoming);
    }

    private static final class DocumentChunks {
        private final String documentId;
        private final String title;
        private final Map<String, String> metadata;
        private final List<io.github.lightrag.types.Chunk> chunks = new ArrayList<>();

        private DocumentChunks(String documentId, String title, Map<String, String> metadata) {
            this.documentId = documentId;
            this.title = title;
            this.metadata = Map.copyOf(metadata);
        }

        private void add(PreChunkedChunk source) {
            if (!title.equals(source.title())) {
                throw new IllegalArgumentException("Conflicting title for document id: " + documentId);
            }
            if (!metadata.equals(source.documentMetadata())) {
                throw new IllegalArgumentException("Conflicting metadata for document id: " + documentId);
            }
            chunks.add(source.chunk());
        }

        private PreChunkedDocument toDocument() {
            var orderedChunks = chunks.stream()
                .sorted(Comparator.comparingInt(io.github.lightrag.types.Chunk::order))
                .toList();
            return new PreChunkedDocument(documentId, title, orderedChunks, metadata);
        }
    }

    private record ComputedIngest(
        Document source,
        DocumentIngestor.PreparedIngest prepared,
        List<GraphAssembler.ChunkExtraction> extractions,
        List<VectorStore.VectorRecord> chunkVectors,
        GraphAssembler.Graph graph,
        List<VectorStore.VectorRecord> entityVectors,
        List<VectorStore.VectorRecord> relationVectors,
        Map<String, ChunkGraphKeys> chunkGraphKeys
    ) {
    }

    private record IndexedPrimaryExtraction(int index, PrimaryChunkExtraction extraction) {
    }
}
