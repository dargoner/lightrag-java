package io.github.lightrag.storage.temporal;

import io.github.lightrag.storage.arcadedb.ArcadeTemporalSupport;
import io.github.lightrag.storage.falkordb.FalkorDbTemporalProjectionStore;
import io.github.lightrag.storage.mysql.MySqlRelationProjectionStore;
import io.github.lightrag.storage.nebula.NebulaTemporalProjectionStore;
import io.github.lightrag.storage.neo4j.CypherTemporalProjectionStore;
import io.github.lightrag.storage.postgres.PostgresAgeTemporalProjectionStore;
import io.github.lightrag.storage.postgres.PostgresRelationProjectionStore;
import io.github.lightrag.temporal.ProjectionCapability;
import io.github.lightrag.temporal.ProjectionCapabilityLevel;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.projection.InMemoryRelationProjectionStore;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Pins the declared write capability of every projection backend. The descriptors are static so
 * this matrix runs without a database or driver session.
 */
class TemporalProjectionCapabilityMatrixTest {

    @Test
    void backendMatrixMatchesThePlan() {
        assertLevel(CypherTemporalProjectionStore.neo4jCapability(), "neo4j", ProjectionCapabilityLevel.A);
        assertLevel(CypherTemporalProjectionStore.memgraphCapability(), "memgraph", ProjectionCapabilityLevel.A);
        assertLevel(PostgresAgeTemporalProjectionStore.capabilityDescriptor(), "apache-age", ProjectionCapabilityLevel.A);
        assertLevel(MySqlRelationProjectionStore.capabilityDescriptor(), "mysql-table", ProjectionCapabilityLevel.A);
        assertLevel(PostgresRelationProjectionStore.capabilityDescriptor(), "postgres-table", ProjectionCapabilityLevel.A);
        assertLevel(FalkorDbTemporalProjectionStore.capabilityDescriptor(), "falkordb", ProjectionCapabilityLevel.A);
        assertLevel(NebulaTemporalProjectionStore.capabilityDescriptor(), "nebula", ProjectionCapabilityLevel.C);
        assertLevel(new InMemoryRelationProjectionStore().capability(), "in-memory", ProjectionCapabilityLevel.A);
    }

    @Test
    void levelSemanticsAreHonestAboutWhatEachBackendCanGuarantee() {
        ProjectionCapability levelA = ProjectionCapability.levelA("a", "");
        ProjectionCapability levelB = ProjectionCapability.levelB("b", "");
        ProjectionCapability levelC = ProjectionCapability.levelC("c", "");

        assertThat(levelA.conditionalWrite()).isTrue();
        assertThat(levelA.tombstone()).isTrue();
        assertThat(levelA.requiresSingleWriter()).isFalse();

        // Level B may fence upserts but must not be trusted with deletes.
        assertThat(levelB.conditionalWrite()).isTrue();
        assertThat(levelB.tombstone()).isFalse();
        assertThat(levelB.requiresSingleWriter()).isFalse();

        assertThat(levelC.conditionalWrite()).isFalse();
        assertThat(levelC.tombstone()).isFalse();
        assertThat(levelC.requiresSingleWriter()).isTrue();
    }

    @Test
    void everyNonTrivialCaveatStatesTheActualLimitation() {
        assertThat(FalkorDbTemporalProjectionStore.capabilityDescriptor().caveat())
            .containsIgnoringCase("no cross-statement transaction");
        assertThat(NebulaTemporalProjectionStore.capabilityDescriptor().caveat())
            .containsIgnoringCase("no atomic conditional UPDATE");
        assertThat(CypherTemporalProjectionStore.memgraphCapability().caveat())
            .containsIgnoringCase("relationship uniqueness");
        assertThat(PostgresAgeTemporalProjectionStore.capabilityDescriptor().caveat())
            .containsIgnoringCase("best-effort");
    }

    @Test
    void arcadeDbFailsExplicitlyInsteadOfSilentlyFallingBack() {
        assertThat(ArcadeTemporalSupport.supportsTemporal()).isFalse();
        assertThat(ArcadeTemporalSupport.STATUS).isEqualTo(TemporalDiagnostics.TEMPORAL_UNSUPPORTED);

        assertThatThrownBy(() -> {
            throw ArcadeTemporalSupport.unsupported("relationProjectionStore");
        })
            .isInstanceOfSatisfying(TemporalValidationException.class, exception -> {
                assertThat(exception.code()).isEqualTo(TemporalDiagnostics.TEMPORAL_UNSUPPORTED);
                assertThat(exception)
                    .hasMessageContaining("ArcadeDB")
                    .hasMessageContaining("relationProjectionStore");
            });
    }

    private static void assertLevel(
        ProjectionCapability capability,
        String expectedBackend,
        ProjectionCapabilityLevel expectedLevel
    ) {
        assertThat(capability.backend()).isEqualTo(expectedBackend);
        assertThat(capability.level()).isEqualTo(expectedLevel);
        assertThat(capability.caveat()).isNotBlank();
    }
}
