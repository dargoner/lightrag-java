package io.github.lightrag.storage.nebula;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Predicate-level physical identity: temporal_relation edges need a per-predicate rank, otherwise
 * Nebula defaults to rank 0 and two predicates between the same endpoints overwrite each other.
 */
class NebulaTemporalEdgeRankTest {

    @Test
    void rankIsStableNonZeroAndDistinctPerPredicate() {
        String scoped = "workspace\u0000edge-a";
        long rank = NebulaSupport.edgeRank(scoped);

        assertThat(NebulaSupport.edgeRank(scoped)).isEqualTo(rank);
        assertThat(rank).isPositive();
        assertThat(NebulaSupport.edgeRank("workspace\u0000edge-b")).isNotEqualTo(rank);
        assertThat(NebulaSupport.edgeRank("other\u0000edge-a")).isNotEqualTo(rank);
    }

    @Test
    void sampledPredicatesDoNotCollapseOntoOneRank() {
        Set<Long> ranks = new HashSet<>();
        for (var index = 0; index < 1_000; index++) {
            ranks.add(NebulaSupport.edgeRank("workspace\u0000edge-" + index));
        }
        assertThat(ranks).hasSize(1_000);
    }
}
