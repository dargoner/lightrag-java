package io.github.lightrag.query;

import io.github.lightrag.api.QueryMode;
import io.github.lightrag.api.QueryRequest;
import io.github.lightrag.api.QueryResult;
import io.github.lightrag.api.StructuredQueryChunk;
import io.github.lightrag.api.StructuredQueryEntity;
import io.github.lightrag.api.StructuredQueryRelation;
import io.github.lightrag.api.StructuredQueryResult;
import io.github.lightrag.model.ChatModel;
import io.github.lightrag.model.CloseableIterator;
import io.github.lightrag.model.HeuristicTokenCounter;
import io.github.lightrag.model.RerankFailureMode;
import io.github.lightrag.model.RerankModel;
import io.github.lightrag.model.TokenCounter;
import io.github.lightrag.synthesis.PathAwareAnswerSynthesizer;
import io.github.lightrag.text.QueryLogSignatures;
import io.github.lightrag.types.QueryContext;
import io.github.lightrag.types.ScoredChunk;
import io.github.lightrag.types.ScoredEntity;
import io.github.lightrag.types.ScoredRelation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class QueryEngine {
    private static final Logger log = LoggerFactory.getLogger(QueryEngine.class);
    // Upstream operate.py reserves `buffer_tokens` before splitting the context into chunks.
    private static final int REFERENCE_LIST_BUDGET_BUFFER_TOKENS = 200;

    public static final String DEFAULT_FAIL_RESPONSE =
        "Sorry, I'm not able to provide an answer to that question.[no-context]";

    private static final String GRAPH_SYSTEM_PROMPT_TEMPLATE = """
        ---Role---

        You are an expert AI assistant specializing in synthesizing information from a provided knowledge base. Your primary function is to answer user queries accurately by ONLY using the information within the provided **Context**.

        ---Goal---

        Generate a comprehensive, well-structured answer to the user query.
        The answer must integrate relevant facts from the Knowledge Graph Data and Document Chunks found in the **Context**.
        Consider the conversation history if provided to maintain conversational flow and avoid repeating information.

        ---Instructions---

        1. Step-by-Step Instruction:
          - Carefully determine the user's query intent in the context of the conversation history to fully understand the user's information need.
          - Scrutinize both `Knowledge Graph Data` and `Document Chunks` in the **Context**. Identify and extract all pieces of information that are directly relevant to answering the user query.
          - Weave the extracted facts into a coherent and logical response. Your own knowledge must ONLY be used to formulate fluent sentences and connect ideas, NOT to introduce any external information.
          - When the context includes usable source metadata, generate a references section at the end of the response. Do not invent references that are not grounded in the context.
          - Do not generate anything after the references section.

        2. Content & Grounding:
          - Strictly adhere to the provided context from the **Context**; DO NOT invent, assume, or infer any information not explicitly stated.
          - If the answer cannot be found in the **Context**, state that you do not have enough information to answer. Do not attempt to guess.

        3. Formatting & Language:
          - The response MUST be in the same language as the user query.
          - The response MUST utilize Markdown formatting for enhanced clarity and structure (for example: headings, bold text, bullet points).
          - The response should be presented in %s.

        4. References Section Format:
          - If references are supported by the context, place them under the heading `### References`.
          - Do not invent citations, footnotes, or trailing commentary after the references section.

        5. Additional Instructions: %s

        ---Context---

        %s
        """;

    private static final String NAIVE_SYSTEM_PROMPT_TEMPLATE = """
        ---Role---

        You are an expert AI assistant specializing in synthesizing information from a provided knowledge base. Your primary function is to answer user queries accurately by ONLY using the information within the provided **Context**.

        ---Goal---

        Generate a comprehensive, well-structured answer to the user query.
        The answer must integrate relevant facts from the Document Chunks found in the **Context**.
        Consider the conversation history if provided to maintain conversational flow and avoid repeating information.

        ---Instructions---

        1. Step-by-Step Instruction:
          - Carefully determine the user's query intent in the context of the conversation history to fully understand the user's information need.
          - Scrutinize `Document Chunks` in the **Context**. Identify and extract all pieces of information that are directly relevant to answering the user query.
          - Weave the extracted facts into a coherent and logical response. Your own knowledge must ONLY be used to formulate fluent sentences and connect ideas, NOT to introduce any external information.
          - When the context includes usable source metadata, generate a references section at the end of the response. Do not invent references that are not grounded in the context.
          - Do not generate anything after the references section.

        2. Content & Grounding:
          - Strictly adhere to the provided context from the **Context**; DO NOT invent, assume, or infer any information not explicitly stated.
          - If the answer cannot be found in the **Context**, state that you do not have enough information to answer. Do not attempt to guess.

        3. Formatting & Language:
          - The response MUST be in the same language as the user query.
          - The response MUST utilize Markdown formatting for enhanced clarity and structure (for example: headings, bold text, bullet points).
          - The response should be presented in %s.

        4. References Section Format:
          - If references are supported by the context, place them under the heading `### References`.
          - Do not invent citations, footnotes, or trailing commentary after the references section.

        5. Additional Instructions: %s

        ---Context---

        %s
        """;

    private final ChatModel chatModel;
    private final ChatModel keywordModel;
    private final ContextAssembler contextAssembler;
    private final Map<QueryMode, QueryStrategy> strategies;
    private final RerankModel rerankModel;
    private final QueryKeywordExtractor keywordExtractor;
    private final int rerankCandidateMultiplier;
    private final double minRerankScore;
    private final RerankFailureMode rerankFailureMode;
    private final QueryIntentClassifier queryIntentClassifier;
    private final QueryStrategy multiHopStrategy;
    private final PathAwareAnswerSynthesizer pathAwareAnswerSynthesizer;
    private final String failResponse;
    private final String userPromptPrefix;
    private final QueryBudgeting budgeting;
    private final ChunkBudgetTruncator chunkBudgetTruncator;
    private final TokenCounter tokenCounter;

    public QueryEngine(
        ChatModel chatModel,
        ContextAssembler contextAssembler,
        Map<QueryMode, QueryStrategy> strategies,
        RerankModel rerankModel
    ) {
        this(chatModel, contextAssembler, strategies, rerankModel, true, 2, 0.0d);
    }

    public QueryEngine(
        ChatModel chatModel,
        ChatModel keywordModel,
        ContextAssembler contextAssembler,
        Map<QueryMode, QueryStrategy> strategies,
        RerankModel rerankModel
    ) {
        this(chatModel, keywordModel, contextAssembler, strategies, rerankModel, true, 2, 0.0d);
    }

    public QueryEngine(
        ChatModel chatModel,
        ContextAssembler contextAssembler,
        Map<QueryMode, QueryStrategy> strategies,
        RerankModel rerankModel,
        boolean automaticKeywordExtractionEnabled,
        int rerankCandidateMultiplier
    ) {
        this(chatModel, contextAssembler, strategies, rerankModel, automaticKeywordExtractionEnabled,
            rerankCandidateMultiplier, 0.0d);
    }

    public QueryEngine(
        ChatModel chatModel,
        ContextAssembler contextAssembler,
        Map<QueryMode, QueryStrategy> strategies,
        RerankModel rerankModel,
        boolean automaticKeywordExtractionEnabled,
        int rerankCandidateMultiplier,
        double minRerankScore
    ) {
        this(
            chatModel,
            null,
            contextAssembler,
            strategies,
            rerankModel,
            automaticKeywordExtractionEnabled,
            rerankCandidateMultiplier,
            minRerankScore,
            null,
            null,
            new PathAwareAnswerSynthesizer()
        );
    }

    public QueryEngine(
        ChatModel chatModel,
        ChatModel keywordModel,
        ContextAssembler contextAssembler,
        Map<QueryMode, QueryStrategy> strategies,
        RerankModel rerankModel,
        boolean automaticKeywordExtractionEnabled,
        int rerankCandidateMultiplier
    ) {
        this(chatModel, keywordModel, contextAssembler, strategies, rerankModel, automaticKeywordExtractionEnabled,
            rerankCandidateMultiplier, 0.0d);
    }

    public QueryEngine(
        ChatModel chatModel,
        ChatModel keywordModel,
        ContextAssembler contextAssembler,
        Map<QueryMode, QueryStrategy> strategies,
        RerankModel rerankModel,
        boolean automaticKeywordExtractionEnabled,
        int rerankCandidateMultiplier,
        double minRerankScore
    ) {
        this(
            chatModel,
            keywordModel,
            contextAssembler,
            strategies,
            rerankModel,
            automaticKeywordExtractionEnabled,
            rerankCandidateMultiplier,
            minRerankScore,
            null,
            null,
            new PathAwareAnswerSynthesizer()
        );
    }

    public QueryEngine(
        ChatModel chatModel,
        ContextAssembler contextAssembler,
        Map<QueryMode, QueryStrategy> strategies,
        RerankModel rerankModel,
        boolean automaticKeywordExtractionEnabled,
        int rerankCandidateMultiplier,
        QueryIntentClassifier queryIntentClassifier,
        QueryStrategy multiHopStrategy,
        PathAwareAnswerSynthesizer pathAwareAnswerSynthesizer
    ) {
        this(chatModel, null, contextAssembler, strategies, rerankModel, automaticKeywordExtractionEnabled,
            rerankCandidateMultiplier, 0.0d, queryIntentClassifier, multiHopStrategy, pathAwareAnswerSynthesizer);
    }

    public QueryEngine(
        ChatModel chatModel,
        ContextAssembler contextAssembler,
        Map<QueryMode, QueryStrategy> strategies,
        RerankModel rerankModel,
        boolean automaticKeywordExtractionEnabled,
        int rerankCandidateMultiplier,
        double minRerankScore,
        QueryIntentClassifier queryIntentClassifier,
        QueryStrategy multiHopStrategy,
        PathAwareAnswerSynthesizer pathAwareAnswerSynthesizer
    ) {
        this(chatModel, null, contextAssembler, strategies, rerankModel, automaticKeywordExtractionEnabled,
            rerankCandidateMultiplier, minRerankScore, queryIntentClassifier, multiHopStrategy, pathAwareAnswerSynthesizer);
    }

    public QueryEngine(
        ChatModel chatModel,
        ChatModel keywordModel,
        ContextAssembler contextAssembler,
        Map<QueryMode, QueryStrategy> strategies,
        RerankModel rerankModel,
        boolean automaticKeywordExtractionEnabled,
        int rerankCandidateMultiplier,
        double minRerankScore,
        QueryIntentClassifier queryIntentClassifier,
        QueryStrategy multiHopStrategy,
        PathAwareAnswerSynthesizer pathAwareAnswerSynthesizer
    ) {
        this(chatModel, keywordModel, contextAssembler, strategies, rerankModel, automaticKeywordExtractionEnabled,
            rerankCandidateMultiplier, minRerankScore, queryIntentClassifier, multiHopStrategy,
            pathAwareAnswerSynthesizer, DEFAULT_FAIL_RESPONSE);
    }

    public QueryEngine(
        ChatModel chatModel,
        ChatModel keywordModel,
        ContextAssembler contextAssembler,
        Map<QueryMode, QueryStrategy> strategies,
        RerankModel rerankModel,
        boolean automaticKeywordExtractionEnabled,
        int rerankCandidateMultiplier,
        double minRerankScore,
        QueryIntentClassifier queryIntentClassifier,
        QueryStrategy multiHopStrategy,
        PathAwareAnswerSynthesizer pathAwareAnswerSynthesizer,
        String failResponse
    ) {
        this(chatModel, keywordModel, contextAssembler, strategies, rerankModel, automaticKeywordExtractionEnabled,
            rerankCandidateMultiplier, minRerankScore, queryIntentClassifier, multiHopStrategy,
            pathAwareAnswerSynthesizer, failResponse, "");
    }

    public QueryEngine(
        ChatModel chatModel,
        ChatModel keywordModel,
        ContextAssembler contextAssembler,
        Map<QueryMode, QueryStrategy> strategies,
        RerankModel rerankModel,
        boolean automaticKeywordExtractionEnabled,
        int rerankCandidateMultiplier,
        double minRerankScore,
        QueryIntentClassifier queryIntentClassifier,
        QueryStrategy multiHopStrategy,
        PathAwareAnswerSynthesizer pathAwareAnswerSynthesizer,
        String failResponse,
        String userPromptPrefix
    ) {
        this(chatModel, keywordModel, contextAssembler, strategies, rerankModel, automaticKeywordExtractionEnabled,
            rerankCandidateMultiplier, minRerankScore, queryIntentClassifier, multiHopStrategy,
            pathAwareAnswerSynthesizer, failResponse, userPromptPrefix, RerankFailureMode.FAIL_FAST);
    }

    public QueryEngine(
        ChatModel chatModel,
        ChatModel keywordModel,
        ContextAssembler contextAssembler,
        Map<QueryMode, QueryStrategy> strategies,
        RerankModel rerankModel,
        boolean automaticKeywordExtractionEnabled,
        int rerankCandidateMultiplier,
        double minRerankScore,
        QueryIntentClassifier queryIntentClassifier,
        QueryStrategy multiHopStrategy,
        PathAwareAnswerSynthesizer pathAwareAnswerSynthesizer,
        String failResponse,
        String userPromptPrefix,
        RerankFailureMode rerankFailureMode
    ) {
        this(chatModel, keywordModel, contextAssembler, strategies, rerankModel, automaticKeywordExtractionEnabled,
            rerankCandidateMultiplier, minRerankScore, queryIntentClassifier, multiHopStrategy,
            pathAwareAnswerSynthesizer, failResponse, userPromptPrefix, rerankFailureMode, new HeuristicTokenCounter());
    }

    public QueryEngine(
        ChatModel chatModel,
        ChatModel keywordModel,
        ContextAssembler contextAssembler,
        Map<QueryMode, QueryStrategy> strategies,
        RerankModel rerankModel,
        boolean automaticKeywordExtractionEnabled,
        int rerankCandidateMultiplier,
        double minRerankScore,
        QueryIntentClassifier queryIntentClassifier,
        QueryStrategy multiHopStrategy,
        PathAwareAnswerSynthesizer pathAwareAnswerSynthesizer,
        String failResponse,
        String userPromptPrefix,
        RerankFailureMode rerankFailureMode,
        TokenCounter tokenCounter
    ) {
        this.chatModel = Objects.requireNonNull(chatModel, "chatModel");
        this.keywordModel = keywordModel == null ? chatModel : keywordModel;
        this.contextAssembler = Objects.requireNonNull(contextAssembler, "contextAssembler");
        this.strategies = Map.copyOf(new EnumMap<>(Objects.requireNonNull(strategies, "strategies")));
        this.rerankModel = rerankModel;
        if (rerankCandidateMultiplier <= 0) {
            throw new IllegalArgumentException("rerankCandidateMultiplier must be positive");
        }
        if (!Double.isFinite(minRerankScore) || minRerankScore < 0.0d) {
            throw new IllegalArgumentException("minRerankScore must be non-negative");
        }
        this.keywordExtractor = new QueryKeywordExtractor(automaticKeywordExtractionEnabled);
        this.rerankCandidateMultiplier = rerankCandidateMultiplier;
        this.minRerankScore = minRerankScore;
        this.rerankFailureMode = Objects.requireNonNull(rerankFailureMode, "rerankFailureMode");
        this.queryIntentClassifier = queryIntentClassifier;
        this.multiHopStrategy = multiHopStrategy;
        this.pathAwareAnswerSynthesizer = Objects.requireNonNull(pathAwareAnswerSynthesizer, "pathAwareAnswerSynthesizer");
        this.failResponse = Objects.requireNonNull(failResponse, "failResponse");
        this.userPromptPrefix = Objects.requireNonNull(userPromptPrefix, "userPromptPrefix");
        this.tokenCounter = Objects.requireNonNull(tokenCounter, "tokenCounter");
        this.budgeting = new QueryBudgeting(this.tokenCounter);
        this.chunkBudgetTruncator = new ChunkBudgetTruncator(this.tokenCounter);
    }

    public QueryResult query(QueryRequest request) {
        var startNanos = System.nanoTime();
        var query = Objects.requireNonNull(request, "request");
        if (query.mode() == QueryMode.BYPASS) {
            QueryValidation.validateNotEmpty(query.query());
            return bypassQuery(query);
        }
        QueryValidation.validateRagQuery(query.query());
        var execution = executeStandardQuery(query);
        if (execution.retrievalEmpty()) {
            return failResponseResult(execution.resolvedQuery(), execution.references(), startNanos);
        }
        if (execution.resolvedQuery().onlyNeedContext() && !execution.resolvedQuery().onlyNeedPrompt()) {
            return new QueryResult(
                execution.queryContext().assembledContext(),
                execution.references().contexts(),
                execution.references().references(),
                elapsedMillis(startNanos) / 1000.0d,
                false
            );
        }
        if (execution.resolvedQuery().onlyNeedPrompt()) {
            return new QueryResult(
                renderStandardPrompt(execution.chatRequest()),
                execution.references().contexts(),
                execution.references().references(),
                elapsedMillis(startNanos) / 1000.0d,
                false
            );
        }
        if (execution.resolvedQuery().stream()) {
            return QueryResult.streaming(
                execution.responseModel().stream(execution.chatRequest()),
                execution.references().contexts(),
                execution.references().references()
            );
        }
        return new QueryResult(
            generateStandardAnswer(execution),
            execution.references().contexts(),
            execution.references().references(),
            elapsedMillis(startNanos) / 1000.0d,
            true
        );
    }

    public StructuredQueryResult queryStructured(QueryRequest request) {
        var query = Objects.requireNonNull(request, "request");
        if (query.stream()) {
            throw new IllegalArgumentException("queryStructured does not support stream=true");
        }
        if (query.mode() == QueryMode.BYPASS) {
            QueryValidation.validateNotEmpty(query.query());
            return bypassStructuredQuery(query);
        }
        QueryValidation.validateRagQuery(query.query());
        var execution = executeStandardQuery(query);
        if (execution.retrievalEmpty()) {
            return failStructuredResult(execution.references());
        }
        var llmGenerated = !execution.resolvedQuery().onlyNeedContext()
            && !execution.resolvedQuery().onlyNeedPrompt();
        return new StructuredQueryResult(
            resolveStructuredAnswer(execution),
            execution.references().contexts(),
            execution.references().references(),
            execution.queryContext().matchedEntities().stream()
                .map(QueryEngine::toStructuredEntity)
                .toList(),
            execution.queryContext().matchedRelations().stream()
                .map(QueryEngine::toStructuredRelation)
                .toList(),
            execution.queryContext().matchedChunks().stream()
                .map(QueryEngine::toStructuredChunk)
                .toList(),
            llmGenerated
        );
    }

    private QueryResult failResponseResult(QueryRequest request, QueryReferences.Result references, long startNanos) {
        if (request.stream()) {
            // the canned response is not LLM-generated (upstream lightrag.py:5235-5241)
            return QueryResult.streaming(
                CloseableIterator.of(List.of(failResponse)),
                references.contexts(),
                references.references(),
                false
            );
        }
        return new QueryResult(
            failResponse,
            references.contexts(),
            references.references(),
            elapsedMillis(startNanos) / 1000.0d,
            false
        );
    }

    private StructuredQueryResult failStructuredResult(QueryReferences.Result references) {
        return new StructuredQueryResult(
            failResponse,
            references.contexts(),
            references.references(),
            List.of(),
            List.of(),
            List.of(),
            false
        );
    }

    private String generateTwoStageAnswer(ChatModel responseModel, ChatModel.ChatRequest baseRequest) {        var reasoningDraft = responseModel.generate(new ChatModel.ChatRequest(
            pathAwareAnswerSynthesizer.buildReasoningStagePrompt(baseRequest.systemPrompt()),
            baseRequest.userPrompt(),
            baseRequest.conversationHistory()
        ));
        return responseModel.generate(new ChatModel.ChatRequest(
            pathAwareAnswerSynthesizer.buildFinalStagePrompt(baseRequest.systemPrompt(), reasoningDraft),
            baseRequest.userPrompt(),
            baseRequest.conversationHistory()
        ));
    }

    private boolean rerankEnabled(QueryRequest request) {
        return request.enableRerank() && rerankModel != null;
    }

    private static QueryRequest expandChunkRequest(QueryRequest request, int rerankCandidateMultiplier) {
        long expandedChunkTopK = Math.max((long) request.chunkTopK() * rerankCandidateMultiplier, request.chunkTopK());
        return new QueryRequest(
            request.query(),
            request.mode(),
            request.topK(),
            (int) Math.min(Integer.MAX_VALUE, expandedChunkTopK),
            request.maxEntityTokens(),
            request.maxRelationTokens(),
            Integer.MAX_VALUE,
            request.maxHop(),
            request.pathTopK(),
            request.multiHopEnabled(),
            request.responseType(),
            request.enableRerank(),
            request.onlyNeedContext(),
            request.onlyNeedPrompt(),
            request.includeReferences(),
            request.stream(),
            request.modelFunc(),
            request.userPrompt(),
            request.hlKeywords(),
            request.llKeywords(),
            request.conversationHistory(),
            request.metadataFilters(),
            request.metadataConditions(),
            request.disableUserPromptPrefix(),
            request.relatedChunkNumber(),
            request.chunkPickMethod(),
            request.temporal()
        );
    }

    /**
     * A temporal filter needs the entity/edge channels, so NAIVE is upgraded to LOCAL. Only the
     * recall channels change; the caller-visible mode semantics stay the same.
     */
    static QueryRequest upgradeTemporalNaive(QueryRequest request) {
        if (request.mode() != QueryMode.NAIVE || request.temporal().disablesAllFilters()) {
            return request;
        }
        return new QueryRequest(
            request.query(),
            QueryMode.LOCAL,
            request.topK(),
            request.chunkTopK(),
            request.maxEntityTokens(),
            request.maxRelationTokens(),
            request.maxTotalTokens(),
            request.maxHop(),
            request.pathTopK(),
            request.multiHopEnabled(),
            request.responseType(),
            request.enableRerank(),
            request.onlyNeedContext(),
            request.onlyNeedPrompt(),
            request.includeReferences(),
            request.stream(),
            request.modelFunc(),
            request.userPrompt(),
            request.hlKeywords(),
            request.llKeywords(),
            request.conversationHistory(),
            request.metadataFilters(),
            request.metadataConditions(),
            request.disableUserPromptPrefix(),
            request.relatedChunkNumber(),
            request.chunkPickMethod(),
            request.temporal()
        );
    }

    private boolean shouldUseMultiHop(QueryRequest request) {
        return request.multiHopEnabled()
            && request.mode() != QueryMode.NAIVE
            && request.mode() != QueryMode.BYPASS
            && queryIntentClassifier != null
            && multiHopStrategy != null
            && queryIntentClassifier.classify(request) == QueryIntent.MULTI_HOP;
    }

    private QueryExecution executeStandardQuery(QueryRequest query) {
        var startedAt = System.nanoTime();
        var responseModel = selectChatModel(query);
        var keywordExtractionModel = selectKeywordModel(query);
        var keywordStartedAt = System.nanoTime();
        var resolvedQuery = upgradeTemporalNaive(keywordExtractor.resolve(query, keywordExtractionModel));
        var keywordMs = elapsedMillis(keywordStartedAt);
        var useMultiHop = shouldUseMultiHop(resolvedQuery);
        var strategy = useMultiHop ? multiHopStrategy : strategies.get(resolvedQuery.mode());
        if (strategy == null) {
            throw new IllegalStateException("No query strategy configured for mode: " + resolvedQuery.mode());
        }
        var rerankActive = rerankEnabled(resolvedQuery) && !useMultiHop;
        log.info(
            "LightRAG query resolved: requestedMode={}, resolvedMode={}, querySignature={}, topK={}, chunkTopK={}, hlKeywordCount={}, llKeywordCount={}, useMultiHop={}, rerankRequested={}, rerankActive={}",
            query.mode(),
            resolvedQuery.mode(),
            QueryLogSignatures.of(resolvedQuery.query()),
            resolvedQuery.topK(),
            resolvedQuery.chunkTopK(),
            QueryLogSignatures.count(resolvedQuery.hlKeywords()),
            QueryLogSignatures.count(resolvedQuery.llKeywords()),
            useMultiHop,
            resolvedQuery.enableRerank(),
            rerankActive
        );

        var retrievalRequest = rerankActive
            ? expandChunkRequest(resolvedQuery, rerankCandidateMultiplier)
            : resolvedQuery;
        var retrieveStartedAt = System.nanoTime();
        var retrievedContext = strategy.retrieve(retrievalRequest);
        var retrievalEmpty = switch (resolvedQuery.mode()) {
            // Upstream naive_query bails out on an empty vector-chunk result (operate.py:6901-6905).
            case NAIVE -> retrievedContext.matchedChunks().isEmpty();
            // Upstream kg_query bails out when entities and relations are both empty (operate.py:6113-6118).
            // Java additionally requires empty chunks: its strategies can return chunk-only contexts, and
            // a canned no-answer while usable chunks exist would be a regression (narrower than upstream).
            default -> retrievedContext.matchedEntities().isEmpty()
                && retrievedContext.matchedRelations().isEmpty()
                && retrievedContext.matchedChunks().isEmpty();
        };
        var retrieveMs = elapsedMillis(retrieveStartedAt);
        var rerankStartedAt = System.nanoTime();
        var rerankedChunks = rerankActive
            ? rerankChunks(resolvedQuery, retrievedContext.matchedChunks())
            : retrievedContext.matchedChunks();
        var rerankMs = rerankActive
            ? elapsedMillis(rerankStartedAt)
            : 0L;
        var filteredChunks = QueryMetadataFilterSupport.filterChunks(resolvedQuery, rerankedChunks);
        var reusableMultiHopContext = useMultiHop
            && !retrievedContext.assembledContext().isBlank()
            && sameChunkIds(retrievedContext.matchedChunks(), filteredChunks);
        var finalChunks = truncateChunks(
            filteredChunks,
            remainingChunkBudget(
                resolvedQuery,
                retrievedContext,
                reusableMultiHopContext ? retrievedContext.assembledContext() : null
            )
        );
        var recalculatedWithoutReasoningContext = false;
        if (reusableMultiHopContext && !sameChunkIds(filteredChunks, finalChunks)) {
            finalChunks = truncateChunks(
                filteredChunks,
                remainingChunkBudget(resolvedQuery, retrievedContext, null)
            );
            recalculatedWithoutReasoningContext = true;
        }
        var finalMultiHopContextReusable = reusableMultiHopContext
            && !recalculatedWithoutReasoningContext
            && sameChunkIds(filteredChunks, finalChunks);
        var finalContext = new QueryContext(
            retrievedContext.matchedEntities(),
            retrievedContext.matchedRelations(),
            finalChunks,
            ""
        );
        var assembleStartedAt = System.nanoTime();
        var assembledContext = finalMultiHopContextReusable
            ? retrievedContext.assembledContext()
            : contextAssembler.assemble(finalContext);
        var assembleMs = elapsedMillis(assembleStartedAt);
        var assembledQueryContext = new QueryContext(
            finalContext.matchedEntities(),
            finalContext.matchedRelations(),
            finalContext.matchedChunks(),
            assembledContext
        );
        log.info(
            "LightRAG query engine stages: mode={}, resolvedMode={}, querySignature={}, keywordMs={}, retrieveMs={}, rerankMs={}, assembleMs={}, useMultiHop={}, rerankEnabled={}, entityCount={}, relationCount={}, chunkCount={}, bufferTokens={}, elapsedMs={}",
            query.mode(),
            resolvedQuery.mode(),
            QueryLogSignatures.of(query.query()),
            keywordMs,
            retrieveMs,
            rerankMs,
            assembleMs,
            useMultiHop,
            rerankEnabled(resolvedQuery) && !useMultiHop,
            finalContext.matchedEntities().size(),
            finalContext.matchedRelations().size(),
            finalContext.matchedChunks().size(),
            REFERENCE_LIST_BUDGET_BUFFER_TOKENS,
            elapsedMillis(startedAt)
        );
        var references = QueryReferences.fromChunks(assembledQueryContext.matchedChunks(), resolvedQuery.includeReferences());
        var chatRequest = new ChatModel.ChatRequest(
            buildSystemPrompt(resolvedQuery, assembledContext),
            resolvedQuery.query(),
            resolvedQuery.conversationHistory()
        );
        return new QueryExecution(responseModel, resolvedQuery, assembledQueryContext, references, chatRequest, retrievalEmpty);
    }

    private QueryResult bypassQuery(QueryRequest query) {
        var startNanos = System.nanoTime();
        var chatRequest = new ChatModel.ChatRequest(
            "",
            buildBypassUserPrompt(query),
            query.conversationHistory()
        );
        var responseModel = selectChatModel(query);
        if (query.onlyNeedContext()) {
            return new QueryResult("", List.of(), List.of(), elapsedMillis(startNanos) / 1000.0d, false);
        }
        if (query.onlyNeedPrompt()) {
            return new QueryResult(
                renderBypassPrompt(chatRequest),
                List.of(),
                List.of(),
                elapsedMillis(startNanos) / 1000.0d,
                false
            );
        }
        if (query.stream()) {
            return QueryResult.streaming(responseModel.stream(chatRequest), List.of(), List.of());
        }
        return new QueryResult(
            responseModel.generate(chatRequest),
            List.of(),
            List.of(),
            elapsedMillis(startNanos) / 1000.0d,
            true
        );
    }

    private StructuredQueryResult bypassStructuredQuery(QueryRequest query) {
        var chatRequest = new ChatModel.ChatRequest(
            "",
            buildBypassUserPrompt(query),
            query.conversationHistory()
        );
        var responseModel = selectChatModel(query);
        var llmGenerated = !query.onlyNeedContext() && !query.onlyNeedPrompt();
        var answer = query.onlyNeedContext() && !query.onlyNeedPrompt()
            ? ""
            : query.onlyNeedPrompt()
                ? renderBypassPrompt(chatRequest)
                : responseModel.generate(chatRequest);
        return new StructuredQueryResult(
            answer,
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            llmGenerated
        );
    }

    private String resolveStructuredAnswer(QueryExecution execution) {
        if (execution.resolvedQuery().onlyNeedContext() && !execution.resolvedQuery().onlyNeedPrompt()) {
            return execution.queryContext().assembledContext();
        }
        if (execution.resolvedQuery().onlyNeedPrompt()) {
            return renderStandardPrompt(execution.chatRequest());
        }
        return generateStandardAnswer(execution);
    }

    private String generateStandardAnswer(QueryExecution execution) {
        return pathAwareAnswerSynthesizer.shouldUseTwoStage(execution.resolvedQuery(), execution.chatRequest().systemPrompt())
            ? generateTwoStageAnswer(execution.responseModel(), execution.chatRequest())
            : execution.responseModel().generate(execution.chatRequest());
    }

    private ChatModel selectChatModel(QueryRequest request) {
        return request.modelFunc() != null ? request.modelFunc() : chatModel;
    }

    private ChatModel selectKeywordModel(QueryRequest request) {
        return request.modelFunc() != null ? request.modelFunc() : keywordModel;
    }

    private static long elapsedMillis(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000L;
    }

    private String buildSystemPrompt(QueryRequest query, String assembledContext) {
        var prompt = systemPromptTemplate(query.mode()).formatted(
            effectiveResponseType(query.responseType()),
            effectiveUserPrompt(query).slot(),
            assembledContext
        );
        return pathAwareAnswerSynthesizer.injectContext("%s", query, prompt);
    }

    private static String systemPromptTemplate(QueryMode mode) {
        if (mode == QueryMode.NAIVE) {
            return NAIVE_SYSTEM_PROMPT_TEMPLATE;
        }
        return GRAPH_SYSTEM_PROMPT_TEMPLATE;
    }

    private static String buildBypassUserPrompt(QueryRequest query) {
        if (query.userPrompt().isBlank()) {
            return query.query();
        }
        return """
            %s

            Additional Instructions:
            %s
            """.formatted(query.query(), query.userPrompt());
    }

    private static String renderStandardPrompt(ChatModel.ChatRequest request) {
        return """
            %s

            ---User Query---
            %s
            """.formatted(request.systemPrompt(), request.userPrompt());
    }

    private static String renderBypassPrompt(ChatModel.ChatRequest request) {
        var history = request.conversationHistory().isEmpty()
            ? "(none)"
            : request.conversationHistory().stream()
                .map(message -> "- %s: %s".formatted(message.role(), message.content()))
                .collect(java.util.stream.Collectors.joining("\n"));
        return """
            System Prompt:
            %s

            History:
            %s

            User Prompt:
            %s
            """.formatted(request.systemPrompt(), history, request.userPrompt());
    }

    private static String effectiveResponseType(String responseType) {
        return responseType == null || responseType.isBlank() ? QueryRequest.DEFAULT_RESPONSE_TYPE : responseType;
    }

    private EffectiveUserPrompt effectiveUserPrompt(QueryRequest query) {
        var prefix = query.disableUserPromptPrefix() ? "" : userPromptPrefix;
        var text = prefix + query.userPrompt();
        return new EffectiveUserPrompt(text, text.isEmpty() ? "n/a" : "\n\n" + text);
    }

    private int remainingChunkBudget(QueryRequest request, QueryContext context, String assembledContextOverride) {
        var assembledContext = assembledContextOverride;
        if (assembledContext == null || assembledContext.isBlank()) {
            var nonChunkContext = new QueryContext(
                context.matchedEntities(),
                context.matchedRelations(),
                List.of(),
                ""
            );
            assembledContext = contextAssembler.assemble(nonChunkContext);
        }
        var systemPromptTokens = budgeting.approximateTokenCount(buildSystemPrompt(request, assembledContext));
        var queryTokens = budgeting.approximateTokenCount(request.query());
        long remaining = (long) request.maxTotalTokens() - systemPromptTokens - queryTokens - REFERENCE_LIST_BUDGET_BUFFER_TOKENS;
        return (int) Math.max(0L, remaining);
    }

    private List<ScoredChunk> truncateChunks(List<ScoredChunk> chunks, int budget) {
        return chunkBudgetTruncator.truncate(
            chunks,
            budget,
            candidates -> contextAssembler.assemble(contextWithChunks(candidates)),
            chunk -> ContextAssembler.approxChunkProjection(chunk, ChunkHeadings.resolve(chunk, tokenCounter))
        );
    }

    private static QueryContext contextWithChunks(List<ScoredChunk> chunks) {
        return new QueryContext(List.of(), List.of(), chunks, "");
    }

    private List<ScoredChunk> rerankChunks(QueryRequest request, List<ScoredChunk> matchedChunks) {
        var originalOrder = List.copyOf(matchedChunks);
        var byId = new LinkedHashMap<String, ScoredChunk>();
        for (var chunk : matchedChunks) {
            byId.put(chunk.chunkId(), chunk);
        }
        List<RerankModel.RerankResult> results;
        try {
            results = Objects.requireNonNull(rerankModel, "rerankModel").rerank(new RerankModel.RerankRequest(
                request.query(),
                matchedChunks.stream()
                    .map(chunk -> new RerankModel.RerankCandidate(chunk.chunkId(), chunk.chunk().text()))
                    .toList(),
                request.chunkTopK()
            ));
        } catch (RuntimeException exception) {
            return handleRerankFailure(request, originalOrder, exception);
        }
        // A missing result set is "no opinion": upstream normalization degrades the same way and
        // falls back to the original chunks (utils.py:6999-7005, :7026-7052).
        if (results == null) {
            return originalOrder.stream().limit(request.chunkTopK()).toList();
        }

        var ordered = new ArrayList<ScoredChunk>(matchedChunks.size());
        var anyUsable = false;
        try {
            for (var result : results) {
                if (result == null || !Double.isFinite(result.score())) {
                    continue;
                }
                var chunk = byId.remove(result.id());
                if (chunk == null) {
                    log.warn("LightRAG rerank returned unknown chunk id, ignoring: {}", result.id());
                    continue;
                }
                anyUsable = true;
                if (minRerankScore > 0.0d && result.score() < minRerankScore) {
                    continue;
                }
                ordered.add(chunk);
            }
        } catch (RuntimeException exception) {
            return handleRerankFailure(request, originalOrder, exception);
        }
        // No usable provider rows means "no opinion": keep the retrieval order. Rows that were
        // usable but all dropped by the threshold return the empty list instead (utils.py:7110-7124).
        if (!anyUsable) {
            return originalOrder.stream().limit(request.chunkTopK()).toList();
        }
        return ordered.stream().limit(request.chunkTopK()).toList();
    }

    private List<ScoredChunk> handleRerankFailure(
        QueryRequest request,
        List<ScoredChunk> originalOrder,
        RuntimeException exception
    ) {
        if (rerankFailureMode == RerankFailureMode.FALLBACK_TO_ORIGINAL) {
            log.warn("LightRAG rerank failed, using original retrieval order: {}", exception.toString());
            return originalOrder.stream().limit(request.chunkTopK()).toList();
        }
        throw exception;
    }

    private static boolean sameChunkIds(List<ScoredChunk> left, List<ScoredChunk> right) {
        if (left.size() != right.size()) {
            return false;
        }
        for (int i = 0; i < left.size(); i++) {
            if (!left.get(i).chunkId().equals(right.get(i).chunkId())) {
                return false;
            }
        }
        return true;
    }

    private static StructuredQueryEntity toStructuredEntity(ScoredEntity entity) {
        return new StructuredQueryEntity(
            entity.entityId(),
            entity.entity().name(),
            entity.entity().type(),
            entity.entity().description(),
            entity.entity().aliases(),
            entity.entity().sourceChunkIds(),
            entity.entity().filePath(),
            entity.score()
        );
    }

    private static StructuredQueryRelation toStructuredRelation(ScoredRelation relation) {
        return new StructuredQueryRelation(
            relation.relationId(),
            relation.relation().srcId(),
            relation.relation().tgtId(),
            relation.relation().keywords(),
            relation.relation().description(),
            relation.relation().weight(),
            relation.relation().sourceChunkIds(),
            relation.relation().filePath(),
            relation.score()
        );
    }

    private static StructuredQueryChunk toStructuredChunk(ScoredChunk chunk) {
        return new StructuredQueryChunk(
            chunk.chunkId(),
            chunk.chunk().documentId(),
            chunk.chunk().text(),
            chunk.chunk().tokenCount(),
            chunk.chunk().order(),
            chunk.chunk().metadata(),
            chunk.score()
        );
    }

    private record QueryExecution(
        ChatModel responseModel,
        QueryRequest resolvedQuery,
        QueryContext queryContext,
        QueryReferences.Result references,
        ChatModel.ChatRequest chatRequest,
        boolean retrievalEmpty
    ) {
    }

    private record EffectiveUserPrompt(String text, String slot) {
    }
}
