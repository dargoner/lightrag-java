package io.github.lightrag.query;

import io.github.lightrag.api.QueryRequest;
import io.github.lightrag.storage.StorageProvider;
import io.github.lightrag.temporal.DocumentSelection;
import io.github.lightrag.temporal.DocumentStatusFilter;
import io.github.lightrag.temporal.DocumentValidityStore;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalGraphView;
import io.github.lightrag.temporal.TemporalQuerySpec;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.TimeUnknownPolicy;
import io.github.lightrag.types.ScoredChunk;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Shared plumbing for query paths that must honor {@link TemporalQuerySpec}. An active spec is
 * never silently dropped: a backend that cannot answer it fails with {@code TEMPORAL_UNSUPPORTED}.
 */
final class TemporalQuerySupport {
    private static final int DOCUMENT_PAGE_SIZE = 500;
    private static final int MAX_DOCUMENTS = 100_000;

    private TemporalQuerySupport() {
    }

    static boolean isActive(QueryRequest request) {
        return !Objects.requireNonNull(request, "request").temporal().disablesAllFilters();
    }

    static TemporalGraphView graphView(StorageProvider provider, String workspaceId, String operation) {
        var workspace = requireWorkspace(workspaceId, operation);
        return Objects.requireNonNull(provider.temporalGraphView(workspace), "temporalGraphView");
    }

    static String requireWorkspace(String workspaceId, String operation) {
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_UNSUPPORTED,
                operation + " requires a single workspace; workspace-set queries cannot honor a temporal filter"
            );
        }
        return workspaceId.strip();
    }

    /**
     * Keeps chunks whose document is selected by the spec. Documents without validity metadata
     * follow {@code timeUnknownPolicy}: {@code INCLUDE} keeps them, anything else drops them.
     */
    static List<ScoredChunk> filterChunksByDocumentValidity(
        StorageProvider provider,
        String workspaceId,
        TemporalQuerySpec spec,
        List<ScoredChunk> chunks
    ) {
        if (spec.disablesAllFilters() || chunks.isEmpty()) {
            return chunks;
        }
        var workspace = requireWorkspace(workspaceId, "document validity filtering");
        var store = Objects.requireNonNull(provider.documentValidityStore(), "documentValidityStore");
        var allowed = allowedDocumentIds(store, workspace, spec);
        if (allowed == null) {
            return chunks;
        }
        Map<String, Boolean> hasValidity = new HashMap<>();
        return chunks.stream()
            .filter(chunk -> {
                var documentId = chunk.chunk().documentId();
                if (allowed.contains(documentId)) {
                    return true;
                }
                if (spec.timeUnknownPolicy() != TimeUnknownPolicy.INCLUDE) {
                    return false;
                }
                return !hasValidity.computeIfAbsent(
                    documentId,
                    id -> store.find(workspace, id).isPresent()
                );
            })
            .toList();
    }

    private static Set<String> allowedDocumentIds(
        DocumentValidityStore store,
        String workspaceId,
        TemporalQuerySpec spec
    ) {
        Instant now = Instant.now();
        Instant knownAsOf = spec.effectiveKnownAsOf(now);
        var selected = new LinkedHashSet<String>();
        if (spec.documentSelection() == DocumentSelection.LATEST_IN_FORCE) {
            var page = store.findLatestInForce(
                workspaceId,
                spec.documentTypes(),
                spec.effectiveAsOf(now),
                knownAsOf,
                spec.documentScope(),
                pageLimit(spec)
            );
            page.items().forEach(document -> selected.add(document.documentId()));
            return selected;
        }
        if (spec.isPointQuery()) {
            collectInForceAt(store, workspaceId, spec, knownAsOf, selected);
            return selected;
        }
        if (spec.hasRange()) {
            collectOverlapping(store, workspaceId, spec, knownAsOf, selected);
            return selected;
        }
        if (spec.documentStatusFilter() != DocumentStatusFilter.ANY) {
            collectByStatus(store, workspaceId, spec, knownAsOf, selected);
            return selected;
        }
        return null;
    }

    private static void collectInForceAt(
        DocumentValidityStore store,
        String workspaceId,
        TemporalQuerySpec spec,
        Instant knownAsOf,
        Set<String> selected
    ) {
        String cursor = null;
        while (true) {
            var page = store.findInForceAt(
                workspaceId,
                spec.documentTypes(),
                spec.effectiveAsOf(Instant.now()),
                knownAsOf,
                spec.documentScope(),
                cursor,
                pageLimit(spec)
            );
            page.items().forEach(document -> selected.add(document.documentId()));
            if (selected.size() > MAX_DOCUMENTS) {
                throw scanIncomplete(workspaceId);
            }
            if (!page.hasMore() || page.nextCursor() == null || Objects.equals(cursor, page.nextCursor())) {
                return;
            }
            cursor = page.nextCursor();
        }
    }

    private static void collectOverlapping(
        DocumentValidityStore store,
        String workspaceId,
        TemporalQuerySpec spec,
        Instant knownAsOf,
        Set<String> selected
    ) {
        String cursor = null;
        while (true) {
            var page = store.findOverlapping(
                workspaceId,
                spec.documentTypes(),
                new TimeInterval(spec.from(), spec.to(), TimePrecision.UNKNOWN),
                knownAsOf,
                spec.documentScope(),
                cursor,
                pageLimit(spec)
            );
            page.items().forEach(document -> selected.add(document.documentId()));
            if (selected.size() > MAX_DOCUMENTS) {
                throw scanIncomplete(workspaceId);
            }
            if (!page.hasMore() || page.nextCursor() == null || Objects.equals(cursor, page.nextCursor())) {
                return;
            }
            cursor = page.nextCursor();
        }
    }

    private static void collectByStatus(
        DocumentValidityStore store,
        String workspaceId,
        TemporalQuerySpec spec,
        Instant knownAsOf,
        Set<String> selected
    ) {
        String cursor = null;
        while (true) {
            var page = store.findByWorkspace(
                workspaceId,
                spec.documentStatusFilter(),
                knownAsOf,
                cursor,
                pageLimit(spec)
            );
            page.items().forEach(document -> selected.add(document.documentId()));
            if (selected.size() > MAX_DOCUMENTS) {
                throw scanIncomplete(workspaceId);
            }
            if (!page.hasMore() || page.nextCursor() == null || Objects.equals(cursor, page.nextCursor())) {
                return;
            }
            cursor = page.nextCursor();
        }
    }

    private static int pageLimit(TemporalQuerySpec spec) {
        return spec.documentTopK() > 0 ? Math.min(spec.documentTopK(), MAX_DOCUMENTS) : DOCUMENT_PAGE_SIZE;
    }

    private static TemporalValidationException scanIncomplete(String workspaceId) {
        return new TemporalValidationException(
            TemporalDiagnostics.TEMPORAL_SCAN_INCOMPLETE,
            "document validity scan exceeded " + MAX_DOCUMENTS + " documents in workspace " + workspaceId
        );
    }
}
