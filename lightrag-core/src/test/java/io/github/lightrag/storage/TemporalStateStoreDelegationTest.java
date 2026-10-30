package io.github.lightrag.storage;

import io.github.lightrag.storage.mysql.MySqlMilvusNeo4jStorageProvider;
import io.github.lightrag.storage.postgres.PostgresMilvusNeo4jStorageProvider;
import io.github.lightrag.storage.postgres.PostgresStorageProvider;
import io.github.lightrag.temporal.TemporalStateStore;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code TemporalStateSupport.supported} only probes the assertion store, so a provider that
 * persists assertions but inherits the throwing {@code temporalStateStore()} default passes the
 * capability guard and then fails snapshot capture. These checks pin the declared override on
 * every provider that persists assertions.
 */
class TemporalStateStoreDelegationTest {
    @Test
    void everyAssertionPersistingProviderDeclaresTheTemporalStateStoreOverride() {
        var providers = List.of(
            InMemoryStorageProvider.class,
            PostgresStorageProvider.class,
            PostgresMilvusNeo4jStorageProvider.class,
            MySqlMilvusNeo4jStorageProvider.class,
            StorageCoordinator.class
        );

        for (var provider : providers) {
            assertThat(provider.getDeclaredMethods())
                .as("%s declares temporalStateStore()", provider.getName())
                .anyMatch(method ->
                    method.getName().equals("temporalStateStore")
                        && Arrays.equals(method.getParameterTypes(), new Class<?>[0])
                        && method.getReturnType() == TemporalStateStore.class);
        }
    }
}
