package io.github.lightrag.temporal;

import java.util.List;

public record AssertionPage(List<RelationAssertion> items, String nextCursor, boolean hasMore, int totalIfKnown) {
    public AssertionPage {
        items = items == null ? List.of() : List.copyOf(items);
    }

    public static AssertionPage empty() {
        return new AssertionPage(List.of(), null, false, 0);
    }
}
