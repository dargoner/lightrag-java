package io.github.lightrag.types;

/** Half-open UTF-16 offsets into the original chunk text. Invalid spans are treated as absent. */
public record Span(int start, int end) {
    public boolean matches(String text, String quote) {
        return text != null && quote != null && !quote.isBlank()
            && start >= 0 && end > start && end <= text.length()
            && text.substring(start, end).contains(quote);
    }
}
