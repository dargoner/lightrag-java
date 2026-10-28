package io.github.lightrag.temporal;

import java.util.Objects;

public record AssertionEvidence(
    String chunkId,
    String documentId,
    String quote,
    int startOffset,
    int endOffset,
    double confidence,
    String sourceFile
) {
    public AssertionEvidence {
        chunkId = Objects.requireNonNull(chunkId, "chunkId").strip();
        documentId = documentId == null ? null : documentId.strip();
        quote = quote == null || quote.isBlank() ? null : quote;
        sourceFile = sourceFile == null ? null : sourceFile.strip();
        if (chunkId.isEmpty()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.EXTRACTION_EVIDENCE_REQUIRED,
                "evidence chunkId must not be blank"
            );
        }
        if (startOffset < 0 || endOffset < 0) {
            throw new TemporalValidationException(
                TemporalDiagnostics.EXTRACTION_EVIDENCE_REQUIRED,
                "evidence offsets must be non-negative"
            );
        }
        if (endOffset > 0 && startOffset > endOffset) {
            throw new TemporalValidationException(
                TemporalDiagnostics.EXTRACTION_EVIDENCE_REQUIRED,
                "evidence startOffset must not exceed endOffset"
            );
        }
        if (confidence < 0.0d || confidence > 1.0d) {
            throw new TemporalValidationException(
                TemporalDiagnostics.EXTRACTION_EVIDENCE_REQUIRED,
                "evidence confidence must be within [0,1]"
            );
        }
    }
}
