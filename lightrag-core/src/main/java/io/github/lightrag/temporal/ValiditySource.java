package io.github.lightrag.temporal;

public enum ValiditySource {
    ASSERTION_ONLY,
    DOCUMENT_ONLY,
    DOCUMENT_FALLBACK,
    DOCUMENT_CLIPPED;

    public boolean isDocumentScoped() {
        return this != ASSERTION_ONLY;
    }

    public boolean isSupportedInFirstRelease() {
        return this == ASSERTION_ONLY || this == DOCUMENT_ONLY;
    }
}
