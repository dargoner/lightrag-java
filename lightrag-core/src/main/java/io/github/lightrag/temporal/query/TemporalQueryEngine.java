package io.github.lightrag.temporal.query;

import io.github.lightrag.temporal.AssertionCursor;
import io.github.lightrag.temporal.AssertionPage;
import io.github.lightrag.temporal.AssertionParticipant;
import io.github.lightrag.temporal.AssertionQuery;
import io.github.lightrag.temporal.AssertionStatus;
import io.github.lightrag.temporal.CompletenessPolicy;
import io.github.lightrag.temporal.DocumentEventType;
import io.github.lightrag.temporal.DocumentLifecycleEvent;
import io.github.lightrag.temporal.DocumentProvisionValidity;
import io.github.lightrag.temporal.DocumentSelection;
import io.github.lightrag.temporal.DocumentSort;
import io.github.lightrag.temporal.DocumentStatusFilter;
import io.github.lightrag.temporal.DocumentValidity;
import io.github.lightrag.temporal.DocumentValiditySnapshot;
import io.github.lightrag.temporal.DocumentValidityStore;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.RecallGuarantee;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationAssertionStore;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalIntervals;
import io.github.lightrag.temporal.TemporalProfile;
import io.github.lightrag.temporal.TemporalQuerySpec;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimeUnknownPolicy;
import io.github.lightrag.temporal.ValiditySource;
import io.github.lightrag.temporal.document.DocumentEndingEvents;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * Reference implementation of the temporal query truth table. Filtering is never relaxed to fill a limit.
 */
public final class TemporalQueryEngine {

    private static final int PAGE_SIZE = 500;
    private static final int EVENT_PAGE_SIZE = 500;
    private static final int MAX_ASSERTIONS = 100_000;
    private static final int MAX_EVENTS = 10_000;

    private final RelationAssertionStore assertions;
    private final DocumentValidityStore documentValidityStore;

    public TemporalQueryEngine(RelationAssertionStore assertions, DocumentValidityStore documentValidityStore) {
        this.assertions = Objects.requireNonNull(assertions, "assertions");
        this.documentValidityStore = documentValidityStore;
    }

    public TemporalQueryResult execute(
        String workspaceId,
        TemporalQuerySpec spec,
        Instant queryStartedAt,
        Map<String, TemporalProfile> profiles,
        Function<String, String> aliasResolver
    ) {
        return run(workspaceId, spec, queryStartedAt, profiles, aliasResolver);
    }

    /**
     * Selects the alias snapshot at {@code knownAsOf ?? queryStartedAt}. The provider is the only
     * supported way to reproduce pre-merge identity: a fixed resolver cannot answer two different
     * transaction times from one query engine.
     */
    public TemporalQueryResult executeWithAliasSnapshots(
        String workspaceId,
        TemporalQuerySpec spec,
        Instant queryStartedAt,
        Map<String, TemporalProfile> profiles,
        AliasSnapshotProvider aliasSnapshots
    ) {
        Objects.requireNonNull(queryStartedAt, "queryStartedAt");
        Instant knownAsOf = (spec == null ? TemporalQuerySpec.none() : spec)
            .effectiveKnownAsOf(queryStartedAt);
        Function<String, String> resolver = aliasSnapshots == null
            ? Function.identity()
            : aliasSnapshots.at(knownAsOf);
        return run(workspaceId, spec, queryStartedAt, profiles, resolver);
    }

    private TemporalQueryResult run(
        String workspaceId,
        TemporalQuerySpec spec,
        Instant queryStartedAt,
        Map<String, TemporalProfile> profiles,
        Function<String, String> aliasResolver
    ) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(queryStartedAt, "queryStartedAt");
        TemporalQuerySpec effectiveSpec = spec == null ? TemporalQuerySpec.none() : spec;
        Map<String, TemporalProfile> profileIndex = profiles == null ? Map.of() : Map.copyOf(profiles);
        Function<String, String> aliases = aliasResolver == null ? Function.identity() : aliasResolver;

        Instant knownAsOf = effectiveSpec.effectiveKnownAsOf(queryStartedAt);
        Instant asOf = effectiveSpec.effectiveAsOf(queryStartedAt);
        boolean point = effectiveSpec.isPointQuery();
        boolean range = effectiveSpec.hasRange();
        boolean legacy = effectiveSpec.disablesAllFilters();

        boolean[] loadedCompleteness = new boolean[1];
        List<RelationAssertion> visible = loadAssertions(workspaceId, knownAsOf, effectiveSpec.includeSuperseded(), loadedCompleteness);
        boolean assertionsComplete = loadedCompleteness[0];
        boolean[] chainCompleteness = new boolean[]{true};
        List<RelationAssertion> chainAssertions = effectiveSpec.includeSuperseded()
            ? visible
            : loadAssertions(workspaceId, knownAsOf, true, chainCompleteness);
        boolean chainComplete = effectiveSpec.includeSuperseded() || chainCompleteness[0];
        Map<String, List<String>> supersededBy = new LinkedHashMap<>();
        for (RelationAssertion assertion : chainAssertions) {
            for (String predecessorId : assertion.supersedesAssertionIds()) {
                supersededBy.computeIfAbsent(predecessorId, ignored -> new ArrayList<>())
                    .add(assertion.assertionId());
            }
        }
        boolean[] documentIndexCompleteness = new boolean[]{true};
        Map<String, DocumentValidity> documentViews = documentIndex(workspaceId, knownAsOf, documentIndexCompleteness);
        boolean documentAware = documentAware(effectiveSpec);
        boolean[] eligibleCompleteness = new boolean[]{true};
        Set<String> eligibleDocuments = eligibleDocumentIds(
            workspaceId, effectiveSpec, knownAsOf, asOf, eligibleCompleteness
        );
        boolean[] documentScanCompleteness = new boolean[]{true};
        Map<String, List<DocumentProvisionValidity>> provisionCache = new LinkedHashMap<>();
        List<String> truncationReasons = new ArrayList<>();
        int filteredOut = 0;
        int unknownExcluded = 0;
        List<RelationAssertion> selected = new ArrayList<>();
        for (RelationAssertion assertion : visible) {
            TemporalProfile profile = profileIndex.get(normalize(assertion.relationType()));
            ValiditySource source = profile == null ? assertion.validitySource() : profile.validitySource();
            if (!legacy && effectiveSpec.timeAxis() != io.github.lightrag.temporal.TimeAxis.TRANSACTION) {
                if (effectiveSpec.timeUnknownPolicy() == TimeUnknownPolicy.REQUIRE && !assertion.timeUnknown()) {
                    filteredOut++;
                    continue;
                }
                if (!effectiveSpec.timeKinds().isEmpty() && !effectiveSpec.timeKinds().contains(assertion.timeKind())) {
                    filteredOut++;
                    continue;
                }
                if (assertion.timeKind() == TimeKind.PLAN
                    && !effectiveSpec.includePlans()
                    && !asOf.isAfter(queryStartedAt)) {
                    filteredOut++;
                    continue;
                }
                if (assertion.timeUnknown()) {
                    if (effectiveSpec.timeUnknownPolicy() == TimeUnknownPolicy.EXCLUDE) {
                        unknownExcluded++;
                        filteredOut++;
                        continue;
                    }
                    // REQUIRE keeps unknown-time assertions; INCLUDE keeps everything, so neither runs window checks.
                } else if (assertion.timeKind() == TimeKind.TIMELESS) {
                    if (effectiveSpec.timeUnknownPolicy() == TimeUnknownPolicy.REQUIRE) {
                        filteredOut++;
                        continue;
                    }
                } else if (source == ValiditySource.DOCUMENT_ONLY) {
                    // Document-only validity is governed by the document windows, which are
                    // evaluated against the live store below; the captured assertion bounds must
                    // not clip a corrected or provision-extended document window.
                } else {
                    boolean hits = point
                        ? assertion.containsValidInstant(asOf)
                        : range
                            ? assertion.overlapsValidRange(effectiveSpec.from(), effectiveSpec.to())
                            : assertion.containsValidInstant(queryStartedAt);
                    if (!hits) {
                        filteredOut++;
                        continue;
                    }
                }
            }
            if (!legacy && source.isDocumentScoped()) {
                String documentId = firstDocumentId(assertion);
                if (documentAware && (documentId == null
                    || (eligibleDocuments != null && !eligibleDocuments.contains(documentId)))) {
                    filteredOut++;
                    continue;
                }
                DocumentValidity document = documentId == null ? null : documentViews.get(documentId);
                DocumentValiditySnapshot snapshot = assertion.documentValiditySnapshot();
                if (document == null && snapshot == null) {
                    if (effectiveSpec.documentStatusFilter() == DocumentStatusFilter.IN_FORCE) {
                        filteredOut++;
                        continue;
                    }
                } else {
                    boolean inForce = documentInForce(
                        workspaceId, documentId, assertion.sourceProvisionId(), document, snapshot,
                        knownAsOf, point, range, asOf, queryStartedAt,
                        effectiveSpec.from(), effectiveSpec.to(), provisionCache
                    );
                    DocumentStatusFilter statusFilter = effectiveSpec.documentStatusFilter();
                    if (statusFilter == DocumentStatusFilter.IN_FORCE && !inForce) {
                        filteredOut++;
                        continue;
                    }
                    if (statusFilter == DocumentStatusFilter.REPEALED) {
                        // A range is repealed when an ending event takes effect inside it, even if
                        // the document was still in force earlier in the same range. A point (or
                        // the implicit current point) is repealed only when it is no longer in
                        // force and an ending event is already effective by that point.
                        boolean ended = range
                            ? hasEndingEvent(workspaceId, documentId, knownAsOf, null,
                                effectiveSpec.from(), effectiveSpec.to(), documentScanCompleteness)
                            : hasEndingEvent(workspaceId, documentId, knownAsOf, asOf, null, null,
                                documentScanCompleteness);
                        if (range ? !ended : (inForce || !ended)) {
                            filteredOut++;
                            continue;
                        }
                    }
                }
            }
            selected.add(assertion);
        }

        DocumentComputation documents = computeDocuments(
            workspaceId, effectiveSpec, queryStartedAt, knownAsOf, asOf, truncationReasons,
            documentMetadata(workspaceId, selected), documentScanCompleteness
        );

        Map<String, List<RelationAssertion>> grouped = new LinkedHashMap<>();
        Map<String, String> groupRelation = new LinkedHashMap<>();
        for (RelationAssertion assertion : selected) {
            String groupId;
            try {
                groupId = FactIdentity.factGroupId(
                    workspaceId,
                    assertion.relationType(),
                    assertion.directionality(),
                    assertion.participants(),
                    aliases
                );
            } catch (TemporalValidationException exception) {
                // A structurally invalid assertion cannot form a group; alias-cycle detection is a
                // different failure and must not be masked by falling back to the source factId.
                if (TemporalDiagnostics.TEMPORAL_ALIAS_CYCLE.equals(exception.code())) {
                    throw exception;
                }
                groupId = assertion.factId();
            }
            grouped.computeIfAbsent(groupId, key -> new ArrayList<>()).add(assertion);
            groupRelation.putIfAbsent(groupId, assertion.relationType());
        }

        List<TemporalFactView> facts = new ArrayList<>(grouped.size());
        for (Map.Entry<String, List<RelationAssertion>> entry : grouped.entrySet()) {
            facts.add(buildFactView(workspaceId, entry.getKey(), groupRelation.get(entry.getKey()),
                entry.getValue(), asOf, knownAsOf, supersededBy));
        }
        facts.sort(Comparator.comparingDouble(TemporalFactView::score).reversed()
            .thenComparing(TemporalFactView::factGroupId));
        int factLimit = effectiveSpec.factTopK() > 0 ? effectiveSpec.factTopK() : Integer.MAX_VALUE;
        boolean factTruncated = facts.size() > factLimit;
        if (factTruncated) {
            facts = new ArrayList<>(facts.subList(0, factLimit));
            truncationReasons.add("TOP_K");
        }
        if (!assertionsComplete && !truncationReasons.contains("ASSERTION_SCAN_LIMIT")) {
            truncationReasons.add("ASSERTION_SCAN_LIMIT");
        }
        if (!chainComplete && !truncationReasons.contains("ASSERTION_SCAN_LIMIT")) {
            truncationReasons.add("ASSERTION_SCAN_LIMIT");
        }
        boolean documentsScanned = documentIndexCompleteness[0] && eligibleCompleteness[0]
            && documentScanCompleteness[0];
        if (!documentsScanned && !truncationReasons.contains("DOCUMENT_SCAN_LIMIT")) {
            truncationReasons.add("DOCUMENT_SCAN_LIMIT");
        }

        boolean scanComplete = assertionsComplete && chainComplete && documentsScanned;
        boolean candidatesComplete = scanComplete && documents.candidatesComplete()
            && !factTruncated && !documents.truncated();
        boolean truncated = factTruncated || documents.truncated() || !scanComplete;
        boolean minResultMissed = effectiveSpec.minResultsAfterFilter() > 0 && facts.size() < effectiveSpec.minResultsAfterFilter();
        List<String> diagnostics = new ArrayList<>(documents.diagnostics());
        if (minResultMissed) {
            diagnostics.add("MIN_RESULTS_AFTER_FILTER_NOT_MET");
        }
        if (!documents.candidatesComplete()) {
            diagnostics.add("DOCUMENT_CANDIDATES_INCOMPLETE");
        }

        TemporalQueryEcho echo = new TemporalQueryEcho(
            effectiveSpec.asOf(),
            effectiveSpec.knownAsOf(),
            effectiveSpec.from(),
            effectiveSpec.to(),
            effectiveSpec.anchorTime(),
            queryStartedAt,
            effectiveSpec.timeUnknownPolicy(),
            effectiveSpec.documentStatusFilter(),
            effectiveSpec.documentSelection(),
            effectiveSpec.documentSort(),
            effectiveSpec.documentScope(),
            effectiveSpec.documentTypes(),
            timeInterpretation(effectiveSpec, asOf),
            documents.noInForceDocument(),
            filteredOut + documents.filteredOut(), // assertions filtered individually plus documents filtered by status/scope
            unknownExcluded,
            false,
            documents.candidatesTotal(),
            documents.views().size(),
            candidatesComplete,
            truncated,
            truncationReasons,
            candidatesComplete ? RecallGuarantee.CANDIDATES_COMPLETE : RecallGuarantee.NONE,
            documents.scopeUnknownValidityDocumentCount(),
            documents.scopeUnknownValidityDocumentCount() > 0,
            documents.relatedInForceDocumentIds(),
            effectiveSpec.completeness(),
            diagnostics
        );
        return new TemporalQueryResult(facts, documents.views(), echo);
    }

    private List<RelationAssertion> loadAssertions(
        String workspaceId,
        Instant knownAsOf,
        boolean includeSuperseded,
        boolean[] completeness
    ) {
        List<RelationAssertion> result = new ArrayList<>();
        AssertionCursor cursor = AssertionCursor.start();
        Set<String> visitedCursors = new HashSet<>();
        AssertionQuery query = new AssertionQuery(knownAsOf, includeSuperseded, null, Set.of(), null, null, true);
        boolean complete = false;
        while (result.size() < MAX_ASSERTIONS) {
            AssertionPage page = assertions.findAll(workspaceId, query, cursor, PAGE_SIZE);
            result.addAll(page.items());
            if (!page.hasMore()) {
                complete = true;
                break;
            }
            String next = page.nextCursor();
            if (next == null || !visitedCursors.add(next)) {
                // The store claims more rows but offers no usable continuation (missing, repeated,
                // or cycling); do not report a complete scan.
                break;
            }
            cursor = new AssertionCursor(next);
        }
        if (completeness != null) {
            completeness[0] = complete;
        }
        return result;
    }

    private Map<String, DocumentValidity> documentIndex(
        String workspaceId,
        Instant knownAsOf,
        boolean[] completeness
    ) {
        Map<String, DocumentValidity> index = new LinkedHashMap<>();
        if (documentValidityStore == null) {
            return index;
        }
        DocumentValidityStore.DocumentPage page = documentValidityStore.findByWorkspace(
            workspaceId, DocumentStatusFilter.ANY, knownAsOf, null, Integer.MAX_VALUE
        );
        if (completeness != null) {
            completeness[0] = page.complete() && !page.hasMore();
        }
        for (DocumentValidity validity : page.items()) {
            index.put(validity.documentId(), validity);
        }
        return index;
    }

    private static boolean documentAware(TemporalQuerySpec spec) {
        return spec.documentStatusFilter() != DocumentStatusFilter.ANY
            || spec.documentSelection() != DocumentSelection.ALL
            || spec.documentScope() != null
            || !spec.documentTypes().isEmpty()
            || spec.includeDocumentLifecycle();
    }

    /**
     * Returns the documents the query may draw facts from, or {@code null} when the spec does not
     * narrow the document set.
     */
    private Set<String> eligibleDocumentIds(
        String workspaceId,
        TemporalQuerySpec spec,
        Instant knownAsOf,
        Instant asOf,
        boolean[] completeness
    ) {
        if (documentValidityStore == null) {
            return null;
        }
        boolean narrowed = !spec.documentTypes().isEmpty()
            || spec.documentScope() != null
            || spec.documentSelection() == DocumentSelection.LATEST_IN_FORCE;
        if (!narrowed) {
            return null;
        }
        List<DocumentValidity> candidates;
        if (spec.documentSelection() == DocumentSelection.LATEST_IN_FORCE) {
            DocumentValidityStore.DocumentPage page = documentValidityStore.findLatestInForce(
                workspaceId, spec.documentTypes(), asOf, knownAsOf, spec.documentScope(), 0
            );
            candidates = page.items();
            if (completeness != null) {
                completeness[0] = page.complete() && !page.hasMore();
            }
        } else {
            DocumentValidityStore.DocumentPage page = documentValidityStore.findByWorkspace(
                workspaceId, DocumentStatusFilter.ANY, knownAsOf, null, Integer.MAX_VALUE
            );
            candidates = page.items();
            if (completeness != null) {
                completeness[0] = page.complete() && !page.hasMore();
            }
        }
        Set<String> ids = new LinkedHashSet<>();
        for (DocumentValidity validity : candidates) {
            if (!spec.documentTypes().isEmpty() && !spec.documentTypes().contains(validity.documentType())) {
                continue;
            }
            if (spec.documentScope() != null && !spec.documentScope().matches(validity)) {
                continue;
            }
            ids.add(validity.documentId());
        }
        return ids;
    }

    private static String firstDocumentId(RelationAssertion assertion) {
        if (assertion.sourceDocumentId() != null) {
            return assertion.sourceDocumentId();
        }
        for (var evidence : assertion.evidence()) {
            if (evidence.documentId() != null) {
                return evidence.documentId();
            }
        }
        return null;
    }

    private boolean documentInForce(
        String workspaceId,
        String documentId,
        String provisionId,
        DocumentValidity document,
        DocumentValiditySnapshot snapshot,
        Instant knownAsOf,
        boolean point,
        boolean range,
        Instant asOf,
        Instant queryStartedAt,
        Instant from,
        Instant to,
        Map<String, List<DocumentProvisionValidity>> provisionCache
    ) {
        List<TimeInterval> windows;
        if (document != null) {
            windows = document.inForceWindows();
        } else if (snapshot != null) {
            windows = snapshot.inForceWindows();
        } else {
            windows = List.of();
        }
        if (provisionId != null && documentId != null && documentValidityStore != null) {
            List<DocumentProvisionValidity> provisions = provisionCache.computeIfAbsent(
                documentId,
                id -> documentValidityStore.provisionsAsOf(workspaceId, id, knownAsOf)
            );
            for (DocumentProvisionValidity provision : provisions) {
                if (provisionId.equals(provision.provisionId())) {
                    // Non-overriding provision windows are already clipped to the document window;
                    // using them keeps a suspended or repealed provision from staying visible.
                    windows = provision.inForceWindows();
                    break;
                }
            }
        }
        if (point) {
            return TemporalIntervals.anyContains(windows, asOf);
        }
        if (range) {
            return TemporalIntervals.anyOverlaps(windows, from, to);
        }
        return TemporalIntervals.anyContains(windows, queryStartedAt);
    }

    private TemporalFactView buildFactView(
        String workspaceId,
        String factGroupId,
        String relationType,
        List<RelationAssertion> group,
        Instant asOf,
        Instant knownAsOf,
        Map<String, List<String>> supersededBy
    ) {
        List<TemporalFactHit> hits = new ArrayList<>(group.size());
        Set<String> evidenceChunkIds = new LinkedHashSet<>();
        Set<String> edgeIds = new LinkedHashSet<>();
        String ontologyVersion = null;
        List<Map<String, Object>> nonAuditAttributes = new ArrayList<>();
        List<Set<String>> nonAuditAuxRoles = new ArrayList<>();
        double score = 0.0d;
        for (RelationAssertion assertion : group) {
            boolean auditOnly = isClosedBy(assertion, knownAsOf);
            List<ParticipantView> participants = assertion.participants().stream()
                .map(p -> new ParticipantView(p.role(), p.entityId(), p.ordinal(), p.entityType()))
                .toList();
            Set<String> hitEvidence = new LinkedHashSet<>();
            for (var evidence : assertion.evidence()) {
                hitEvidence.add(evidence.chunkId());
                evidenceChunkIds.add(evidence.chunkId());
            }
            if (assertion.projectedEdgeId() != null) {
                edgeIds.add(assertion.projectedEdgeId());
            }
            if (ontologyVersion == null) {
                ontologyVersion = assertion.ontologyVersion();
            }
            boolean documentScoped = assertion.validitySource().isDocumentScoped();
            DocumentValidityView documentView = documentScoped
                ? snapshotView(workspaceId, assertion.documentValiditySnapshot(), asOf, knownAsOf)
                : null;
            hits.add(new TemporalFactHit(
                assertion.assertionId(),
                assertion.factId(),
                assertion.projectedEdgeId(),
                assertion.versionNo(),
                participants,
                assertion.attributes(),
                assertion.validFrom(),
                assertion.validTo(),
                assertion.timeKind(),
                assertion.timePrecision(),
                assertion.timeUnknown(),
                assertion.status(),
                auditOnly,
                supersededBy.getOrDefault(assertion.assertionId(), List.of()),
                assertion.validitySource(),
                documentScoped,
                sourceDocumentIds(assertion),
                assertion.sourceProvisionId(),
                documentView,
                assertion.confidence(),
                List.copyOf(hitEvidence)
            ));
            if (!auditOnly) {
                nonAuditAttributes.add(assertion.attributes());
                Set<String> auxRoles = new TreeSet<>();
                for (AssertionParticipant participant : assertion.participants()) {
                    if (!participant.isIdentityRole()) {
                        auxRoles.add(participant.role() + ":" + normalize(participant.entityId()));
                    }
                }
                nonAuditAuxRoles.add(auxRoles);
                score = Math.max(score, assertion.confidence());
            }
        }
        List<String> conflicts = new ArrayList<>(attributeConflicts(nonAuditAttributes));
        if (new LinkedHashSet<>(nonAuditAuxRoles).size() > 1) {
            conflicts.add("AUXILIARY_ROLES_DIFFER");
        }
        return new TemporalFactView(
            factGroupId,
            relationType,
            hits,
            conflicts,
            List.copyOf(evidenceChunkIds),
            List.copyOf(edgeIds),
            ontologyVersion,
            score
        );
    }

    private static boolean isClosedBy(RelationAssertion assertion, Instant knownAsOf) {
        if (assertion.status() == AssertionStatus.ACTIVE) {
            return false;
        }
        boolean superseded = assertion.supersededAt() != null && !assertion.supersededAt().isAfter(knownAsOf);
        boolean retracted = assertion.retractedAt() != null && !assertion.retractedAt().isAfter(knownAsOf);
        return superseded || retracted;
    }

    private DocumentValidityView snapshotView(
        String workspaceId,
        DocumentValiditySnapshot snapshot,
        Instant asOf,
        Instant knownAsOf
    ) {
        if (snapshot == null) {
            return null;
        }
        DocumentValidity validity = documentValidityStore == null
            ? null
            : documentValidityStore.findAsOf(workspaceId, snapshot.documentId(), knownAsOf).orElse(null);
        return new DocumentValidityView(
            snapshot.documentId(),
            validity == null ? null : validity.documentType(),
            validity == null ? null : validity.title(),
            validity == null ? null : validity.issuer(),
            validity == null ? null : validity.documentNumber(),
            validity == null ? null : validity.versionLabel(),
            snapshot.inForceAt(asOf),
            null,
            false,
            List.of(),
            false,
            TemporalIntervals.earliestFrom(snapshot.inForceWindows()),
            null,
            validity == null ? null : validity.status(),
            snapshot.validityUnknown(),
            null,
            List.of()
        );
    }

    private DocumentComputation computeDocuments(
        String workspaceId,
        TemporalQuerySpec spec,
        Instant queryStartedAt,
        Instant knownAsOf,
        Instant asOf,
        List<String> truncationReasons,
        Set<String> referencedDocuments,
        boolean[] scanCompleteness
    ) {
        List<DocumentValidityView> views = new ArrayList<>();
        List<String> diagnostics = new ArrayList<>();
        if (documentValidityStore == null) {
            return new DocumentComputation(views, false, 0, true, false, 0, 0, 0, List.of(), diagnostics);
        }
        boolean documentAware = documentAware(spec);
        if (!documentAware) {
            for (String documentId : referencedDocuments) {
                DocumentValidity validity = documentValidityStore
                    .findAsOf(workspaceId, documentId, knownAsOf)
                    .orElse(null);
                if (validity != null) {
                    views.add(toView(workspaceId, validity, spec, queryStartedAt, knownAsOf, asOf, false,
                        documentValidityStore.provisionsAsOf(workspaceId, documentId, knownAsOf), scanCompleteness));
                }
            }
            return new DocumentComputation(views, false, views.size(), true, false, 0, views.size(), 0, List.of(), diagnostics);
        }

        boolean point = spec.isPointQuery();
        boolean range = spec.hasRange();
        List<DocumentValidity> candidates;
        boolean pageComplete;
        boolean pageHasMore;
        int total;
        if (spec.documentSelection() == DocumentSelection.LATEST_IN_FORCE) {
            DocumentValidityStore.DocumentPage page = documentValidityStore.findLatestInForce(
                workspaceId, spec.documentTypes(), asOf, knownAsOf, spec.documentScope(), 0
            );
            candidates = new ArrayList<>(page.items());
            pageComplete = page.complete();
            pageHasMore = page.hasMore();
            total = page.totalIfKnown() >= 0 ? page.totalIfKnown() : candidates.size();
        } else if (point && spec.documentStatusFilter() == DocumentStatusFilter.IN_FORCE) {
            DocumentValidityStore.DocumentPage page = documentValidityStore.findInForceAt(
                workspaceId, spec.documentTypes(), asOf, knownAsOf, spec.documentScope(), null, Integer.MAX_VALUE
            );
            candidates = new ArrayList<>(page.items());
            pageComplete = page.complete();
            pageHasMore = page.hasMore();
            total = page.totalIfKnown() >= 0 ? page.totalIfKnown() : candidates.size();
        } else if (range && spec.documentStatusFilter() == DocumentStatusFilter.IN_FORCE) {
            DocumentValidityStore.DocumentPage page = documentValidityStore.findOverlapping(
                workspaceId, spec.documentTypes(), new TimeInterval(spec.from(), spec.to(), null), knownAsOf,
                spec.documentScope(), null, Integer.MAX_VALUE
            );
            candidates = new ArrayList<>(page.items());
            pageComplete = page.complete();
            pageHasMore = page.hasMore();
            total = page.totalIfKnown() >= 0 ? page.totalIfKnown() : candidates.size();
        } else {
            DocumentValidityStore.DocumentPage page = documentValidityStore.findByWorkspace(
                workspaceId, DocumentStatusFilter.ANY, knownAsOf, null, Integer.MAX_VALUE
            );
            candidates = new ArrayList<>(page.items());
            pageComplete = page.complete();
            pageHasMore = page.hasMore();
            total = page.totalIfKnown() >= 0 ? page.totalIfKnown() : candidates.size();
        }
        if ((!pageComplete || pageHasMore) && scanCompleteness != null) {
            scanCompleteness[0] = false;
        }

        List<DocumentValidity> scoped = new ArrayList<>();
        for (DocumentValidity validity : candidates) {
            if (!spec.documentTypes().isEmpty() && !spec.documentTypes().contains(validity.documentType())) {
                continue;
            }
            if (spec.documentScope() != null && !spec.documentScope().matches(validity)) {
                continue;
            }
            List<DocumentProvisionValidity> provisions = documentValidityStore
                .provisionsAsOf(workspaceId, validity.documentId(), knownAsOf);
            if (!matchesDocumentStatus(workspaceId, validity, provisions, spec, knownAsOf, asOf, scanCompleteness)) {
                continue;
            }
            scoped.add(validity);
        }

        if (spec.documentSelection() == DocumentSelection.LATEST_IN_FORCE) {
            DocumentValidityStore.DocumentPage scopePage = documentValidityStore.findInForceAt(
                workspaceId, spec.documentTypes(), asOf, knownAsOf, spec.documentScope(), null, Integer.MAX_VALUE
            );
            if ((!scopePage.complete() || scopePage.hasMore()) && scanCompleteness != null) {
                scanCompleteness[0] = false;
            }
            List<String> related = new ArrayList<>();
            Set<String> selectedIds = new LinkedHashSet<>();
            for (DocumentValidity validity : scoped) {
                selectedIds.add(validity.documentId());
            }
            for (DocumentValidity validity : scopePage.items()) {
                if (!selectedIds.contains(validity.documentId())) {
                    related.add(validity.documentId());
                }
            }
            int scopeUnknown = countScopeUnknown(workspaceId, spec, knownAsOf, asOf, point, range, scanCompleteness);
            List<DocumentValidityView> latestViews = new ArrayList<>();
            for (DocumentValidity validity : scoped) {
                latestViews.add(toView(workspaceId, validity, spec, queryStartedAt, knownAsOf, asOf, true,
                    documentValidityStore.provisionsAsOf(workspaceId, validity.documentId(), knownAsOf), scanCompleteness));
            }
            latestViews = truncateDocuments(latestViews, spec, truncationReasons);
            return new DocumentComputation(
                latestViews,
                latestViews.isEmpty(),
                total,
                pageComplete,
                latestViews.size() < scoped.size(),
                scopeUnknown,
                latestViews.size(),
                Math.max(0, candidates.size() - scoped.size()),
                related,
                diagnostics
            );
        }

        List<DocumentValidityView> resultViews = new ArrayList<>();
        for (DocumentValidity validity : scoped) {
            resultViews.add(toView(workspaceId, validity, spec, queryStartedAt, knownAsOf, asOf, false,
                documentValidityStore.provisionsAsOf(workspaceId, validity.documentId(), knownAsOf), scanCompleteness));
        }
        DocumentSort sort = spec.documentSort();
        if (sort == DocumentSort.EFFECTIVE_FROM_DESC) {
            resultViews.sort(Comparator.comparing(DocumentValidityView::effectiveFrom, Comparator.nullsLast(Comparator.reverseOrder())));
        } else if (sort == DocumentSort.EFFECTIVE_FROM_ASC) {
            resultViews.sort(Comparator.comparing(DocumentValidityView::effectiveFrom, Comparator.nullsLast(Comparator.naturalOrder())));
        }
        int beforeTruncate = resultViews.size();
        resultViews = truncateDocuments(resultViews, spec, truncationReasons);
        int scopeUnknown = countScopeUnknown(workspaceId, spec, knownAsOf, asOf, point, range, scanCompleteness);
        boolean noInForce = spec.documentStatusFilter() == DocumentStatusFilter.IN_FORCE && resultViews.isEmpty();
        return new DocumentComputation(
            resultViews,
            noInForce,
            total,
            pageComplete,
            resultViews.size() < beforeTruncate,
            scopeUnknown,
            resultViews.size(),
            Math.max(0, candidates.size() - scoped.size()),
            List.of(),
            diagnostics
        );
    }

    private List<DocumentValidityView> truncateDocuments(
        List<DocumentValidityView> views,
        TemporalQuerySpec spec,
        List<String> truncationReasons
    ) {
        int limit = spec.documentTopK() > 0 ? spec.documentTopK() : Integer.MAX_VALUE;
        if (views.size() <= limit) {
            return views;
        }
        if (!truncationReasons.contains("TOP_K")) {
            truncationReasons.add("TOP_K");
        }
        return new ArrayList<>(views.subList(0, limit));
    }

    private boolean matchesDocumentStatus(
        String workspaceId,
        DocumentValidity validity,
        List<DocumentProvisionValidity> provisions,
        TemporalQuerySpec spec,
        Instant knownAsOf,
        Instant asOf,
        boolean[] scanCompleteness
    ) {
        DocumentStatusFilter filter = spec.documentStatusFilter();
        if (filter == DocumentStatusFilter.ANY) {
            return true;
        }
        if (spec.isPointQuery() || (!spec.hasRange() && spec.documentSelection() == DocumentSelection.LATEST_IN_FORCE)) {
            boolean inForce = documentInForceAt(validity, provisions, asOf);
            if (filter == DocumentStatusFilter.IN_FORCE) {
                return inForce;
            }
            return !inForce && hasEndingEvent(
                workspaceId, validity.documentId(), knownAsOf, asOf, null, null, scanCompleteness
            );
        }
        if (spec.hasRange()) {
            boolean inForce = documentInForceOverlapping(validity, provisions, spec.from(), spec.to());
            if (filter == DocumentStatusFilter.IN_FORCE) {
                return inForce;
            }
            // Range REPEALED only requires an ending event inside the range; the document may
            // still have been in force earlier in that same range.
            return hasEndingEvent(
                workspaceId, validity.documentId(), knownAsOf, null, spec.from(), spec.to(), scanCompleteness
            );
        }
        boolean inForceNow = documentInForceAt(validity, provisions, asOf);
        if (filter == DocumentStatusFilter.IN_FORCE) {
            return inForceNow;
        }
        // Neither asOf nor from/to was supplied: treat the request time as the implicit point so a
        // future repeal cannot satisfy a current query and a natural expiry is not "repealed".
        return !inForceNow && hasEndingEvent(
            workspaceId, validity.documentId(), knownAsOf, asOf, null, null, scanCompleteness
        );
    }

    private static boolean documentInForceAt(
        DocumentValidity validity,
        List<DocumentProvisionValidity> provisions,
        Instant at
    ) {
        if (validity.inForceAt(at)) {
            return true;
        }
        for (DocumentProvisionValidity provision : provisions) {
            if (provision.overrideDocumentWindow() && provision.inForceAt(at)) {
                return true;
            }
        }
        return false;
    }

    private static boolean documentInForceOverlapping(
        DocumentValidity validity,
        List<DocumentProvisionValidity> provisions,
        Instant from,
        Instant to
    ) {
        if (validity.inForceOverlapping(from, to)) {
            return true;
        }
        for (DocumentProvisionValidity provision : provisions) {
            if (provision.overrideDocumentWindow()
                && TemporalIntervals.anyOverlaps(provision.inForceWindows(), from, to)) {
                return true;
            }
        }
        return false;
    }

    private static List<TimeInterval> documentDisplayWindows(
        DocumentValidity validity,
        List<DocumentProvisionValidity> provisions
    ) {
        List<TimeInterval> windows = new ArrayList<>(validity.inForceWindows());
        for (DocumentProvisionValidity provision : provisions) {
            if (provision.overrideDocumentWindow()) {
                windows.addAll(provision.inForceWindows());
            }
        }
        return TemporalIntervals.merge(windows);
    }

    /**
     * True when a repeal/supersede event takes effect inside the queried window. {@code pointAt}
     * matches endings at or before the point; a range matches endings at or after {@code rangeFrom}
     * and before {@code rangeTo}; both null matches any ending.
     */
    private boolean hasEndingEvent(
        String workspaceId,
        String documentId,
        Instant knownAsOf,
        Instant pointAt,
        Instant rangeFrom,
        Instant rangeTo,
        boolean[] completeness
    ) {
        if (documentValidityStore == null || documentId == null) {
            return false;
        }
        List<DocumentLifecycleEvent> events = loadEvents(workspaceId, documentId, knownAsOf, completeness);
        return DocumentEndingEvents.hasEndingEvent(events, knownAsOf, pointAt, rangeFrom, rangeTo);
    }

    /**
     * Reads every lifecycle event visible at {@code knownAsOf}, paging by sequence so a later repeals
     * or correction is never silently dropped. Exhausting the hard cap marks the scan incomplete.
     */
    private List<DocumentLifecycleEvent> loadEvents(
        String workspaceId,
        String documentId,
        Instant knownAsOf,
        boolean[] completeness
    ) {
        List<DocumentLifecycleEvent> result = new ArrayList<>();
        // The store's cursor is exclusive and stores number the first event 0, so a full scan must
        // start below the first possible sequence.
        long cursor = -1L;
        while (result.size() < MAX_EVENTS) {
            List<DocumentLifecycleEvent> page = documentValidityStore.events(
                workspaceId, documentId, knownAsOf, cursor, EVENT_PAGE_SIZE
            );
            result.addAll(page);
            if (page.size() < EVENT_PAGE_SIZE) {
                return result;
            }
            long lastSequence = page.get(page.size() - 1).sequence();
            if (lastSequence <= cursor) {
                if (completeness != null) {
                    completeness[0] = false;
                }
                return result;
            }
            cursor = lastSequence;
        }
        // There may be more events beyond the cap; callers must not claim completeness.
        if (completeness != null) {
            completeness[0] = false;
        }
        return result;
    }

    private DocumentValidityView toView(
        String workspaceId,
        DocumentValidity validity,
        TemporalQuerySpec spec,
        Instant queryStartedAt,
        Instant knownAsOf,
        Instant asOf,
        boolean latest,
        List<DocumentProvisionValidity> provisions,
        boolean[] scanCompleteness
    ) {
        List<TimeInterval> displayWindows = documentDisplayWindows(validity, provisions);
        Boolean inForceAt = spec.isPointQuery() || spec.documentSelection() == DocumentSelection.LATEST_IN_FORCE
            ? documentInForceAt(validity, provisions, asOf)
            : null;
        Boolean inForceInRange = spec.hasRange()
            ? documentInForceOverlapping(validity, provisions, spec.from(), spec.to())
            : null;
        List<TimeInterval> overlapping = List.of();
        Instant effectiveFrom = null;
        Instant effectiveTo = null;
        if (spec.hasRange()) {
            List<TimeInterval> hits = new ArrayList<>();
            for (TimeInterval window : displayWindows) {
                if (window.overlaps(spec.from(), spec.to())) {
                    hits.add(window);
                }
            }
            overlapping = List.copyOf(hits);
            if (!hits.isEmpty()) {
                effectiveFrom = hits.get(0).from();
                effectiveTo = hits.get(0).to();
            }
        } else {
            for (TimeInterval window : displayWindows) {
                if (window.contains(asOf)) {
                    effectiveFrom = window.from();
                    effectiveTo = window.to();
                    break;
                }
            }
            if (effectiveFrom == null) {
                effectiveFrom = TemporalIntervals.earliestFrom(displayWindows);
            }
        }
        List<DocumentLifecycleEventView> lifecycle = spec.includeDocumentLifecycle()
            ? loadEvents(workspaceId, validity.documentId(), knownAsOf, scanCompleteness).stream()
                .map(event -> new DocumentLifecycleEventView(
                    event.eventId(),
                    event.eventType(),
                    event.effectiveAt(),
                    event.effectiveTo(),
                    event.recordedAt(),
                    event.sourceDocumentId(),
                    event.targetProvisionId(),
                    event.correctsEventId(),
                    event.validityUnknown(),
                    event.reason()
                ))
                .toList()
            : List.of();
        return new DocumentValidityView(
            validity.documentId(),
            validity.documentType(),
            validity.title(),
            validity.issuer(),
            validity.documentNumber(),
            validity.versionLabel(),
            inForceAt,
            inForceInRange,
            validity.inForceAt(queryStartedAt),
            overlapping,
            latest,
            effectiveFrom,
            effectiveTo,
            validity.status(),
            validity.validityUnknown(),
            null,
            lifecycle
        );
    }

    private int countScopeUnknown(
        String workspaceId,
        TemporalQuerySpec spec,
        Instant knownAsOf,
        Instant asOf,
        boolean point,
        boolean range,
        boolean[] scanCompleteness
    ) {
        DocumentValidityStore.DocumentPage page = documentValidityStore.findByWorkspace(
            workspaceId, DocumentStatusFilter.ANY, knownAsOf, null, MAX_EVENTS
        );
        if ((!page.complete() || page.hasMore()) && scanCompleteness != null) {
            scanCompleteness[0] = false;
        }
        int count = 0;
        for (DocumentValidity validity : page.items()) {
            if (!validity.validityUnknown()) {
                continue;
            }
            if (!spec.documentTypes().isEmpty() && !spec.documentTypes().contains(validity.documentType())) {
                continue;
            }
            if (spec.documentScope() != null && !spec.documentScope().matches(validity)) {
                continue;
            }
            boolean knownHit = point
                ? validity.inForceAt(asOf)
                : range
                    ? validity.inForceOverlapping(spec.from(), spec.to())
                    : validity.inForceAt(asOf);
            if (knownHit) {
                continue;
            }
            Instant boundary = earliestKnownBoundary(workspaceId, validity.documentId(), knownAsOf, scanCompleteness);
            boolean beforeKnownStart = point
                ? asOf.isBefore(boundary == null ? Instant.MAX : boundary)
                : range
                    ? boundary == null || spec.from().isBefore(boundary)
                    : boundary != null && asOf.isBefore(boundary);
            if (boundary == null || beforeKnownStart) {
                count++;
            }
        }
        return count;
    }

    private Instant earliestKnownBoundary(
        String workspaceId,
        String documentId,
        Instant knownAsOf,
        boolean[] completeness
    ) {
        List<DocumentLifecycleEvent> events = loadEvents(workspaceId, documentId, knownAsOf, completeness);
        Map<String, Instant> patchedStarts = new LinkedHashMap<>();
        Map<String, Instant> patchedEnds = new LinkedHashMap<>();
        List<DocumentLifecycleEvent> corrections = events.stream()
            .filter(event -> event.eventType() == DocumentEventType.CORRECT)
            .sorted(Comparator.comparing(DocumentLifecycleEvent::recordedAt)
                .thenComparingLong(DocumentLifecycleEvent::sequence)
                .thenComparing(DocumentLifecycleEvent::eventId))
            .toList();
        for (DocumentLifecycleEvent correction : corrections) {
            for (var patch : correction.corrections()) {
                Instant value = parseInstant(patch.newValueJson());
                if ("effectiveAt".equals(patch.field())) {
                    // A null correction clears the original start; keep the key so the stale value is not reused.
                    patchedStarts.put(correction.correctsEventId(), value);
                } else if ("effectiveTo".equals(patch.field())) {
                    patchedEnds.put(correction.correctsEventId(), value);
                }
            }
        }
        Instant boundary = null;
        for (DocumentLifecycleEvent event : events) {
            if (!event.isDocumentScoped() || event.eventType() == DocumentEventType.CORRECT) {
                continue;
            }
            Instant start = patchedStarts.containsKey(event.eventId()) ? patchedStarts.get(event.eventId()) : event.effectiveAt();
            Instant end = patchedEnds.containsKey(event.eventId()) ? patchedEnds.get(event.eventId()) : event.effectiveTo();
            if (start != null && (boundary == null || start.isBefore(boundary))) {
                boundary = start;
            }
            if (end != null && (boundary == null || end.isBefore(boundary))) {
                boundary = end;
            }
        }
        return boundary;
    }

    private static Instant parseInstant(String json) {
        if (json == null) {
            return null;
        }
        String value = json.strip();
        if (value.isEmpty() || "null".equals(value)) {
            return null;
        }
        if (value.startsWith("\"") && value.endsWith("\"") && value.length() >= 2) {
            value = value.substring(1, value.length() - 1);
        }
        try {
            return Instant.parse(value);
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private Set<String> documentMetadata(String workspaceId, List<RelationAssertion> assertions) {
        Set<String> ids = new LinkedHashSet<>();
        for (RelationAssertion assertion : assertions) {
            ids.addAll(sourceDocumentIds(assertion));
        }
        ids.remove(null);
        return ids;
    }

    private static List<String> sourceDocumentIds(RelationAssertion assertion) {
        Set<String> ids = new LinkedHashSet<>();
        if (assertion.sourceDocumentId() != null) {
            ids.add(assertion.sourceDocumentId());
        }
        for (var evidence : assertion.evidence()) {
            if (evidence.documentId() != null) {
                ids.add(evidence.documentId());
            }
        }
        return List.copyOf(ids);
    }

    private static List<String> attributeConflicts(List<Map<String, Object>> attributes) {
        if (attributes.size() < 2) {
            return List.of();
        }
        Set<String> keys = new LinkedHashSet<>();
        for (Map<String, Object> map : attributes) {
            keys.addAll(map.keySet());
        }
        List<String> conflicts = new ArrayList<>();
        for (String key : keys) {
            Set<String> values = new LinkedHashSet<>();
            boolean missing = false;
            for (Map<String, Object> map : attributes) {
                if (!map.containsKey(key)) {
                    missing = true;
                } else {
                    values.add(String.valueOf(map.get(key)));
                }
            }
            if (missing || values.size() > 1) {
                conflicts.add(key + "=" + String.join("|", values));
            }
        }
        return conflicts;
    }

    private static String timeInterpretation(TemporalQuerySpec spec, Instant asOf) {
        if (spec.disablesAllFilters()) {
            return "no temporal filter";
        }
        if (spec.documentSelection() == DocumentSelection.LATEST_IN_FORCE) {
            return "latest in force at asOf=" + asOf;
        }
        if (spec.isPointQuery()) {
            return "point asOf=" + asOf;
        }
        if (spec.hasRange()) {
            return "valid-time overlap [" + spec.from() + ", " + spec.to() + ")";
        }
        return "current at " + asOf;
    }

    private static String normalize(String value) {
        return value == null ? null : value.strip().toLowerCase(java.util.Locale.ROOT);
    }

    private record DocumentComputation(
        List<DocumentValidityView> views,
        boolean noInForceDocument,
        int candidatesTotal,
        boolean candidatesComplete,
        boolean truncated,
        int scopeUnknownValidityDocumentCount,
        int candidatesReturned,
        int filteredOut,
        List<String> relatedInForceDocumentIds,
        List<String> diagnostics
    ) {
    }
}
