package io.github.lightrag.storage.postgres;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.lightrag.storage.temporal.TemporalJdbcStoresContractTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class PostgresTemporalStoresTest extends TemporalJdbcStoresContractTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = newPostgresContainer();

    private static HikariDataSource dataSource;
    private static PostgresStorageConfig config;
    private static Stores stores;

    private static synchronized Stores sharedStores() {
        if (stores == null) {
            config = newConfig();
            dataSource = newDataSource(config);
            new PostgresSchemaManager(dataSource, config).bootstrap();
            stores = new Stores(
                new PostgresRelationAssertionStore(dataSource, config),
                new PostgresDocumentValidityStore(dataSource, config),
                new PostgresRelationProjectionOutbox(dataSource, config),
                new PostgresRelationProjectionStore(dataSource, config),
                new PostgresSourceReplacementStore(dataSource, config)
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
                "relation_edge_projection"
            }) {
                statement.setString(1, config.schema());
                statement.setString(2, config.tableName(table));
                try (var resultSet = statement.executeQuery()) {
                    assertThat(resultSet.next()).isTrue();
                    assertThat(resultSet.getInt(1)).as(table).isEqualTo(1);
                }
            }
        }
    }

    @Test
    void bootstrapRestoresTheObligationMarkerOnAnOutboxCreatedWithoutIt() throws SQLException {
        // Isolated schema: the shared stores keep running against their own tables.
        var upgradeConfig = newConfig();
        try (var upgradeDataSource = newDataSource(upgradeConfig)) {
            var manager = new PostgresSchemaManager(upgradeDataSource, upgradeConfig);
            manager.bootstrap();
            try (var connection = upgradeDataSource.getConnection();
                 var statement = connection.createStatement()) {
                statement.execute("DROP INDEX IF EXISTS "
                    + upgradeConfig.qualifiedTableName("relation_projection_outbox_uncertain_idx"));
                statement.execute("ALTER TABLE "
                    + upgradeConfig.qualifiedTableName("relation_projection_outbox")
                    + " DROP COLUMN projection_uncertain");
            }

            // Replay recreates the obligation index, so the column must exist before it runs.
            manager.bootstrap();

            try (var connection = upgradeDataSource.getConnection();
                 var statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = ?"
                         + " AND table_name = ? AND column_name = ?")) {
                statement.setString(1, upgradeConfig.schema());
                statement.setString(2, upgradeConfig.tableName("relation_projection_outbox"));
                statement.setString(3, "projection_uncertain");
                try (var resultSet = statement.executeQuery()) {
                    assertThat(resultSet.next()).isTrue();
                    assertThat(resultSet.getInt(1)).isEqualTo(1);
                }
            }
            try (var connection = upgradeDataSource.getConnection();
                 var statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM pg_indexes WHERE schemaname = ? AND indexname = ?")) {
                statement.setString(1, upgradeConfig.schema());
                statement.setString(
                    2, upgradeConfig.indexName("relation_projection_outbox", "uncertain"));
                try (var resultSet = statement.executeQuery()) {
                    assertThat(resultSet.next()).isTrue();
                    assertThat(resultSet.getInt(1)).isEqualTo(1);
                }
            }

            var outbox = new PostgresRelationProjectionOutbox(upgradeDataSource, upgradeConfig);
            var workspace = "ws-" + UUID.randomUUID().toString().replace("-", "");
            outbox.enqueue(projectionEvent(workspace, "ev-1", "edge-1", 1));
            assertThat(outbox.markProjectionUncertain(workspace, "ev-1")).isTrue();
            assertThat(outbox.unsettledProjectionEdges(workspace)).containsExactly("edge-1");
            assertThat(outbox.clearProjectionUncertain(workspace, "edge-1")).isTrue();
            assertThat(outbox.unsettledProjectionEdges(workspace)).isEmpty();
        }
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

    private static PostgreSQLContainer<?> newPostgresContainer() {
        var image = DockerImageName.parse("pgvector/pgvector:pg16")
            .asCompatibleSubstituteFor("postgres");
        return new PostgreSQLContainer<>(image);
    }

    private static PostgresStorageConfig newConfig() {
        return new PostgresStorageConfig(
            POSTGRES.getJdbcUrl(),
            POSTGRES.getUsername(),
            POSTGRES.getPassword(),
            "lightrag_" + UUID.randomUUID().toString().replace("-", ""),
            3,
            "rag_"
        );
    }

    private static HikariDataSource newDataSource(PostgresStorageConfig config) {
        var hikariConfig = new HikariConfig();
        hikariConfig.setJdbcUrl(config.jdbcUrl());
        hikariConfig.setUsername(config.username());
        hikariConfig.setPassword(config.password());
        hikariConfig.setMaximumPoolSize(3);
        hikariConfig.setMinimumIdle(0);
        return new HikariDataSource(hikariConfig);
    }
}
