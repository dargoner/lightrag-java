package io.github.lightrag.temporal;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * Orthogonal temporal filter. It never introduces a new {@code QueryMode}.
 */
public record TemporalQuerySpec(
    Instant asOf,
    Instant knownAsOf,
    Instant from,
    Instant to,
    Instant anchorTime,
    String timeZone,
    TimeAxis timeAxis,
    TimeUnknownPolicy timeUnknownPolicy,
    boolean includeSuperseded,
    boolean includeConflicts,
    boolean includePlans,
    Set<TimeKind> timeKinds,
    DocumentStatusFilter documentStatusFilter,
    DocumentSelection documentSelection,
    DocumentSort documentSort,
    DocumentScope documentScope,
    Set<DocumentType> documentTypes,
    int documentTopK,
    boolean includeDocumentLifecycle,
    int factTopK,
    int minResultsAfterFilter,
    TemporalFallback fallback,
    CompletenessPolicy completeness
) {
    public TemporalQuerySpec {
        if (asOf != null && (from != null || to != null)) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_ASOF_RANGE_EXCLUSIVE,
                "asOf and from/to are mutually exclusive"
            );
        }
        if ((from == null) != (to == null)) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_INVALID_INTERVAL,
                "from and to must be supplied together"
            );
        }
        if (from != null && !from.isBefore(to)) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_INVALID_INTERVAL,
                "from must be strictly before to"
            );
        }
        if (documentTopK < 0 || factTopK < 0 || minResultsAfterFilter < 0) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_INVALID_INTERVAL,
                "topK values must be non-negative"
            );
        }
        timeAxis = timeAxis == null ? TimeAxis.BOTH : timeAxis;
        timeUnknownPolicy = timeUnknownPolicy == null ? TimeUnknownPolicy.INCLUDE : timeUnknownPolicy;
        timeKinds = timeKinds == null ? Set.of() : Set.copyOf(new LinkedHashSet<>(timeKinds));
        documentStatusFilter = documentStatusFilter == null ? DocumentStatusFilter.IN_FORCE : documentStatusFilter;
        documentSelection = documentSelection == null ? DocumentSelection.ALL : documentSelection;
        documentSort = documentSort == null ? DocumentSort.RELEVANCE : documentSort;
        documentTypes = documentTypes == null ? Set.of() : Set.copyOf(new LinkedHashSet<>(documentTypes));
        fallback = fallback == null ? TemporalFallback.NONE : fallback;
        completeness = completeness == null ? CompletenessPolicy.APPROXIMATE : completeness;
        timeZone = timeZone == null || timeZone.isBlank() ? null : timeZone.strip();
        if (documentSelection == DocumentSelection.LATEST_IN_FORCE) {
            if (documentStatusFilter != DocumentStatusFilter.IN_FORCE) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.LATEST_IN_FORCE_REQUIRES_AS_OF,
                    "LATEST_IN_FORCE requires documentStatusFilter=IN_FORCE"
                );
            }
            if (documentScope == null || documentScope.isEmpty()) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.SCOPE_REQUIRED,
                    "LATEST_IN_FORCE requires a non-empty documentScope"
                );
            }
            if (from != null || to != null) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.LATEST_IN_FORCE_REQUIRES_AS_OF,
                    "LATEST_IN_FORCE does not accept from/to"
                );
            }
        }
    }

    /**
     * Disables every temporal and document filter, preserving legacy query behavior.
     */
    public static TemporalQuerySpec none() {
        return new TemporalQuerySpec(
            null, null, null, null, null, null,
            TimeAxis.BOTH, TimeUnknownPolicy.INCLUDE,
            false, false, false, Set.of(),
            DocumentStatusFilter.ANY,
            DocumentSelection.ALL, DocumentSort.RELEVANCE,
            null,
            Set.of(), 0,
            false, 0, 0,
            TemporalFallback.NONE,
            CompletenessPolicy.APPROXIMATE
        );
    }

    public static TemporalQuerySpec current() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public Instant effectiveAsOf(Instant queryStartedAt) {
        return asOf == null ? queryStartedAt : asOf;
    }

    public Instant effectiveKnownAsOf(Instant queryStartedAt) {
        return knownAsOf == null ? queryStartedAt : knownAsOf;
    }

    public boolean hasRange() {
        return from != null && to != null;
    }

    public boolean isPointQuery() {
        return asOf != null;
    }

    public boolean usesValidityAxis() {
        return timeAxis != TimeAxis.TRANSACTION;
    }

    public boolean usesTransactionAxis() {
        return timeAxis != TimeAxis.VALID;
    }

    /**
     * True when every temporal and document filter is disabled, matching {@link #none()}.
     */
    public boolean disablesAllFilters() {
        return asOf == null
            && knownAsOf == null
            && from == null
            && to == null
            && timeAxis == TimeAxis.BOTH
            && timeUnknownPolicy == TimeUnknownPolicy.INCLUDE
            && !includeSuperseded
            && !includeConflicts
            && !includePlans
            && timeKinds.isEmpty()
            && documentStatusFilter == DocumentStatusFilter.ANY
            && documentSelection == DocumentSelection.ALL
            && documentSort == DocumentSort.RELEVANCE
            && documentScope == null
            && documentTypes.isEmpty()
            && !includeDocumentLifecycle
            && fallback == TemporalFallback.NONE;
    }

    public static final class Builder {
        private Instant asOf;
        private Instant knownAsOf;
        private Instant from;
        private Instant to;
        private Instant anchorTime;
        private String timeZone;
        private TimeAxis timeAxis = TimeAxis.BOTH;
        private TimeUnknownPolicy timeUnknownPolicy = TimeUnknownPolicy.INCLUDE;
        private boolean includeSuperseded;
        private boolean includeConflicts;
        private boolean includePlans;
        private Set<TimeKind> timeKinds = new LinkedHashSet<>();
        private DocumentStatusFilter documentStatusFilter = DocumentStatusFilter.IN_FORCE;
        private DocumentSelection documentSelection = DocumentSelection.ALL;
        private DocumentSort documentSort = DocumentSort.RELEVANCE;
        private DocumentScope documentScope;
        private Set<DocumentType> documentTypes = new LinkedHashSet<>();
        private int documentTopK;
        private boolean includeDocumentLifecycle;
        private int factTopK;
        private int minResultsAfterFilter;
        private TemporalFallback fallback = TemporalFallback.NONE;
        private CompletenessPolicy completeness = CompletenessPolicy.APPROXIMATE;

        public Builder asOf(Instant value) { this.asOf = value; return this; }
        public Builder knownAsOf(Instant value) { this.knownAsOf = value; return this; }
        public Builder from(Instant value) { this.from = value; return this; }
        public Builder to(Instant value) { this.to = value; return this; }
        public Builder anchorTime(Instant value) { this.anchorTime = value; return this; }
        public Builder timeZone(String value) { this.timeZone = value; return this; }
        public Builder timeAxis(TimeAxis value) { this.timeAxis = value; return this; }
        public Builder timeUnknownPolicy(TimeUnknownPolicy value) { this.timeUnknownPolicy = value; return this; }
        public Builder includeSuperseded(boolean value) { this.includeSuperseded = value; return this; }
        public Builder includeConflicts(boolean value) { this.includeConflicts = value; return this; }
        public Builder includePlans(boolean value) { this.includePlans = value; return this; }
        public Builder timeKinds(Set<TimeKind> value) { this.timeKinds = new LinkedHashSet<>(value); return this; }
        public Builder documentStatusFilter(DocumentStatusFilter value) { this.documentStatusFilter = value; return this; }
        public Builder documentSelection(DocumentSelection value) { this.documentSelection = value; return this; }
        public Builder documentSort(DocumentSort value) { this.documentSort = value; return this; }
        public Builder documentScope(DocumentScope value) { this.documentScope = value; return this; }
        public Builder documentTypes(Set<DocumentType> value) { this.documentTypes = new LinkedHashSet<>(value); return this; }
        public Builder documentTopK(int value) { this.documentTopK = value; return this; }
        public Builder includeDocumentLifecycle(boolean value) { this.includeDocumentLifecycle = value; return this; }
        public Builder factTopK(int value) { this.factTopK = value; return this; }
        public Builder minResultsAfterFilter(int value) { this.minResultsAfterFilter = value; return this; }
        public Builder fallback(TemporalFallback value) { this.fallback = value; return this; }
        public Builder completeness(CompletenessPolicy value) { this.completeness = value; return this; }

        public TemporalQuerySpec build() {
            return new TemporalQuerySpec(
                asOf, knownAsOf, from, to, anchorTime, timeZone, timeAxis,
                timeUnknownPolicy, includeSuperseded, includeConflicts, includePlans,
                timeKinds, documentStatusFilter, documentSelection, documentSort,
                documentScope, documentTypes, documentTopK, includeDocumentLifecycle,
                factTopK, minResultsAfterFilter, fallback, completeness
            );
        }
    }
}
