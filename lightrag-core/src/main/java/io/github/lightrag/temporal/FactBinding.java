package io.github.lightrag.temporal;

import java.util.List;
import java.util.Map;

public record FactBinding(
    String factGroupId,
    Map<String, String> keyRoleValues,
    List<TimeInterval> activeWindows,
    List<String> assertionIds
) {
    public FactBinding {
        keyRoleValues = keyRoleValues == null ? Map.of() : Map.copyOf(keyRoleValues);
        activeWindows = TemporalIntervals.merge(activeWindows);
        assertionIds = assertionIds == null ? List.of() : List.copyOf(assertionIds);
    }
}
