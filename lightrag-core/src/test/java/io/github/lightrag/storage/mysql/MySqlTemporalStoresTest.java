package io.github.lightrag.storage.mysql;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.lightrag.storage.temporal.TemporalJdbcStoresContractTest;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.EdgeStatus;
import io.github.lightrag.temporal.RelationEdgeProjection;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class MySqlTemporalStoresTest extends TemporalJdbcStoresContractTest {

    @Container
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:8.4"));

    private static HikariDataSource dataSource;
    private static MySqlStorageConfig config;
    private static Stores stores;

    private static synchronized Stores sharedStores() {
        if (stores == null) {
            config = newConfig();
            dataSource = newDataSource(config);
            new MySqlSchemaManager(dataSource, config).bootstrap();
            stores = new Stores(
                new MySqlRelationAssertionStore(dataSource, config),
                new MySqlDocumentValidityStore(dataSource, config),
                new MySqlRelationProjectionOutbox(dataSource, config),
                new MySqlRelationProjectionStore(dataSource, config),
                new MySqlSourceReplacementStore(dataSource, config)
            );
        }
        return stores;
    }

    @Override
    protected Stores stores() {
        return sharedStores();
    }

    @AfterAll
    static void closeDataSource() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void bootstrapCreatesBitemporalTables() throws SQLException {
        sharedStores();
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement(
                 "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = ? AND table_name = ?")) {
            for (var table : new String[] {
                "relation_assertion",
                "relation_assertion_participant",
                "relation_assertion_evidence",
                "assertion_supersede_link",
                "assertion_cardinality_guard",
                "document_validity",
                "document_lifecycle_event",
                "document_provision_validity",
                "relation_projection_outbox",
                "relation_edge_projection",
                "relation_source_replacement",
                "relation_assertion_retraction"
            }) {
                statement.setString(1, MYSQL.getDatabaseName());
                statement.setString(2, config.tableName(table));
                try (var resultSet = statement.executeQuery()) {
                    assertThat(resultSet.next()).isTrue();
                    assertThat(resultSet.getInt(1)).as(table).isEqualTo(1);
                }
            }
        }
    }

    @Test
    void sameFenceInsertRaceReportsRejectionInsteadOfAcceptance() throws SQLException {
        sharedStores();
        var workspace = newWorkspace();
        var edgeId = "edge-race";
        var seedStore = new MySqlRelationProjectionStore(dataSource, config);
        assertThat(seedStore.saveIfNewer(projection(workspace, edgeId, 5, 10)).accepted()).isTrue();

        try (var connection = dataSource.getConnection()) {
            // The blinded read simulates the loser of an absent-row race: its pre-read sees
            // nothing, the INSERT hits the primary key, and only the re-read can tell it lost.
            var racing = new MySqlRelationProjectionStore(
                MySqlJdbcConnectionAccess.forConnection(blindFirstForUpdateRead(connection)),
                config
            );
            var result = racing.saveIfNewer(projection(workspace, edgeId, 5, 10));

            assertThat(result.accepted()).isFalse();
            assertThat(result.currentProjectionVersion()).isEqualTo(5L);
        }
        assertThat(seedStore.find(workspace, edgeId)).isPresent();
    }

    @Test
    void sameFenceInsertRaceAgainstATombstoneKeepsTheEdgeDeleted() throws SQLException {
        sharedStores();
        var workspace = newWorkspace();
        var edgeId = "edge-race-tombstone";
        var seedStore = new MySqlRelationProjectionStore(dataSource, config);
        seedStore.delete(workspace, edgeId, 10L, 5L, Instant.parse("2024-03-01T00:00:00Z"));

        try (var connection = dataSource.getConnection()) {
            var racing = new MySqlRelationProjectionStore(
                MySqlJdbcConnectionAccess.forConnection(blindFirstForUpdateRead(connection)),
                config
            );
            var result = racing.saveIfNewer(projection(workspace, edgeId, 5, 10));

            assertThat(result.accepted()).isFalse();
        }
        assertThat(seedStore.find(workspace, edgeId)).isEmpty();
        assertThat(seedStore.versions(workspace)).containsEntry(edgeId, 5L);
    }

    @Test
    void bootstrapRestoresTheObligationMarkerOnAnOutboxCreatedWithoutIt() throws SQLException {
        // Isolated schema: the shared stores keep running against their own tables.
        var upgradeConfig = newConfig();
        try (var upgradeDataSource = newDataSource(upgradeConfig)) {
            var manager = new MySqlSchemaManager(upgradeDataSource, upgradeConfig);
            manager.bootstrap();
            var table = upgradeConfig.qualifiedTableName("relation_projection_outbox");
            try (var connection = upgradeDataSource.getConnection();
                 var statement = connection.createStatement()) {
                statement.execute("ALTER TABLE " + table + " DROP INDEX idx_outbox_uncertain");
                statement.execute("ALTER TABLE " + table + " DROP COLUMN projection_uncertain");
            }

            manager.bootstrap();

            try (var connection = upgradeDataSource.getConnection();
                 var statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = ?"
                         + " AND table_name = ? AND column_name = ?")) {
                statement.setString(1, MYSQL.getDatabaseName());
                statement.setString(2, upgradeConfig.tableName("relation_projection_outbox"));
                statement.setString(3, "projection_uncertain");
                try (var resultSet = statement.executeQuery()) {
                    assertThat(resultSet.next()).isTrue();
                    assertThat(resultSet.getInt(1)).isEqualTo(1);
                }
            }
            try (var connection = upgradeDataSource.getConnection();
                 var statement = connection.prepareStatement(
                     "SELECT COUNT(DISTINCT index_name) FROM information_schema.statistics"
                         + " WHERE table_schema = ? AND table_name = ? AND index_name = ?")) {
                statement.setString(1, MYSQL.getDatabaseName());
                statement.setString(2, upgradeConfig.tableName("relation_projection_outbox"));
                statement.setString(3, "idx_outbox_uncertain");
                try (var resultSet = statement.executeQuery()) {
                    assertThat(resultSet.next()).isTrue();
                    assertThat(resultSet.getInt(1)).isEqualTo(1);
                }
            }

            // The upgraded outbox carries the obligation end to end.
            var outbox = new MySqlRelationProjectionOutbox(upgradeDataSource, upgradeConfig);
            var workspace = newWorkspace();
            outbox.enqueue(projectionEvent(workspace, "ev-1", "edge-1", 1));
            assertThat(outbox.markProjectionUncertain(workspace, "ev-1")).isTrue();
            assertThat(outbox.unsettledProjectionEdges(workspace)).containsExactly("edge-1");
            var claimed = outbox.claim(workspace, 10, "owner-a", Instant.now().plusSeconds(60));
            assertThat(outbox.markProcessed(
                workspace, "ev-1", "owner-a", claimed.get(0).leaseGeneration(), Instant.now()))
                .isTrue();
            assertThat(outbox.unsettledProjectionEdges(workspace)).isEmpty();
        }
    }

    private static String newWorkspace() {
        return "ws-" + UUID.randomUUID().toString().replace("-", "");
    }

    private static io.github.lightrag.temporal.ProjectionEvent projectionEvent(
        String workspaceId,
        String eventId,
        String edgeId,
        long version
    ) {
        return new io.github.lightrag.temporal.ProjectionEvent(
            workspaceId,
            eventId,
            edgeId,
            "assertion-1",
            "fact-1",
            io.github.lightrag.temporal.ProjectionEvent.UPSERT,
            "key-" + eventId,
            version,
            version,
            0,
            null,
            0,
            version,
            null,
            false
        );
    }

    private static RelationEdgeProjection projection(
        String workspaceId,
        String edgeId,
        long projectionVersion,
        long sourceWatermark
    ) {
        Instant t0 = Instant.parse("2024-01-01T00:00:00Z");
        return new RelationEdgeProjection(
            edgeId,
            workspaceId,
            "works_for",
            Directionality.DIRECTED,
            "alice",
            "acme",
            List.of(new TimeInterval(t0, null, TimePrecision.DAY)),
            t0,
            null,
            TimeKind.STATE,
            Set.of(TimeKind.STATE),
            TimePrecision.DAY,
            false,
            EdgeStatus.ACTIVE,
            List.of("assertion-1"),
            "ont-v1",
            "contract-1",
            0.9d,
            Map.of(),
            List.of(),
            "alice works for acme",
            "employment",
            1.0d,
            List.of("chunk-1"),
            List.of("doc-1"),
            projectionVersion,
            t0,
            sourceWatermark,
            false,
            false,
            false,
            List.of()
        );
    }

    /** Makes the first {@code ... FOR UPDATE} read on the projection table report "absent". */
    private static Connection blindFirstForUpdateRead(Connection delegate) {
        var reads = new AtomicInteger();
        return (Connection) Proxy.newProxyInstance(
            MySqlTemporalStoresTest.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
                if ("prepareStatement".equals(method.getName())
                    && args != null
                    && args.length > 0
                    && args[0] instanceof String sql
                    && sql.contains("relation_edge_projection")
                    && sql.contains("FOR UPDATE")) {
                    var statement = (PreparedStatement) invoke(method, delegate, args);
                    return blindFirstRead(statement, reads);
                }
                return invoke(method, delegate, args);
            }
        );
    }

    private static PreparedStatement blindFirstRead(PreparedStatement delegate, AtomicInteger reads) {
        return (PreparedStatement) Proxy.newProxyInstance(
            MySqlTemporalStoresTest.class.getClassLoader(),
            new Class<?>[] {PreparedStatement.class},
            (proxy, method, args) -> {
                if ("executeQuery".equals(method.getName()) && reads.getAndIncrement() == 0) {
                    return emptyResultSet();
                }
                return invoke(method, delegate, args);
            }
        );
    }

    private static ResultSet emptyResultSet() {
        return (ResultSet) Proxy.newProxyInstance(
            MySqlTemporalStoresTest.class.getClassLoader(),
            new Class<?>[] {ResultSet.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "next" -> false;
                case "close" -> null;
                default -> defaultValue(method.getReturnType());
            }
        );
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == char.class) {
            return '\0';
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == double.class) {
            return 0d;
        }
        if (type == float.class) {
            return 0f;
        }
        return 0;
    }

    private static MySqlStorageConfig newConfig() {
        return new MySqlStorageConfig(
            MYSQL.getJdbcUrl(),
            MYSQL.getUsername(),
            MYSQL.getPassword(),
            "rag_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8) + "_"
        );
    }

    private static HikariDataSource newDataSource(MySqlStorageConfig config) {
        var hikariConfig = new HikariConfig();
        hikariConfig.setJdbcUrl(config.jdbcUrl());
        hikariConfig.setUsername(config.username());
        hikariConfig.setPassword(config.password());
        hikariConfig.setMaximumPoolSize(3);
        hikariConfig.setMinimumIdle(0);
        return new HikariDataSource(hikariConfig);
    }
}
