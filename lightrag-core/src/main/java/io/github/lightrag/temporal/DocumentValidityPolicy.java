package io.github.lightrag.temporal;

import java.util.Objects;
import java.util.Set;

public record DocumentValidityPolicy(
    boolean requireDocumentMetadata,
    ValiditySource defaultValiditySource,
    Set<DocumentType> allowedDocumentTypes,
    MissingValidityBehavior missingBehavior
) {
    public DocumentValidityPolicy {
        defaultValiditySource = defaultValiditySource == null ? ValiditySource.ASSERTION_ONLY : defaultValiditySource;
        allowedDocumentTypes = allowedDocumentTypes == null ? Set.of() : Set.copyOf(allowedDocumentTypes);
        missingBehavior = missingBehavior == null ? MissingValidityBehavior.UNKNOWN : missingBehavior;
        if (!defaultValiditySource.isSupportedInFirstRelease()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.UNSUPPORTED_VALIDITY_SOURCE,
                "unsupported default validity source: " + defaultValiditySource
            );
        }
    }

    public static DocumentValidityPolicy defaults() {
        return new DocumentValidityPolicy(
            false,
            ValiditySource.ASSERTION_ONLY,
            Set.of(DocumentType.LAW, DocumentType.REGULATION, DocumentType.POLICY),
            MissingValidityBehavior.UNKNOWN
        );
    }

    public void requireSupported(ValiditySource source) {
        Objects.requireNonNull(source, "source");
        if (!source.isSupportedInFirstRelease()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.UNSUPPORTED_VALIDITY_SOURCE,
                "validity source " + source + " is not supported in the first release"
            );
        }
    }
}
