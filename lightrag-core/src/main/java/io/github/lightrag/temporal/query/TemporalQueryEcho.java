package io.github.lightrag.temporal.query;

import io.github.lightrag.temporal.CompletenessPolicy;
import io.github.lightrag.temporal.DocumentScope;
import io.github.lightrag.temporal.DocumentSelection;
import io.github.lightrag.temporal.DocumentSort;
import io.github.lightrag.temporal.DocumentStatusFilter;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.RecallGuarantee;
import io.github.lightrag.temporal.TimeUnknownPolicy;

import java.time.Instant;
import java.util.List;
import java.util.Set;

public record TemporalQueryEcho(
    Instant asOf,
    Instant knownAsOf,
    Instant from,
    Instant to,
    Instant anchorTime,
    Instant queryStartedAt,
    TimeUnknownPolicy timeUnknownPolicy,
    DocumentStatusFilter documentStatusFilter,
    DocumentSelection documentSelection,
    DocumentSort documentSort,
    DocumentScope documentScope,
    Set<DocumentType> documentTypes,
    String timeInterpretation,
    boolean noInForceDocument,
    int filteredOut,
    int unknownExcluded,
    boolean fallbackUsed,
    int documentCandidatesTotal,
    int documentCandidatesReturned,
    boolean documentCandidatesComplete,
    boolean truncated,
    List<String> truncationReasons,
    RecallGuarantee recallGuarantee,
    int scopeUnknownValidityDocumentCount,
    boolean applicabilityUndetermined,
    List<String> relatedInForceDocumentIds,
    CompletenessPolicy completeness,
    List<String> diagnostics
) {
    public TemporalQueryEcho {
        documentTypes = documentTypes == null ? Set.of() : Set.copyOf(documentTypes);
        truncationReasons = truncationReasons == null ? List.of() : List.copyOf(truncationReasons);
        relatedInForceDocumentIds = relatedInForceDocumentIds == null ? List.of() : List.copyOf(relatedInForceDocumentIds);
        diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
    }
}
