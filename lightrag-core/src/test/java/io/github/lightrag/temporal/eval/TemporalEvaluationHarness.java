package io.github.lightrag.temporal.eval;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lightrag.temporal.AssertionEvidence;
import io.github.lightrag.temporal.AssertionParticipant;
import io.github.lightrag.temporal.AssertionStatus;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.DocumentEventType;
import io.github.lightrag.temporal.DocumentLifecycleEvent;
import io.github.lightrag.temporal.DocumentScope;
import io.github.lightrag.temporal.DocumentSelection;
import io.github.lightrag.temporal.DocumentStatus;
import io.github.lightrag.temporal.DocumentStatusFilter;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.DocumentValidity;
import io.github.lightrag.temporal.DocumentValiditySnapshot;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.ProjectionEvent;
import io.github.lightrag.temporal.ProjectionState;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.TimeUnknownPolicy;
import io.github.lightrag.temporal.ValiditySource;
import io.github.lightrag.temporal.assertion.InMemoryRelationAssertionStore;
import io.github.lightrag.temporal.document.InMemoryDocumentValidityStore;
import io.github.lightrag.temporal.projection.EdgeProjector;
import io.github.lightrag.temporal.projection.InMemoryRelationProjectionOutbox;
import io.github.lightrag.temporal.projection.InMemoryRelationProjectionStore;
import io.github.lightrag.temporal.query.DocumentValidityView;
import io.github.lightrag.temporal.query.TemporalFactHit;
import io.github.lightrag.temporal.query.TemporalFactView;
import io.github.lightrag.temporal.query.TemporalQueryEcho;
import io.github.lightrag.temporal.query.TemporalQueryEngine;
import io.github.lightrag.temporal.query.TemporalQueryResult;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Deterministic temporal evaluation harness over {@code evaluation/temporal/policy_dataset.json}.
 *
 * <p>It seeds the document lifecycle and assertion stores from the dataset, runs every query in
 * the dataset against the real {@link TemporalQueryEngine}, and computes the twelve release gates
 * from plan §12.2. The legacy baseline runs the same as-of questions with
 * {@link io.github.lightrag.temporal.TemporalQuerySpec#none()} to prove the temporal path is an
 * improvement, not merely a regression-free rewrite.</p>
 */
public final class TemporalEvaluationHarness {

    private static final ObjectMapper MAPPER = new ObjectMapper()
        .findAndRegisterModules()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private static final Set<String> QA_CATEGORIES = Set.of("AS_OF", "STRICT", "RETRACTED");
    private static final Set<String> BASELINE_CATEGORIES = Set.of("AS_OF", "STRICT", "RETRACTED", "RETRO");

    private TemporalEvaluationHarness() {
    }

    public static Report run(Path datasetPath) {
        var dataset = load(datasetPath);
        var store = new SeededStore(dataset);
        var engine = new TemporalQueryEngine(store.assertions, store.documents);
        Map<String, TemporalQueryResult> results = new LinkedHashMap<>();
        for (QuerySpec query : dataset.queries()) {
            results.put(query.id(), engine.execute(
                dataset.workspace(), specOf(dataset, query), dataset.now(), Map.of(), Function.identity()));
        }

        Map<String, QueryOutcome> outcomes = new LinkedHashMap<>();
        for (QuerySpec query : dataset.queries()) {
            boolean pass = matches(dataset, query, results.get(query.id()));
            outcomes.put(query.id(), new QueryOutcome(query.id(), query.category(), pass, detail(query, results.get(query.id()))));
        }

        double currentAccuracy = accuracy(dataset, outcomes, QA_CATEGORIES);
        double baselineAccuracy = baselineAccuracy(dataset, engine);
        double baselineImprovement = currentAccuracy - baselineAccuracy;

        var citation = citationMetrics(dataset, results, store);
        var cardinality = cardinalityMetrics(dataset, results);
        double annotationRate = annotationRate(dataset);
        var determinability = determinability(dataset, store);
        double leakRate = timeUnknownLeakRate(dataset, results);
        var hallucination = hallucination(dataset, results);
        var projection = projectionRecovery(dataset, store);
        double versionChain = versionChainCorrectness(dataset, store, outcomes);

        var gates = dataset.gates();
        List<Metric> metrics = List.of(
            new Metric(
                "TemporalAnswerAccuracy",
                currentAccuracy,
                gates.getOrDefault("temporalAnswerAccuracy", 1.0d),
                currentAccuracy >= gates.getOrDefault("temporalAnswerAccuracy", 1.0d)
                    && baselineImprovement >= gates.getOrDefault("baselineImprovement", 0.25d),
                "legacyBaseline=" + ratio(baselineAccuracy) + ", improvement=" + ratio(baselineImprovement)),
            new Metric(
                "StaleCitationRate",
                citation.strictRate(),
                gates.getOrDefault("strictStaleCitationRate", 0.0d),
                citation.strictRate() <= gates.getOrDefault("strictStaleCitationRate", 0.0d)
                    && citation.defaultDocumentRate() <= gates.getOrDefault("defaultDocumentScopedStaleCitationRate", 0.0d)
                    && citation.defaultAssertionRate() <= gates.getOrDefault("defaultAssertionScopedStaleCitationRate", 0.5d),
                "strict=" + ratio(citation.strictRate())
                    + ", defaultDocumentScoped=" + ratio(citation.defaultDocumentRate())
                    + ", defaultAssertionScoped=" + ratio(citation.defaultAssertionRate())
                    + ", assertionOnlyCitationsFromRepealedSources=" + citation.assertionOnlyFromRepealedSources()),
            new Metric(
                "YearPolicyScopeAccuracy",
                accuracy(dataset, outcomes, Set.of("YEAR")),
                gates.getOrDefault("yearPolicyScopeAccuracy", 1.0d),
                accuracy(dataset, outcomes, Set.of("YEAR")) >= gates.getOrDefault("yearPolicyScopeAccuracy", 1.0d),
                "window intersection, suspension gap and publication/effective split"),
            new Metric(
                "LatestPolicyAccuracy",
                accuracy(dataset, outcomes, Set.of("LATEST")),
                gates.getOrDefault("latestPolicyAccuracy", 1.0d),
                accuracy(dataset, outcomes, Set.of("LATEST")) >= gates.getOrDefault("latestPolicyAccuracy", 1.0d),
                "group-scoped latest in force, tie preservation, empty state"),
            new Metric(
                "InForceCitationAccuracy",
                citation.inForceAccuracy(),
                gates.getOrDefault("inForceCitationAccuracy", 1.0d),
                citation.inForceAccuracy() >= gates.getOrDefault("inForceCitationAccuracy", 1.0d),
                "documentScopedCitations=" + citation.documentScopedCitations()
                    + ", staleDocumentScopedCitations=" + citation.staleDocumentScopedCitations()),
            new Metric(
                "RetroactiveCorrectionAccuracy",
                accuracy(dataset, outcomes, Set.of("RETRO")),
                gates.getOrDefault("retroactiveCorrectionAccuracy", 1.0d),
                accuracy(dataset, outcomes, Set.of("RETRO")) >= gates.getOrDefault("retroactiveCorrectionAccuracy", 1.0d),
                "asOf vs knownAsOf versions"),
            new Metric(
                "VersionChainCorrectness",
                versionChain,
                gates.getOrDefault("versionChainCorrectness", 1.0d),
                versionChain >= gates.getOrDefault("versionChainCorrectness", 1.0d),
                "supersede link, predecessor status, shared factId"),
            new Metric(
                "CardinalityConflictPrecisionRecall",
                Math.min(cardinality.precision(), cardinality.recall()),
                Math.min(
                    gates.getOrDefault("cardinalityConflictPrecision", 1.0d),
                    gates.getOrDefault("cardinalityConflictRecall", 1.0d)),
                cardinality.precision() >= gates.getOrDefault("cardinalityConflictPrecision", 1.0d)
                    && cardinality.recall() >= gates.getOrDefault("cardinalityConflictRecall", 1.0d),
                "precision=" + ratio(cardinality.precision()) + ", recall=" + ratio(cardinality.recall())
                    + ", truePositives=" + cardinality.truePositives()
                    + ", falsePositives=" + cardinality.falsePositives()
                    + ", falseNegatives=" + cardinality.falseNegatives()),
            new Metric(
                "TemporalAnnotationRate",
                annotationRate,
                gates.getOrDefault("temporalAnnotationRate", 1.0d),
                annotationRate >= gates.getOrDefault("temporalAnnotationRate", 1.0d)
                    && determinability.rate() >= gates.getOrDefault("documentValidityDeterminableRate", 0.85d),
                "documentValidityDeterminableRate=" + ratio(determinability.rate())
                    + ", expectedClassificationMatches=" + determinability.matches() + "/" + determinability.total()),
            new Metric(
                "TimeUnknownLeakRate",
                leakRate,
                gates.getOrDefault("timeUnknownLeakRate", 0.0d),
                leakRate <= gates.getOrDefault("timeUnknownLeakRate", 0.0d),
                "strict as-of results must not mix unknown-time facts"),
            new Metric(
                "TemporalHallucinationRate",
                hallucination.rate(),
                gates.getOrDefault("temporalHallucinationRate", 0.0d),
                hallucination.rate() <= gates.getOrDefault("temporalHallucinationRate", 0.0d),
                "unattributedIntervals=" + hallucination.mismatches() + "/" + hallucination.total()),
            new Metric(
                "ProjectionRecoveryCorrectness",
                projection,
                gates.getOrDefault("projectionRecoveryCorrectness", 1.0d),
                projection >= gates.getOrDefault("projectionRecoveryCorrectness", 1.0d),
                "rebuild, lease takeover, stale upsert, tombstone and rebuild-after-delete")
        );

        boolean passed = metrics.stream().allMatch(Metric::pass);
        var report = new Report(
            datasetPath.toAbsolutePath().normalize().toString(),
            dataset.workspace(),
            Instant.now().toString(),
            baselineAccuracy,
            currentAccuracy,
            passed,
            List.copyOf(metrics),
            List.copyOf(outcomes.values())
        );
        writeReport(report);
        return report;
    }

    private static Dataset load(Path path) {
        try {
            return MAPPER.readValue(path.toFile(), Dataset.class);
        } catch (IOException exception) {
            throw new IllegalStateException("cannot read temporal evaluation dataset " + path, exception);
        }
    }

    private static void writeReport(Report report) {
        try {
            Path target = Path.of("build", "temporal-evaluation", "latest-report.json");
            Files.createDirectories(target.getParent());
            MAPPER.writerWithDefaultPrettyPrinter().writeValue(target.toFile(), report);
        } catch (IOException exception) {
            throw new IllegalStateException("cannot write temporal evaluation report", exception);
        }
    }

    private static double accuracy(Dataset dataset, Map<String, QueryOutcome> outcomes, Set<String> categories) {
        List<QueryOutcome> selected = dataset.queries().stream()
            .filter(query -> categories.contains(query.category()))
            .map(query -> outcomes.get(query.id()))
            .toList();
        if (selected.isEmpty()) {
            return 1.0d;
        }
        return selected.stream().filter(QueryOutcome::pass).count() / (double) selected.size();
    }

    /**
     * Runs the legacy no-filter path over the factual questions. The legacy path is not expected to
     * pass document-scope or range expectations; only facts and statuses are compared, which is the
     * part a temporal=none request can express.
     */
    private static double baselineAccuracy(Dataset dataset, TemporalQueryEngine engine) {
        List<QuerySpec> queries = dataset.queries().stream()
            .filter(query -> BASELINE_CATEGORIES.contains(query.category()))
            .filter(query -> query.expect() != null && query.expect().facts() != null)
            .toList();
        if (queries.isEmpty()) {
            return 0.0d;
        }
        int passed = 0;
        for (QuerySpec query : queries) {
            TemporalQueryResult result = engine.execute(
                dataset.workspace(), TemporalQuerySpecNone.INSTANCE, dataset.now(), Map.of(), Function.identity());
            if (factsMatch(query.expect().facts(), query.expect().absentFacts(), result)) {
                passed++;
            }
        }
        return passed / (double) queries.size();
    }

    private static CitationMetrics citationMetrics(
        Dataset dataset,
        Map<String, TemporalQueryResult> results,
        SeededStore store
    ) {
        long strictCitations = 0;
        long strictStale = 0;
        long defaultAssertionCitations = 0;
        long defaultAssertionStale = 0;
        long defaultDocumentCitations = 0;
        long defaultDocumentStale = 0;
        long documentCitations = 0;
        long documentStale = 0;
        long assertionOnlyFromRepealed = 0;

        for (QuerySpec query : dataset.queries()) {
            TemporalQueryResult result = results.get(query.id());
            boolean strict = query.timeUnknownPolicy() != null
                && TimeUnknownPolicy.valueOf(query.timeUnknownPolicy()) == TimeUnknownPolicy.EXCLUDE;
            Instant asOf = query.asOf() == null ? dataset.now() : query.asOf();
            for (TemporalFactHit hit : result.facts().stream().flatMap(fact -> fact.hits().stream()).toList()) {
                if (hit.auditOnly()) {
                    continue;
                }
                if (hit.documentScoped()) {
                    documentCitations++;
                    boolean stale = hit.documentValidity() == null
                        || Boolean.FALSE.equals(inForceForQuery(hit.documentValidity(), query, asOf));
                    if (stale) {
                        documentStale++;
                    }
                    if (strict) {
                        strictCitations++;
                        if (stale) {
                            strictStale++;
                        }
                    } else {
                        defaultDocumentCitations++;
                        if (stale) {
                            defaultDocumentStale++;
                        }
                    }
                } else {
                    boolean stale = assertionCitationStale(hit, query, asOf);
                    boolean fromRepealed = hit.sourceDocumentIds().stream().anyMatch(documentId ->
                        store.documents.find(dataset.workspace(), documentId)
                            .map(document -> !document.inForceAt(asOf))
                            .orElse(false));
                    if (fromRepealed) {
                        assertionOnlyFromRepealed++;
                    }
                    if (strict) {
                        strictCitations++;
                        if (stale) {
                            strictStale++;
                        }
                    } else {
                        defaultAssertionCitations++;
                        if (stale) {
                            defaultAssertionStale++;
                        }
                    }
                }
            }
        }

        double inForceAccuracy = documentCitations == 0 ? 1.0d : (documentCitations - documentStale) / (double) documentCitations;
        return new CitationMetrics(
            strictCitations == 0 ? 0.0d : strictStale / (double) strictCitations,
            defaultDocumentCitations == 0 ? 0.0d : defaultDocumentStale / (double) defaultDocumentCitations,
            defaultAssertionCitations == 0 ? 0.0d : defaultAssertionStale / (double) defaultAssertionCitations,
            inForceAccuracy,
            documentCitations,
            documentStale,
            assertionOnlyFromRepealed
        );
    }

    private static Boolean inForceForQuery(DocumentValidityView view, QuerySpec query, Instant asOf) {
        if (query.from() != null) {
            return view.inForceInRange();
        }
        return view.inForceAtAsOf();
    }

    private static boolean assertionCitationStale(TemporalFactHit hit, QuerySpec query, Instant asOf) {
        if (hit.timeUnknown()) {
            return query.timeUnknownPolicy() != null
                && TimeUnknownPolicy.valueOf(query.timeUnknownPolicy()) == TimeUnknownPolicy.EXCLUDE;
        }
        if (query.from() != null) {
            Instant to = query.to();
            return !overlaps(hit.validFrom(), hit.validTo(), query.from(), to);
        }
        return !contains(hit.validFrom(), hit.validTo(), asOf);
    }

    private static CardinalityMetrics cardinalityMetrics(Dataset dataset, Map<String, TemporalQueryResult> results) {
        long truePositives = 0;
        long falsePositives = 0;
        long falseNegatives = 0;
        for (QuerySpec query : dataset.queries()) {
            if (!"CARDINALITY".equals(query.category())) {
                continue;
            }
            Set<String> predicted = new LinkedHashSet<>();
            TemporalQueryResult result = results.get(query.id());
            for (CardinalityRuleSpec rule : dataset.cardinalityRules()) {
                Map<String, Set<String>> objectsBySubject = new LinkedHashMap<>();
                for (TemporalFactView fact : result.facts()) {
                    if (!rule.relationType().equals(fact.relationType())) {
                        continue;
                    }
                    for (TemporalFactHit hit : fact.hits()) {
                        if (hit.auditOnly()) {
                            continue;
                        }
                        String subject = participant(hit, AssertionParticipant.SUBJECT);
                        String object = participant(hit, AssertionParticipant.OBJECT);
                        if (rule.subject().equals(subject) && object != null) {
                            objectsBySubject.computeIfAbsent(subject, ignored -> new LinkedHashSet<>()).add(object);
                        }
                    }
                }
                for (Map.Entry<String, Set<String>> entry : objectsBySubject.entrySet()) {
                    if (entry.getValue().size() > 1) {
                        predicted.add(rule.relationType() + "|" + entry.getKey());
                    }
                }
            }
            Set<String> expected = new LinkedHashSet<>();
            if (query.expect() != null && query.expect().conflicts() != null) {
                for (ConflictExpectation conflict : query.expect().conflicts()) {
                    expected.add(conflict.relationType() + "|" + conflict.subject());
                }
            }
            for (String key : predicted) {
                if (expected.contains(key)) {
                    truePositives++;
                } else {
                    falsePositives++;
                }
            }
            for (String key : expected) {
                if (!predicted.contains(key)) {
                    falseNegatives++;
                }
            }
        }
        double precision = truePositives + falsePositives == 0
            ? 1.0d
            : truePositives / (double) (truePositives + falsePositives);
        double recall = truePositives + falseNegatives == 0
            ? 1.0d
            : truePositives / (double) (truePositives + falseNegatives);
        return new CardinalityMetrics(precision, recall, truePositives, falsePositives, falseNegatives);
    }

    private static double annotationRate(Dataset dataset) {
        List<AssertionSpec> required = dataset.assertions().stream()
            .filter(assertion -> assertion.requiredTimeAnnotation() == null || assertion.requiredTimeAnnotation())
            .toList();
        if (required.isEmpty()) {
            return 1.0d;
        }
        long annotated = required.stream()
            .filter(assertion -> !Boolean.TRUE.equals(assertion.timeUnknown()))
            .filter(assertion -> assertion.validFrom() != null)
            .count();
        return annotated / (double) required.size();
    }

    private static Determinability determinability(Dataset dataset, SeededStore store) {
        long determinable = 0;
        long matches = 0;
        for (DocumentSpec spec : dataset.documents()) {
            DocumentValidity validity = store.documents.find(dataset.workspace(), spec.id()).orElseThrow();
            if (!validity.validityUnknown()) {
                determinable++;
            }
            boolean expected = spec.validityDeterminableExpected() == null || spec.validityDeterminableExpected();
            if (expected == !validity.validityUnknown()) {
                matches++;
            }
        }
        return new Determinability(determinable / (double) dataset.documents().size(), matches, dataset.documents().size());
    }

    private static double timeUnknownLeakRate(Dataset dataset, Map<String, TemporalQueryResult> results) {
        long hits = 0;
        long unknown = 0;
        for (QuerySpec query : dataset.queries()) {
            if (query.timeUnknownPolicy() == null
                || TimeUnknownPolicy.valueOf(query.timeUnknownPolicy()) != TimeUnknownPolicy.EXCLUDE) {
                continue;
            }
            for (TemporalFactHit hit : results.get(query.id()).facts().stream()
                .flatMap(fact -> fact.hits().stream()).toList()) {
                if (hit.auditOnly()) {
                    continue;
                }
                hits++;
                if (hit.timeUnknown()) {
                    unknown++;
                }
            }
        }
        return hits == 0 ? 0.0d : unknown / (double) hits;
    }

    private static Hallucination hallucination(Dataset dataset, Map<String, TemporalQueryResult> results) {
        Set<String> knownIntervals = new LinkedHashSet<>();
        for (AssertionSpec assertion : dataset.assertions()) {
            knownIntervals.add(assertion.validFrom() + "|" + assertion.validTo());
        }
        long total = 0;
        long mismatches = 0;
        for (TemporalQueryResult result : results.values()) {
            for (TemporalFactHit hit : result.facts().stream().flatMap(fact -> fact.hits().stream()).toList()) {
                total++;
                String key = hit.validFrom() + "|" + hit.validTo();
                if (hit.timeUnknown()) {
                    if (hit.validFrom() != null || hit.validTo() != null) {
                        mismatches++;
                    }
                } else if (!knownIntervals.contains(key)) {
                    mismatches++;
                }
            }
        }
        return new Hallucination(total == 0 ? 0.0d : mismatches / (double) total, mismatches, total);
    }

    private static double projectionRecovery(Dataset dataset, SeededStore store) {
        String workspace = dataset.workspace();
        String edgeId = FactIdentity.edgeId(
            workspace, "may_withdraw_for_home_purchase", Directionality.DIRECTED,
            "person:employee-czgjj", "purpose:home-purchase");
        var projections = new InMemoryRelationProjectionStore();
        var outbox = new InMemoryRelationProjectionOutbox();
        var projector = new EdgeProjector(workspace, store.assertions, projections, outbox);
        long passed = 0;
        long checks = 0;

        RelationEdgeProjection rebuilt = projector.rebuild(edgeId, dataset.now()).orElse(null);
        checks++;
        if (rebuilt != null) {
            passed++;
        }
        checks++;
        if (rebuilt != null && rebuilt.assertionIds().containsAll(List.of(
            "assert-hf-2023", "assert-hf-2024", "assert-hf-2025", "assert-hf-2025-supplement", "assert-hf-2026"))) {
            passed++;
        }
        checks++;
        if (rebuilt != null && rebuilt.validityWindows().equals(List.of(
            new TimeInterval(Instant.parse("2023-01-01T00:00:00Z"), null, TimePrecision.DAY)))) {
            passed++;
        }

        var recoveryStore = new InMemoryRelationProjectionStore();
        AtomicReference<Instant> clock = new AtomicReference<>(dataset.now());
        var recoveryOutbox = new InMemoryRelationProjectionOutbox(clock::get);
        var recoveryProjector = new EdgeProjector(workspace, store.assertions, recoveryStore, recoveryOutbox);
        recoveryOutbox.enqueue(projectionEvent(workspace, edgeId, "eval-recovery-1", 1L, false));
        List<ProjectionEvent> claimed = recoveryOutbox.claim(workspace, 10, "crashed-worker", dataset.now().plusSeconds(30));
        checks++;
        if (claimed.size() == 1) {
            passed++;
        }
        clock.set(dataset.now().plusSeconds(31));
        EdgeProjector.ProjectionRunResult takeover = recoveryProjector.projectPending("worker-2", 10, clock.get());
        checks++;
        if (takeover.processed() == 1
            && recoveryStore.find(workspace, edgeId).map(edge -> edge.projectionVersion() == 2L).orElse(false)) {
            passed++;
        }
        recoveryOutbox.enqueue(projectionEvent(workspace, edgeId, "eval-late-1", 1L, false));
        checks++;
        if (recoveryProjector.projectPending("worker-2", 10, clock.get()).skipped() == 1) {
            passed++;
        }
        recoveryOutbox.enqueue(projectionEvent(workspace, edgeId, "eval-delete-5", 5L, true));
        checks++;
        if (recoveryProjector.projectPending("worker-2", 10, clock.get()).processed() == 1
            && recoveryStore.find(workspace, edgeId).isEmpty()) {
            passed++;
        }
        RelationEdgeProjection recreated = recoveryProjector.rebuild(edgeId, dataset.now()).orElse(null);
        checks++;
        if (recreated != null && recreated.validityWindows().equals(rebuilt == null ? List.of() : rebuilt.validityWindows())) {
            passed++;
        }
        return passed / (double) checks;
    }

    private static double versionChainCorrectness(
        Dataset dataset,
        SeededStore store,
        Map<String, QueryOutcome> outcomes
    ) {
        long passed = 0;
        long checks = 0;
        for (VersionChainSpec chain : dataset.versionChains()) {
            RelationAssertion newer = store.assertions.find(dataset.workspace(), chain.newAssertion()).orElse(null);
            RelationAssertion older = store.assertions.find(dataset.workspace(), chain.oldAssertion()).orElse(null);
            checks++;
            if (newer != null && older != null && newer.supersedesAssertionIds().contains(chain.oldAssertion())) {
                passed++;
            }
            checks++;
            if (older != null && older.status() == AssertionStatus.SUPERSEDED && older.supersededAt() != null) {
                passed++;
            }
            checks++;
            if (newer != null && older != null && Objects.equals(newer.factId(), older.factId())) {
                passed++;
            }
        }
        for (QueryOutcome outcome : outcomes.values()) {
            if ("VERSION".equals(outcome.category())) {
                checks++;
                if (outcome.pass()) {
                    passed++;
                }
            }
        }
        return checks == 0 ? 1.0d : passed / (double) checks;
    }

    private static ProjectionEvent projectionEvent(
        String workspace,
        String edgeId,
        String eventId,
        long version,
        boolean tombstone
    ) {
        return new ProjectionEvent(
            workspace,
            eventId,
            edgeId,
            "assertion-" + eventId,
            "fact-" + eventId,
            tombstone ? ProjectionEvent.DELETE : ProjectionEvent.UPSERT,
            "key-" + eventId,
            version,
            version,
            0,
            null,
            0L,
            0L,
            null,
            tombstone
        );
    }

    private static io.github.lightrag.temporal.TemporalQuerySpec specOf(Dataset dataset, QuerySpec query) {
        var builder = io.github.lightrag.temporal.TemporalQuerySpec.builder();
        if (query.asOf() != null) {
            builder.asOf(query.asOf());
        }
        if (query.from() != null) {
            builder.from(query.from()).to(query.to());
        }
        if (query.knownAsOf() != null) {
            builder.knownAsOf(query.knownAsOf());
        }
        if (query.timeUnknownPolicy() != null) {
            builder.timeUnknownPolicy(TimeUnknownPolicy.valueOf(query.timeUnknownPolicy()));
        }
        if (query.documentSelection() != null) {
            builder.documentSelection(DocumentSelection.valueOf(query.documentSelection()));
        }
        if (query.documentStatusFilter() != null) {
            builder.documentStatusFilter(DocumentStatusFilter.valueOf(query.documentStatusFilter()));
        }
        if (Boolean.TRUE.equals(query.includeSuperseded())) {
            builder.includeSuperseded(true);
        }
        if (Boolean.TRUE.equals(query.documentScope())) {
            builder.documentScope(DocumentScope.family(dataset.family()));
        }
        return builder.build();
    }

    private static boolean matches(Dataset dataset, QuerySpec query, TemporalQueryResult result) {
        Expected expected = query.expect();
        if (expected == null) {
            return true;
        }
        if (!factsMatch(expected.facts(), expected.absentFacts(), result)) {
            return false;
        }
        if (expected.documents() != null) {
            Set<String> actual = result.documents().stream()
                .map(DocumentValidityView::documentId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
            if (!actual.equals(new LinkedHashSet<>(expected.documents()))) {
                return false;
            }
        }
        if (expected.absentDocuments() != null) {
            Set<String> actual = result.documents().stream()
                .map(DocumentValidityView::documentId)
                .collect(Collectors.toSet());
            if (expected.absentDocuments().stream().anyMatch(actual::contains)) {
                return false;
            }
        }
        if (expected.noInForceDocument() != null
            && expected.noInForceDocument() != result.echo().noInForceDocument()) {
            return false;
        }
        if (Boolean.TRUE.equals(expected.latestInGroup())
            && result.documents().stream().anyMatch(document -> !document.latestInGroup())) {
            return false;
        }
        if (expected.documentWindows() != null) {
            for (Map.Entry<String, List<List<Instant>>> entry : expected.documentWindows().entrySet()) {
                DocumentValidityView view = result.documents().stream()
                    .filter(document -> document.documentId().equals(entry.getKey()))
                    .findFirst()
                    .orElse(null);
                if (view == null) {
                    return false;
                }
                List<List<Instant>> actual = view.overlappingWindows().stream()
                    .map(window -> java.util.Arrays.asList(window.from(), window.to()))
                    .toList();
                List<List<Instant>> wanted = entry.getValue();
                if (!actual.equals(wanted)) {
                    return false;
                }
            }
        }
        if (expected.statuses() != null) {
            for (Map.Entry<String, String> entry : expected.statuses().entrySet()) {
                boolean matched = result.documents().stream().anyMatch(document ->
                    document.documentId().equals(entry.getKey())
                        && document.status() == DocumentStatus.valueOf(entry.getValue()));
                if (!matched) {
                    return false;
                }
            }
        }
        if (expected.unknownExcluded() != null && expected.unknownExcluded() != result.echo().unknownExcluded()) {
            return false;
        }
        if (expected.relatedInForceDocuments() != null) {
            Set<String> actual = new LinkedHashSet<>(result.echo().relatedInForceDocumentIds());
            if (!actual.equals(new LinkedHashSet<>(expected.relatedInForceDocuments()))) {
                return false;
            }
        }
        if (expected.factStatuses() != null) {
            for (FactStatusExpectation expectation : expected.factStatuses()) {
                boolean matched = activeHits(result, expectation.relationType(), expectation.objectId()).stream()
                    .anyMatch(hit -> hit.status() == AssertionStatus.valueOf(expectation.status()));
                if (!matched) {
                    return false;
                }
            }
        }
        if (expected.supersededHits() != null) {
            for (SupersededExpectation expectation : expected.supersededHits()) {
                TemporalFactHit hit = result.facts().stream()
                    .flatMap(fact -> fact.hits().stream())
                    .filter(candidate -> candidate.assertionId().equals(expectation.assertionId()))
                    .findFirst()
                    .orElse(null);
                if (hit == null) {
                    return false;
                }
                if (expectation.supersededBy() != null
                    && !new LinkedHashSet<>(hit.supersededByAssertionIds())
                        .equals(new LinkedHashSet<>(expectation.supersededBy()))) {
                    return false;
                }
                if (expectation.auditOnly() != null && expectation.auditOnly() != hit.auditOnly()) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean factsMatch(
        List<FactExpectation> expectedFacts,
        List<FactExpectation> absentFacts,
        TemporalQueryResult result
    ) {
        if (expectedFacts != null) {
            for (FactExpectation expectation : expectedFacts) {
                List<TemporalFactHit> hits = activeHits(result, expectation.relationType(), expectation.objectId());
                if (hits.isEmpty()) {
                    return false;
                }
                if (expectation.amounts() != null && !expectation.amounts().isEmpty()) {
                    Set<Long> actual = hits.stream()
                        .map(hit -> hit.attributes().get("amount"))
                        .filter(Number.class::isInstance)
                        .map(value -> ((Number) value).longValue())
                        .collect(Collectors.toCollection(LinkedHashSet::new));
                    Set<Long> wanted = expectation.amounts().stream()
                        .map(Number::longValue)
                        .collect(Collectors.toCollection(LinkedHashSet::new));
                    if (!actual.equals(wanted)) {
                        return false;
                    }
                }
            }
        }
        if (absentFacts != null) {
            for (FactExpectation expectation : absentFacts) {
                if (!activeHits(result, expectation.relationType(), expectation.objectId()).isEmpty()) {
                    return false;
                }
            }
        }
        return true;
    }

    private static List<TemporalFactHit> activeHits(
        TemporalQueryResult result,
        String relationType,
        String objectId
    ) {
        return result.facts().stream()
            .filter(fact -> relationType.equals(fact.relationType()))
            .flatMap(fact -> fact.hits().stream())
            .filter(hit -> !hit.auditOnly())
            .filter(hit -> objectId == null || objectId.equals(participant(hit, AssertionParticipant.OBJECT)))
            .toList();
    }

    private static String participant(TemporalFactHit hit, String role) {
        return hit.participants().stream()
            .filter(participant -> role.equals(participant.role()))
            .map(participant -> participant.entityId())
            .findFirst()
            .orElse(null);
    }

    private static String detail(QuerySpec query, TemporalQueryResult result) {
        TemporalQueryEcho echo = result.echo();
        return "facts=" + result.facts().size()
            + ", documents=" + result.documents().size()
            + ", noInForceDocument=" + echo.noInForceDocument()
            + ", unknownExcluded=" + echo.unknownExcluded()
            + (query.expect() == null ? "" : ", expected=" + query.expect());
    }

    private static boolean contains(Instant from, Instant to, Instant instant) {
        return (from == null || !instant.isBefore(from)) && (to == null || instant.isBefore(to));
    }

    private static boolean overlaps(Instant from, Instant to, Instant rangeFrom, Instant rangeTo) {
        return (to == null || rangeFrom.isBefore(to)) && (from == null || from.isBefore(rangeTo));
    }

    private static String ratio(double value) {
        return String.format(Locale.ROOT, "%.4f", value);
    }

    private static void seedDocument(InMemoryDocumentValidityStore store, Dataset dataset, DocumentSpec spec) {
        DocumentType type = spec.type() == null ? DocumentType.POLICY : DocumentType.valueOf(spec.type());
        store.upsert(new DocumentValidity(
            dataset.workspace(),
            spec.id(),
            dataset.family(),
            dataset.topic(),
            type,
            spec.title(),
            spec.issuer() == null ? "Changzhou Housing Fund Center" : spec.issuer(),
            spec.jurisdiction() == null ? "Changzhou" : spec.jurisdiction(),
            spec.number(),
            null,
            spec.publishedAt(),
            List.of(),
            TimePrecision.DAY,
            "Asia/Shanghai",
            false,
            DocumentStatus.DRAFT,
            0L,
            null,
            null,
            List.of(),
            "chunk-" + spec.id()
        ));
        long sequence = 1L;
        for (EventSpec event : spec.events() == null ? List.<EventSpec>of() : spec.events()) {
            store.appendEvent(new DocumentLifecycleEvent(
                event.id(),
                dataset.workspace(),
                spec.id(),
                sequence++,
                "key-" + event.id(),
                DocumentEventType.valueOf(event.type()),
                event.effectiveAt(),
                null,
                event.recordedAt(),
                event.effectiveAt() == null ? TimePrecision.UNKNOWN : TimePrecision.DAY,
                spec.id(),
                null,
                false,
                null,
                List.of(),
                Boolean.TRUE.equals(event.validityUnknown()),
                null,
                "temporal-eval"
            ));
        }
    }

    private static void seedAssertion(
        InMemoryDocumentValidityStore documents,
        InMemoryRelationAssertionStore assertions,
        Dataset dataset,
        AssertionSpec spec
    ) {
        Directionality directionality = spec.directionality() == null
            ? Directionality.DIRECTED
            : Directionality.valueOf(spec.directionality());
        List<AssertionParticipant> participants = List.of(
            new AssertionParticipant(
                AssertionParticipant.SUBJECT,
                spec.subject(),
                0,
                spec.subjectType() == null ? "Entity" : spec.subjectType()),
            new AssertionParticipant(
                AssertionParticipant.OBJECT,
                spec.object(),
                1,
                spec.objectType() == null ? "Entity" : spec.objectType())
        );
        var builder = RelationAssertion.builder()
            .assertionId(spec.id())
            .factId(FactIdentity.factId(dataset.workspace(), spec.relationType(), directionality, participants))
            .idempotencyKey("idem-" + dataset.workspace() + "-" + spec.id())
            .workspaceId(dataset.workspace())
            .ontologyVersion("eval-ontology-v1")
            .relationType(spec.relationType())
            .directionality(directionality)
            .participants(participants)
            .timeKind(spec.timeKind() == null ? TimeKind.STATE : TimeKind.valueOf(spec.timeKind()))
            .timePrecision(spec.timePrecision() == null ? TimePrecision.DAY : TimePrecision.valueOf(spec.timePrecision()))
            .timeUnknown(Boolean.TRUE.equals(spec.timeUnknown()))
            .recordedAt(spec.recordedAt())
            .confidence(spec.confidence() == null ? 0.95d : spec.confidence())
            .description("temporal evaluation fact " + spec.id())
            .attributes(spec.attributes() == null ? Map.of() : spec.attributes())
            .evidence(List.of(new AssertionEvidence(
                "chunk-" + spec.id(),
                spec.sourceDocumentId(),
                "quote for " + spec.id(),
                0,
                8,
                0.95d,
                "docs/" + spec.id() + ".txt")))
            .projectedEdgeId(FactIdentity.edgeId(
                dataset.workspace(), spec.relationType(), directionality, spec.subject(), spec.object()))
            .projectionState(ProjectionState.PROJECTED);
        if (spec.validFrom() != null) {
            builder.validFrom(spec.validFrom());
        }
        if (spec.validTo() != null) {
            builder.validTo(spec.validTo());
        }
        if (spec.supersedes() != null && !spec.supersedes().isEmpty()) {
            builder.supersedesAssertionIds(spec.supersedes());
        }
        if (spec.sourceDocumentId() != null) {
            builder.sourceDocumentId(spec.sourceDocumentId());
            if (spec.sourceProvisionId() != null) {
                builder.sourceProvisionId(spec.sourceProvisionId());
            }
        }
        ValiditySource source = spec.validitySource() == null
            ? (spec.sourceDocumentId() == null ? ValiditySource.ASSERTION_ONLY : ValiditySource.DOCUMENT_ONLY)
            : ValiditySource.valueOf(spec.validitySource());
        builder.validitySource(source);
        if (source.isDocumentScoped() && spec.sourceDocumentId() != null) {
            DocumentValidity document = documents.findAsOf(
                dataset.workspace(), spec.sourceDocumentId(), spec.recordedAt()).orElseThrow();
            builder.documentValiditySnapshot(DocumentValiditySnapshot.of(document, spec.recordedAt()));
            builder.documentLifecycleEventId(firstPublishEventId(dataset, spec.sourceDocumentId()));
        }
        assertions.append(builder.build());
        if (spec.retractedAt() != null) {
            assertions.markRetracted(
                dataset.workspace(),
                spec.id(),
                spec.retractedAt(),
                spec.retractionReason() == null ? "retracted by evaluation dataset" : spec.retractionReason());
        }
    }

    private static String firstPublishEventId(Dataset dataset, String documentId) {
        return dataset.documents().stream()
            .filter(document -> document.id().equals(documentId))
            .flatMap(document -> document.events() == null ? List.<EventSpec>of().stream() : document.events().stream())
            .filter(event -> "PUBLISH".equals(event.type()))
            .map(EventSpec::id)
            .findFirst()
            .orElse("publish-" + documentId);
    }

    public record Report(
        String dataset,
        String workspace,
        String generatedAt,
        double baselineTemporalAnswerAccuracy,
        double temporalAnswerAccuracy,
        boolean passed,
        List<Metric> metrics,
        List<QueryOutcome> queries
    ) {
    }

    public record Metric(String name, double value, double threshold, boolean pass, String detail) {
    }

    public record QueryOutcome(String id, String category, boolean pass, String detail) {
    }

    record Dataset(
        int schemaVersion,
        String workspace,
        String description,
        Instant now,
        String family,
        String topic,
        List<DocumentSpec> documents,
        List<AssertionSpec> assertions,
        List<CardinalityRuleSpec> cardinalityRules,
        List<VersionChainSpec> versionChains,
        List<QuerySpec> queries,
        Map<String, Double> gates
    ) {
        Dataset {
            documents = documents == null ? List.of() : List.copyOf(documents);
            assertions = assertions == null ? List.of() : List.copyOf(assertions);
            cardinalityRules = cardinalityRules == null ? List.of() : List.copyOf(cardinalityRules);
            versionChains = versionChains == null ? List.of() : List.copyOf(versionChains);
            queries = queries == null ? List.of() : List.copyOf(queries);
            gates = gates == null ? Map.of() : Map.copyOf(gates);
        }
    }

    record DocumentSpec(
        String id,
        String title,
        String number,
        String issuer,
        String jurisdiction,
        String type,
        Instant publishedAt,
        Boolean validityDeterminableExpected,
        List<EventSpec> events
    ) {
    }

    record EventSpec(String id, String type, Instant effectiveAt, Instant recordedAt, Boolean validityUnknown) {
    }

    record AssertionSpec(
        String id,
        String relationType,
        String directionality,
        String subject,
        String subjectType,
        String object,
        String objectType,
        Instant validFrom,
        Instant validTo,
        Instant recordedAt,
        String timeKind,
        String timePrecision,
        Boolean timeUnknown,
        String validitySource,
        String sourceDocumentId,
        String sourceProvisionId,
        Map<String, Object> attributes,
        Double confidence,
        Boolean requiredTimeAnnotation,
        List<String> supersedes,
        Instant retractedAt,
        String retractionReason
    ) {
    }

    record CardinalityRuleSpec(String relationType, String subject, String cardinality) {
    }

    record VersionChainSpec(String newAssertion, String oldAssertion) {
    }

    record QuerySpec(
        String id,
        String category,
        Instant asOf,
        Instant knownAsOf,
        Instant from,
        Instant to,
        Boolean documentScope,
        String documentStatusFilter,
        String documentSelection,
        String timeUnknownPolicy,
        Boolean includeSuperseded,
        Expected expect
    ) {
    }

    record Expected(
        List<FactExpectation> facts,
        List<FactExpectation> absentFacts,
        List<String> documents,
        List<String> absentDocuments,
        Boolean noInForceDocument,
        Boolean latestInGroup,
        Map<String, List<List<Instant>>> documentWindows,
        Map<String, String> statuses,
        Integer unknownExcluded,
        List<String> relatedInForceDocuments,
        List<FactStatusExpectation> factStatuses,
        List<ConflictExpectation> conflicts,
        List<SupersededExpectation> supersededHits
    ) {
    }

    record FactExpectation(String relationType, String objectId, List<Number> amounts) {
    }

    record FactStatusExpectation(String relationType, String objectId, String status) {
    }

    record ConflictExpectation(String relationType, String subject) {
    }

    record SupersededExpectation(String assertionId, List<String> supersededBy, Boolean auditOnly) {
    }

    private record CitationMetrics(
        double strictRate,
        double defaultDocumentRate,
        double defaultAssertionRate,
        double inForceAccuracy,
        long documentScopedCitations,
        long staleDocumentScopedCitations,
        long assertionOnlyFromRepealedSources
    ) {
    }

    private record CardinalityMetrics(
        double precision,
        double recall,
        long truePositives,
        long falsePositives,
        long falseNegatives
    ) {
    }

    private record Determinability(double rate, long matches, long total) {
    }

    private record Hallucination(double rate, long mismatches, long total) {
    }

    private static final class SeededStore {
        final InMemoryDocumentValidityStore documents = new InMemoryDocumentValidityStore();
        final InMemoryRelationAssertionStore assertions = new InMemoryRelationAssertionStore();

        SeededStore(Dataset dataset) {
            for (DocumentSpec document : dataset.documents()) {
                seedDocument(documents, dataset, document);
            }
            for (AssertionSpec assertion : dataset.assertions()) {
                seedAssertion(documents, assertions, dataset, assertion);
            }
        }
    }

    /**
     * The legacy path is exactly "no temporal or document filtering"; kept as a named object so the
     * baseline cannot accidentally reuse the temporal query spec.
     */
    private static final class TemporalQuerySpecNone {
        static final io.github.lightrag.temporal.TemporalQuerySpec INSTANCE =
            io.github.lightrag.temporal.TemporalQuerySpec.none();
    }
}
