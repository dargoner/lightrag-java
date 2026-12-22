package io.github.lightrag.storage.mysql;

import io.github.lightrag.storage.SqlIdentifiers;
import io.github.lightrag.storage.jdbc.JdbcDialect;
import io.github.lightrag.storage.jdbc.JdbcStatements;
import io.github.lightrag.storage.jdbc.SqlStorageConfig;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Oracle and OceanBase Oracle mode schema bootstrap. DDL is executed through existence probes
 * because Oracle has no {@code CREATE TABLE IF NOT EXISTS} and commits DDL implicitly.
 */
public final class OracleSchemaManager {
    private static final String STORAGE_SCHEMA_KEY = "storage";
    private static final String STORAGE_LOCK_TABLE = "storage_lock";
    private static final int LATEST_SCHEMA_VERSION = 6;

    private final DataSource dataSource;
    private final SqlStorageConfig config;
    private final JdbcDialect dialect;

    public OracleSchemaManager(DataSource dataSource, SqlStorageConfig config) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.config = Objects.requireNonNull(config, "config");
        this.dialect = config.dialect();
        if (dialect != JdbcDialect.ORACLE) {
            throw new IllegalArgumentException("OracleSchemaManager requires ORACLE dialect");
        }
    }

    public void bootstrap() {
        try (var connection = dataSource.getConnection()) {
            try {
                ensureSchemaVersionTable(connection);
                var currentVersion = loadCurrentVersion(connection);
                if (currentVersion.isEmpty()) {
                    rejectLegacySchemaIfPresent(connection);
                    applyMissingMigrations(connection, 0);
                } else if (currentVersion.get() > LATEST_SCHEMA_VERSION) {
                    throw new IllegalStateException(
                        "Unsupported Oracle schema version: found "
                            + currentVersion.get()
                            + " but this SDK supports up to "
                            + LATEST_SCHEMA_VERSION
                    );
                } else if (currentVersion.get() < LATEST_SCHEMA_VERSION) {
                    applyMissingMigrations(connection, currentVersion.get());
                } else {
                    replayAppliedMigrations(connection, currentVersion.get());
                }
                ensureDocumentStatusMetadataColumn(connection);
                ensureOutboxUncertainColumn(connection);
                ensureStorageLockTable(connection);
                validateWorkspaceColumns(connection);
                if (!connection.getAutoCommit()) {
                    connection.commit();
                }
            } catch (RuntimeException exception) {
                rollback(connection, exception);
                throw exception;
            } catch (SQLException exception) {
                rollback(connection, exception);
                throw new IllegalStateException("Failed to bootstrap Oracle schema", exception);
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("Failed to bootstrap Oracle schema", exception);
        }
    }

    private void applyMissingMigrations(Connection connection, int currentVersion) throws SQLException {
        for (var migration : migrations()) {
            if (migration.version() <= currentVersion) {
                continue;
            }
            executeDdl(connection, migration.ddl());
            storeSchemaVersion(connection, migration.version());
        }
    }

    private void replayAppliedMigrations(Connection connection, int currentVersion) throws SQLException {
        for (var migration : migrations()) {
            if (migration.version() > currentVersion) {
                continue;
            }
            executeDdl(connection, migration.ddl());
        }
    }

    private void executeDdl(Connection connection, List<Ddl> ddl) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            for (var item : ddl) {
                if (item.table()) {
                    if (!tableExists(connection, item.baseName())) {
                        statement.execute(item.sql());
                    }
                } else if (!indexExists(connection, item.objectName())) {
                    statement.execute(item.sql());
                }
            }
        }
    }

    private void ensureSchemaVersionTable(Connection connection) throws SQLException {
        if (tableExists(connection, "schema_version")) {
            return;
        }
        execute(connection, """
            CREATE TABLE %s (
                schema_key VARCHAR2(64) NOT NULL,
                version NUMBER(10) NOT NULL,
                updated_at TIMESTAMP NOT NULL,
                PRIMARY KEY (schema_key)
            )
            """.formatted(config.qualifiedTableName("schema_version")));
    }

    private void ensureStorageLockTable(Connection connection) throws SQLException {
        if (tableExists(connection, STORAGE_LOCK_TABLE)) {
            return;
        }
        execute(connection, """
            CREATE TABLE %s (
                lock_name VARCHAR2(128) NOT NULL,
                locked_at TIMESTAMP NULL,
                PRIMARY KEY (lock_name)
            )
            """.formatted(config.qualifiedTableName(STORAGE_LOCK_TABLE)));
    }

    private void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private Optional<Integer> loadCurrentVersion(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT version FROM " + config.qualifiedTableName("schema_version") + " WHERE schema_key = ?"
        )) {
            statement.setString(1, STORAGE_SCHEMA_KEY);
            try (var resultSet = statement.executeQuery()) {
                return resultSet.next()
                    ? Optional.of(resultSet.getInt("version"))
                    : Optional.empty();
            }
        }
    }

    private void storeSchemaVersion(Connection connection, int version) throws SQLException {
        var values = new LinkedHashMap<String, Object>();
        values.put("schema_key", STORAGE_SCHEMA_KEY);
        values.put("version", version);
        values.put("updated_at", new Timestamp(System.currentTimeMillis()));
        JdbcStatements.upsert(
            connection,
            config.qualifiedTableName("schema_version"),
            List.of("schema_key"),
            List.of("version", "updated_at"),
            values,
            dialect
        );
    }

    private void rejectLegacySchemaIfPresent(Connection connection) throws SQLException {
        if (!tableExists(connection, "documents")) {
            return;
        }
        if (!columnExists(connection, "documents", "workspace_id")) {
            throw new IllegalStateException(
                "Detected legacy Oracle schema without workspace column isolation; automatic migration is not supported"
            );
        }
    }

    private void validateWorkspaceColumns(Connection connection) throws SQLException {
        for (var baseTableName : List.of(
            "documents",
            "chunks",
            "document_status",
            "llm_cache",
            "document_graph_snapshots",
            "chunk_graph_snapshots",
            "document_graph_journals",
            "chunk_graph_journals",
            "relation_assertion",
            "assertion_supersede_link",
            "assertion_cardinality_guard",
            "relation_assertion_participant",
            "relation_assertion_evidence",
            "relation_assertion_retraction",
            "relation_source_replacement",
            "entity_alias_map",
            "alias_version",
            "document_validity",
            "document_lifecycle_event",
            "document_provision_validity",
            "relation_projection_outbox",
            "relation_edge_projection",
            "relation_projection_quarantine_revision",
            "task",
            "task_stage",
            "task_document"
        )) {
            if (!columnExists(connection, baseTableName, "workspace_id")) {
                throw new IllegalStateException(
                    "Oracle shared workspace table is missing workspace_id: " + baseTableName
                );
            }
        }
    }

    private void ensureDocumentStatusMetadataColumn(Connection connection) throws SQLException {
        if (!tableExists(connection, "document_status")
            || columnExists(connection, "document_status", "metadata")) {
            return;
        }
        execute(connection, "ALTER TABLE " + config.qualifiedTableName("document_status")
            + " ADD (metadata CLOB NULL)");
    }

    private void ensureOutboxUncertainColumn(Connection connection) throws SQLException {
        if (!tableExists(connection, "relation_projection_outbox")) {
            return;
        }
        if (!columnExists(connection, "relation_projection_outbox", "projection_uncertain")) {
            execute(connection, "ALTER TABLE " + config.qualifiedTableName("relation_projection_outbox")
                + " ADD (projection_uncertain NUMBER(1) DEFAULT 0 NOT NULL)");
        }
        String indexName = config.indexName("relation_projection_outbox", "outbox_uncertain");
        if (!indexExists(connection, indexName)) {
            execute(connection, "CREATE INDEX " + indexName + " ON "
                + config.qualifiedTableName("relation_projection_outbox")
                + " (workspace_id, projection_uncertain)");
        }
    }

    private boolean tableExists(Connection connection, String baseName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT 1 FROM user_tables WHERE table_name = ?"
        )) {
            statement.setString(1, upper(config.tableName(baseName)));
            try (var resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private boolean columnExists(Connection connection, String baseTableName, String columnName)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT 1 FROM user_tab_columns WHERE table_name = ? AND column_name = ?"
        )) {
            statement.setString(1, upper(config.tableName(baseTableName)));
            statement.setString(2, upper(columnName));
            try (var resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private boolean indexExists(Connection connection, String indexName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT 1 FROM user_indexes WHERE index_name = ?"
        )) {
            statement.setString(1, upper(indexName));
            try (var resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private static String upper(String value) {
        return value.toUpperCase(Locale.ROOT);
    }

    private static void rollback(Connection connection, Exception original) {
        try {
            connection.rollback();
        } catch (SQLException rollbackFailure) {
            original.addSuppressed(rollbackFailure);
        }
    }

    private List<Migration> migrations() {
        return List.of(
            new Migration(1, versionOneDdl()),
            new Migration(2, versionTwoDdl()),
            new Migration(3, versionThreeDdl()),
            new Migration(4, versionFourDdl()),
            new Migration(5, versionFiveDdl()),
            new Migration(6, versionSixDdl())
        );
    }

    private List<Ddl> versionOneDdl() {
        List<Ddl> ddl = new ArrayList<>();
        ddl.add(table("documents", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(191) NOT NULL,
                id VARCHAR2(191) NOT NULL,
                title CLOB NULL,
                content CLOB NULL,
                metadata CLOB NULL,
                PRIMARY KEY (workspace_id, id)
            )
            """.formatted(config.qualifiedTableName("documents"))));
        ddl.add(table("chunks", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(191) NOT NULL,
                id VARCHAR2(191) NOT NULL,
                document_id VARCHAR2(191) NOT NULL,
                text CLOB NULL,
                token_count NUMBER(10) NOT NULL,
                chunk_order NUMBER(10) NOT NULL,
                metadata CLOB NULL,
                PRIMARY KEY (workspace_id, id)
            )
            """.formatted(config.qualifiedTableName("chunks"))));
        ddl.add(index("chunks", "doc_order", "workspace_id, document_id, chunk_order, id"));
        ddl.add(table("document_status", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(191) NOT NULL,
                document_id VARCHAR2(191) NOT NULL,
                status VARCHAR2(64) NOT NULL,
                summary CLOB NULL,
                error_message CLOB NULL,
                metadata CLOB NULL,
                PRIMARY KEY (workspace_id, document_id)
            )
            """.formatted(config.qualifiedTableName("document_status"))));
        return ddl;
    }

    private List<Ddl> versionTwoDdl() {
        List<Ddl> ddl = new ArrayList<>();
        ddl.add(table("task", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(191) NOT NULL,
                task_id VARCHAR2(191) NOT NULL,
                task_type VARCHAR2(64) NOT NULL,
                status VARCHAR2(64) NOT NULL,
                requested_at TIMESTAMP NOT NULL,
                started_at TIMESTAMP NULL,
                finished_at TIMESTAMP NULL,
                summary CLOB NULL,
                error_message CLOB NULL,
                cancel_requested NUMBER(1) DEFAULT 0 NOT NULL,
                metadata CLOB NULL,
                PRIMARY KEY (workspace_id, task_id)
            )
            """.formatted(config.qualifiedTableName("task"))));
        ddl.add(table("task_stage", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(191) NOT NULL,
                task_id VARCHAR2(191) NOT NULL,
                stage VARCHAR2(64) NOT NULL,
                status VARCHAR2(64) NOT NULL,
                sequence NUMBER(10) NOT NULL,
                started_at TIMESTAMP NULL,
                finished_at TIMESTAMP NULL,
                message CLOB NULL,
                error_message CLOB NULL,
                PRIMARY KEY (workspace_id, task_id, stage)
            )
            """.formatted(config.qualifiedTableName("task_stage"))));
        ddl.add(table("task_document", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(191) NOT NULL,
                task_id VARCHAR2(191) NOT NULL,
                document_id VARCHAR2(191) NOT NULL,
                status VARCHAR2(64) NOT NULL,
                chunk_count NUMBER(10) NOT NULL,
                entity_count NUMBER(10) NOT NULL,
                relation_count NUMBER(10) NOT NULL,
                chunk_vector_count NUMBER(10) NOT NULL,
                entity_vector_count NUMBER(10) NOT NULL,
                relation_vector_count NUMBER(10) NOT NULL,
                error_message CLOB NULL,
                PRIMARY KEY (workspace_id, task_id, document_id)
            )
            """.formatted(config.qualifiedTableName("task_document"))));
        return ddl;
    }

    private List<Ddl> versionThreeDdl() {
        List<Ddl> ddl = new ArrayList<>();
        ddl.add(table("document_graph_snapshots", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(191) NOT NULL,
                document_id VARCHAR2(191) NOT NULL,
                version NUMBER(10) NOT NULL,
                status VARCHAR2(64) NOT NULL,
                source VARCHAR2(64) NOT NULL,
                chunk_count NUMBER(10) NOT NULL,
                created_at TIMESTAMP NOT NULL,
                updated_at TIMESTAMP NOT NULL,
                error_message CLOB NULL,
                PRIMARY KEY (workspace_id, document_id)
            )
            """.formatted(config.qualifiedTableName("document_graph_snapshots"))));
        ddl.add(table("chunk_graph_snapshots", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(191) NOT NULL,
                document_id VARCHAR2(191) NOT NULL,
                chunk_id VARCHAR2(191) NOT NULL,
                chunk_order NUMBER(10) NOT NULL,
                content_hash VARCHAR2(255) NOT NULL,
                extract_status VARCHAR2(64) NOT NULL,
                entities CLOB NULL,
                relations CLOB NULL,
                updated_at TIMESTAMP NOT NULL,
                error_message CLOB NULL,
                PRIMARY KEY (workspace_id, document_id, chunk_id)
            )
            """.formatted(config.qualifiedTableName("chunk_graph_snapshots"))));
        ddl.add(index("chunk_graph_snapshots", "doc_order",
            "workspace_id, document_id, chunk_order, chunk_id"));
        ddl.add(table("document_graph_journals", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(191) NOT NULL,
                document_id VARCHAR2(191) NOT NULL,
                snapshot_version NUMBER(10) NOT NULL,
                status VARCHAR2(64) NOT NULL,
                last_mode VARCHAR2(64) NOT NULL,
                expected_entity_count NUMBER(10) NOT NULL,
                expected_relation_count NUMBER(10) NOT NULL,
                materialized_entity_count NUMBER(10) NOT NULL,
                materialized_relation_count NUMBER(10) NOT NULL,
                last_failure_stage VARCHAR2(64) NULL,
                created_at TIMESTAMP NOT NULL,
                updated_at TIMESTAMP NOT NULL,
                error_message CLOB NULL,
                PRIMARY KEY (workspace_id, document_id)
            )
            """.formatted(config.qualifiedTableName("document_graph_journals"))));
        ddl.add(table("chunk_graph_journals", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(191) NOT NULL,
                document_id VARCHAR2(191) NOT NULL,
                chunk_id VARCHAR2(191) NOT NULL,
                snapshot_version NUMBER(10) NOT NULL,
                merge_status VARCHAR2(64) NOT NULL,
                graph_status VARCHAR2(64) NOT NULL,
                expected_entity_keys CLOB NULL,
                expected_relation_keys CLOB NULL,
                materialized_entity_keys CLOB NULL,
                materialized_relation_keys CLOB NULL,
                last_failure_stage VARCHAR2(64) NULL,
                updated_at TIMESTAMP NOT NULL,
                error_message CLOB NULL,
                PRIMARY KEY (workspace_id, document_id, chunk_id)
            )
            """.formatted(config.qualifiedTableName("chunk_graph_journals"))));
        return ddl;
    }

    private List<Ddl> versionFourDdl() {
        List<Ddl> ddl = new ArrayList<>();
        ddl.add(table("llm_cache", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(191) NOT NULL,
                cache_id VARCHAR2(191) NOT NULL,
                value CLOB NULL,
                PRIMARY KEY (workspace_id, cache_id)
            )
            """.formatted(config.qualifiedTableName("llm_cache"))));
        return ddl;
    }

    private List<Ddl> versionFiveDdl() {
        List<Ddl> ddl = new ArrayList<>();
        ddl.add(table("relation_assertion", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(128) NOT NULL,
                assertion_id VARCHAR2(64) NOT NULL,
                fact_id VARCHAR2(64) NOT NULL,
                version_no NUMBER(10) NOT NULL,
                idempotency_key VARCHAR2(128) NOT NULL,
                ontology_version VARCHAR2(128) NULL,
                contract_hash VARCHAR2(128) NULL,
                relation_type VARCHAR2(256) NULL,
                directionality VARCHAR2(32) NOT NULL,
                subject_entity_id VARCHAR2(128) NULL,
                object_entity_id VARCHAR2(128) NULL,
                valid_from_ms NUMBER(19) NULL,
                valid_to_ms NUMBER(19) NULL,
                text_valid_from_ms NUMBER(19) NULL,
                text_valid_to_ms NUMBER(19) NULL,
                valid_from_text VARCHAR2(256) NULL,
                valid_to_text VARCHAR2(256) NULL,
                time_kind VARCHAR2(32) NOT NULL,
                time_precision VARCHAR2(32) NOT NULL,
                time_zone VARCHAR2(64) NULL,
                time_unknown NUMBER(1) DEFAULT 0 NOT NULL,
                validity_source VARCHAR2(32) DEFAULT 'ASSERTION_ONLY' NOT NULL,
                source_document_validity_snapshot_json CLOB NULL,
                document_lifecycle_event_id VARCHAR2(64) NULL,
                source_provision_id VARCHAR2(128) NULL,
                provision_unresolved NUMBER(1) DEFAULT 0 NOT NULL,
                recorded_at_ms NUMBER(19) NOT NULL,
                superseded_at_ms NUMBER(19) NULL,
                retracted_at_ms NUMBER(19) NULL,
                status VARCHAR2(32) NOT NULL,
                end_reason VARCHAR2(32) NULL,
                confidence NUMBER NOT NULL,
                description CLOB NULL,
                keywords CLOB NULL,
                attributes_json CLOB NULL,
                source_document_id VARCHAR2(128) NULL,
                source_revision_id VARCHAR2(128) NULL,
                source_chunk_id VARCHAR2(128) NULL,
                projection_state VARCHAR2(32) NOT NULL,
                projected_edge_id VARCHAR2(64) NULL,
                projected_at_ms NUMBER(19) NULL,
                PRIMARY KEY (workspace_id, assertion_id),
                CONSTRAINT %s UNIQUE (workspace_id, fact_id, version_no),
                CONSTRAINT %s UNIQUE (workspace_id, idempotency_key),
                CONSTRAINT %s CHECK (
                    valid_from_ms IS NULL OR valid_to_ms IS NULL OR valid_from_ms < valid_to_ms
                ),
                CONSTRAINT %s CHECK (
                    end_reason IS NULL
                    OR end_reason IN ('NATURAL', 'CORRECTION', 'RETRACTION', 'LEGACY_SOURCE_MISSING')
                ),
                CONSTRAINT %s CHECK (
                    time_kind <> 'TIMELESS'
                    OR (valid_from_ms IS NULL AND valid_to_ms IS NULL AND time_unknown = 0
                        AND validity_source = 'ASSERTION_ONLY')
                )
            )
            """.formatted(
                config.qualifiedTableName("relation_assertion"),
                uniqueName("relation_assertion", "fact_version"),
                uniqueName("relation_assertion", "idem"),
                config.checkConstraintName("relation_assertion", "interval"),
                config.checkConstraintName("relation_assertion", "end_reason"),
                config.checkConstraintName("relation_assertion", "timeless"))));
        ddl.add(index("relation_assertion", "assertion_subject",
            "workspace_id, relation_type, subject_entity_id, valid_from_ms"));
        ddl.add(index("relation_assertion", "assertion_object",
            "workspace_id, relation_type, object_entity_id, valid_from_ms"));
        ddl.add(index("relation_assertion", "assertion_time",
            "workspace_id, status, valid_from_ms, valid_to_ms"));
        ddl.add(index("relation_assertion", "assertion_version",
            "workspace_id, ontology_version"));
        ddl.add(index("relation_assertion", "assertion_document",
            "workspace_id, source_document_id, validity_source"));
        ddl.add(index("relation_assertion", "assertion_fact",
            "workspace_id, fact_id, recorded_at_ms"));
        ddl.add(index("relation_assertion", "assertion_txn",
            "workspace_id, recorded_at_ms, superseded_at_ms, retracted_at_ms"));
        ddl.add(index("relation_assertion", "assertion_provision",
            "workspace_id, source_provision_id"));
        ddl.add(index("relation_assertion", "assertion_edge",
            "workspace_id, projected_edge_id"));

        ddl.add(table("assertion_supersede_link", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(128) NOT NULL,
                previous_assertion_id VARCHAR2(64) NOT NULL,
                next_assertion_id VARCHAR2(64) NOT NULL,
                linked_at_ms NUMBER(19) NOT NULL,
                link_reason VARCHAR2(32) NOT NULL,
                supersede_op_id VARCHAR2(64) NOT NULL,
                PRIMARY KEY (workspace_id, previous_assertion_id, next_assertion_id)
            )
            """.formatted(config.qualifiedTableName("assertion_supersede_link"))));
        ddl.add(index("assertion_supersede_link", "supersede_op",
            "workspace_id, supersede_op_id"));
        ddl.add(index("assertion_supersede_link", "supersede_next",
            "workspace_id, next_assertion_id"));

        ddl.add(table("assertion_cardinality_guard", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(128) NOT NULL,
                relation_type VARCHAR2(256) NOT NULL,
                key_hash VARCHAR2(128) NOT NULL,
                updated_at_ms NUMBER(19) NOT NULL,
                PRIMARY KEY (workspace_id, relation_type, key_hash)
            )
            """.formatted(config.qualifiedTableName("assertion_cardinality_guard"))));

        ddl.add(table("relation_assertion_participant", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(128) NOT NULL,
                assertion_id VARCHAR2(64) NOT NULL,
                role VARCHAR2(64) NOT NULL,
                entity_id VARCHAR2(128) NOT NULL,
                ordinal NUMBER(10) NOT NULL,
                entity_type VARCHAR2(128) NULL,
                PRIMARY KEY (workspace_id, assertion_id, role, ordinal)
            )
            """.formatted(config.qualifiedTableName("relation_assertion_participant"))));
        ddl.add(index("relation_assertion_participant", "participant_entity",
            "workspace_id, entity_id, role"));

        ddl.add(table("relation_assertion_evidence", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(128) NOT NULL,
                assertion_id VARCHAR2(64) NOT NULL,
                chunk_id VARCHAR2(128) NOT NULL,
                document_id VARCHAR2(128) NULL,
                quote CLOB NULL,
                start_offset NUMBER(10) NOT NULL,
                end_offset NUMBER(10) NOT NULL,
                confidence NUMBER NULL,
                source_file VARCHAR2(512) NULL,
                PRIMARY KEY (workspace_id, assertion_id, chunk_id, start_offset)
            )
            """.formatted(config.qualifiedTableName("relation_assertion_evidence"))));
        ddl.add(index("relation_assertion_evidence", "evidence_document",
            "workspace_id, document_id"));

        ddl.add(table("entity_alias_map", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(128) NOT NULL,
                from_entity_id VARCHAR2(128) NOT NULL,
                to_entity_id VARCHAR2(128) NOT NULL,
                effective_from_ms NUMBER(19) NOT NULL,
                recorded_at_ms NUMBER(19) NOT NULL,
                revoked_at_ms NUMBER(19) NULL,
                revoke_audit_id VARCHAR2(64) NULL,
                audit_id VARCHAR2(64) NULL,
                PRIMARY KEY (workspace_id, from_entity_id, effective_from_ms)
            )
            """.formatted(config.qualifiedTableName("entity_alias_map"))));
        ddl.add(index("entity_alias_map", "alias_resolve",
            "workspace_id, recorded_at_ms, revoked_at_ms"));
        ddl.add(index("entity_alias_map", "alias_target",
            "workspace_id, to_entity_id"));

        ddl.add(table("alias_version", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(128) NOT NULL,
                version NUMBER(19) NOT NULL,
                updated_at_ms NUMBER(19) NOT NULL,
                PRIMARY KEY (workspace_id)
            )
            """.formatted(config.qualifiedTableName("alias_version"))));

        ddl.add(table("document_validity", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(128) NOT NULL,
                document_id VARCHAR2(128) NOT NULL,
                document_family_id VARCHAR2(128) NULL,
                topic_key VARCHAR2(256) NULL,
                document_type VARCHAR2(32) NOT NULL,
                title VARCHAR2(512) NULL,
                issuer VARCHAR2(256) NULL,
                jurisdiction VARCHAR2(256) NULL,
                document_number VARCHAR2(128) NULL,
                version_label VARCHAR2(64) NULL,
                published_at_ms NUMBER(19) NULL,
                in_force_windows_json CLOB NULL,
                first_in_force_ms NUMBER(19) NULL,
                last_in_force_ms NUMBER(19) NULL,
                current_window_from_ms NUMBER(19) NULL,
                current_window_to_ms NUMBER(19) NULL,
                time_precision VARCHAR2(32) NULL,
                time_zone VARCHAR2(64) NULL,
                validity_unknown NUMBER(1) DEFAULT 0 NOT NULL,
                status VARCHAR2(32) NOT NULL,
                event_high_watermark NUMBER(19) DEFAULT 0 NOT NULL,
                supersedes_document_id VARCHAR2(128) NULL,
                superseded_by_document_id VARCHAR2(128) NULL,
                amends_document_ids_json CLOB NULL,
                source_chunk_id VARCHAR2(128) NULL,
                updated_at_ms NUMBER(19) NOT NULL,
                PRIMARY KEY (workspace_id, document_id)
            )
            """.formatted(config.qualifiedTableName("document_validity"))));
        ddl.add(index("document_validity", "document_validity_type",
            "workspace_id, document_type, status"));
        ddl.add(index("document_validity", "document_validity_number",
            "workspace_id, document_number"));
        ddl.add(index("document_validity", "document_validity_scope",
            "workspace_id, document_family_id, topic_key, document_type"));
        ddl.add(index("document_validity", "document_validity_range",
            "workspace_id, document_type, first_in_force_ms, last_in_force_ms"));
        ddl.add(index("document_validity", "document_validity_latest",
            "workspace_id, topic_key, document_type, current_window_from_ms"));

        ddl.add(table("document_lifecycle_event", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(128) NOT NULL,
                event_id VARCHAR2(64) NOT NULL,
                document_id VARCHAR2(128) NOT NULL,
                sequence NUMBER(19) NOT NULL,
                event_key VARCHAR2(128) NOT NULL,
                event_type VARCHAR2(32) NOT NULL,
                effective_at_ms NUMBER(19) NULL,
                effective_to_ms NUMBER(19) NULL,
                recorded_at_ms NUMBER(19) NOT NULL,
                time_precision VARCHAR2(32) NULL,
                source_document_id VARCHAR2(128) NULL,
                target_provision_id VARCHAR2(128) NULL,
                override_document_window NUMBER(1) DEFAULT 0 NOT NULL,
                corrects_event_id VARCHAR2(64) NULL,
                corrections_json CLOB NULL,
                reason CLOB NULL,
                operator VARCHAR2(128) NULL,
                validity_unknown NUMBER(1) DEFAULT 0 NOT NULL,
                PRIMARY KEY (workspace_id, event_id),
                CONSTRAINT %s UNIQUE (workspace_id, document_id, sequence),
                CONSTRAINT %s UNIQUE (workspace_id, document_id, event_key),
                CONSTRAINT %s CHECK (
                    effective_at_ms IS NOT NULL OR event_type = 'PUBLISH'
                ),
                CONSTRAINT %s CHECK (
                    effective_to_ms IS NULL OR effective_at_ms IS NULL OR effective_to_ms > effective_at_ms
                ),
                CONSTRAINT %s CHECK (
                    override_document_window = 0
                    OR (target_provision_id IS NOT NULL AND event_type <> 'PUBLISH')
                )
            )
            """.formatted(
                config.qualifiedTableName("document_lifecycle_event"),
                uniqueName("document_lifecycle_event", "sequence"),
                uniqueName("document_lifecycle_event", "event_key"),
                config.checkConstraintName("document_lifecycle_event", "dates"),
                config.checkConstraintName("document_lifecycle_event", "range"),
                config.checkConstraintName("document_lifecycle_event", "override"))));
        ddl.add(index("document_lifecycle_event", "document_event_time",
            "workspace_id, document_id, effective_at_ms, sequence"));
        ddl.add(index("document_lifecycle_event", "document_event_recorded",
            "workspace_id, document_id, recorded_at_ms"));

        ddl.add(table("document_provision_validity", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(128) NOT NULL,
                document_id VARCHAR2(128) NOT NULL,
                provision_id VARCHAR2(128) NOT NULL,
                provision_label VARCHAR2(512) NULL,
                chunk_id VARCHAR2(128) NULL,
                in_force_windows_json CLOB NULL,
                first_in_force_ms NUMBER(19) NULL,
                last_in_force_ms NUMBER(19) NULL,
                time_precision VARCHAR2(32) NULL,
                time_zone VARCHAR2(64) NULL,
                validity_unknown NUMBER(1) DEFAULT 0 NOT NULL,
                override_document_window NUMBER(1) DEFAULT 0 NOT NULL,
                source_event_id VARCHAR2(64) NULL,
                PRIMARY KEY (workspace_id, document_id, provision_id)
            )
            """.formatted(config.qualifiedTableName("document_provision_validity"))));
        ddl.add(index("document_provision_validity", "document_provision_range",
            "workspace_id, document_id, first_in_force_ms, last_in_force_ms"));

        ddl.add(table("relation_projection_outbox", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(128) NOT NULL,
                event_id VARCHAR2(64) NOT NULL,
                edge_id VARCHAR2(64) NOT NULL,
                assertion_id VARCHAR2(64) NULL,
                fact_id VARCHAR2(64) NULL,
                event_type VARCHAR2(32) NOT NULL,
                event_key VARCHAR2(128) NOT NULL,
                payload_version NUMBER(19) NOT NULL,
                source_watermark NUMBER(19) NOT NULL,
                projection_version NUMBER(19) NULL,
                attempts NUMBER(10) DEFAULT 0 NOT NULL,
                next_attempt_at NUMBER(19) NULL,
                last_error CLOB NULL,
                lease_owner VARCHAR2(128) NULL,
                lease_until NUMBER(19) NULL,
                lease_generation NUMBER(19) DEFAULT 0 NOT NULL,
                tombstone NUMBER(1) DEFAULT 0 NOT NULL,
                dead_letter NUMBER(1) DEFAULT 0 NOT NULL,
                processed_at NUMBER(19) NULL,
                projection_uncertain NUMBER(1) DEFAULT 0 NOT NULL,
                created_at NUMBER(19) NOT NULL,
                PRIMARY KEY (workspace_id, event_id),
                CONSTRAINT %s UNIQUE (workspace_id, event_key)
            )
            """.formatted(
                config.qualifiedTableName("relation_projection_outbox"),
                uniqueName("relation_projection_outbox", "event_key"))));
        ddl.add(index("relation_projection_outbox", "outbox_pending",
            "workspace_id, processed_at, lease_until, next_attempt_at"));
        ddl.add(index("relation_projection_outbox", "outbox_uncertain",
            "workspace_id, projection_uncertain"));
        ddl.add(index("relation_projection_outbox", "outbox_edge",
            "workspace_id, edge_id"));

        ddl.add(table("relation_edge_projection", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(128) NOT NULL,
                edge_id VARCHAR2(64) NOT NULL,
                relation_type VARCHAR2(256) NULL,
                directionality VARCHAR2(32) NOT NULL,
                src_id VARCHAR2(128) NULL,
                tgt_id VARCHAR2(128) NULL,
                validity_windows_json CLOB NULL,
                valid_from_ms NUMBER(19) NULL,
                valid_to_ms NUMBER(19) NULL,
                primary_time_kind VARCHAR2(32) NOT NULL,
                time_kinds_json CLOB NULL,
                time_precision VARCHAR2(32) NOT NULL,
                time_unknown NUMBER(1) DEFAULT 0 NOT NULL,
                status VARCHAR2(32) NOT NULL,
                assertion_ids_json CLOB NULL,
                fact_ids_json CLOB NULL,
                document_scoped NUMBER(1) DEFAULT 0 NOT NULL,
                document_ids_json CLOB NULL,
                ontology_version VARCHAR2(128) NULL,
                contract_hash VARCHAR2(128) NULL,
                confidence NUMBER DEFAULT 0 NOT NULL,
                attributes_json CLOB NULL,
                attribute_conflicts_json CLOB NULL,
                description CLOB NULL,
                keywords CLOB NULL,
                weight NUMBER DEFAULT 0 NOT NULL,
                source_chunk_ids_json CLOB NULL,
                file_paths_json CLOB NULL,
                projection_version NUMBER(19) NOT NULL,
                source_watermark NUMBER(19) DEFAULT 0 NOT NULL,
                tombstone NUMBER(1) DEFAULT 0 NOT NULL,
                projection_dirty NUMBER(1) DEFAULT 0 NOT NULL,
                updated_at_ms NUMBER(19) NOT NULL,
                PRIMARY KEY (workspace_id, edge_id)
            )
            """.formatted(config.qualifiedTableName("relation_edge_projection"))));
        ddl.add(index("relation_edge_projection", "projection_tombstone",
            "workspace_id, tombstone"));
        ddl.add(index("relation_edge_projection", "projection_watermark",
            "workspace_id, source_watermark, projection_version"));

        ddl.add(table("relation_projection_quarantine_revision", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(128) NOT NULL,
                revision NUMBER(19) DEFAULT 0 NOT NULL,
                PRIMARY KEY (workspace_id)
            )
            """.formatted(config.qualifiedTableName("relation_projection_quarantine_revision"))));
        return ddl;
    }

    private List<Ddl> versionSixDdl() {
        List<Ddl> ddl = new ArrayList<>();
        ddl.add(table("relation_source_replacement", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(191) NOT NULL,
                operation_id VARCHAR2(191) NOT NULL,
                document_id VARCHAR2(191) NOT NULL,
                replaced_chunk_ids_json CLOB NULL,
                status VARCHAR2(32) NOT NULL,
                reason VARCHAR2(128) NULL,
                actor VARCHAR2(191) NULL,
                task_id VARCHAR2(191) NULL,
                registered_at_ms NUMBER(19) NOT NULL,
                completed_at_ms NUMBER(19) NULL,
                failure_reason CLOB NULL,
                PRIMARY KEY (workspace_id, operation_id)
            )
            """.formatted(config.qualifiedTableName("relation_source_replacement"))));
        ddl.add(index("relation_source_replacement", "source_replacement_document",
            "workspace_id, document_id, status"));

        ddl.add(table("relation_assertion_retraction", """
            CREATE TABLE %s (
                workspace_id VARCHAR2(191) NOT NULL,
                assertion_id VARCHAR2(64) NOT NULL,
                retracted_at_ms NUMBER(19) NOT NULL,
                reason VARCHAR2(128) NOT NULL,
                actor VARCHAR2(191) NULL,
                task_id VARCHAR2(191) NULL,
                operation_id VARCHAR2(191) NULL,
                recorded_at_ms NUMBER(19) NOT NULL,
                PRIMARY KEY (workspace_id, assertion_id)
            )
            """.formatted(config.qualifiedTableName("relation_assertion_retraction"))));
        ddl.add(index("relation_assertion_retraction", "retraction_operation",
            "workspace_id, operation_id"));
        return ddl;
    }

    private Ddl table(String baseName, String sql) {
        return new Ddl(baseName, config.tableName(baseName), true, sql);
    }

    private Ddl index(String baseName, String suffix, String columns) {
        String name = config.indexName(baseName, suffix);
        return new Ddl(baseName, name, false,
            "CREATE INDEX " + name + " ON " + config.qualifiedTableName(baseName)
                + " (" + columns + ")");
    }

    private String uniqueName(String baseName, String suffix) {
        String desired = "uq_" + config.tableName(baseName) + "_" + suffix;
        return SqlIdentifiers.shorten(desired, dialect.maxIdentifierLength());
    }

    private record Ddl(String baseName, String objectName, boolean table, String sql) {
    }

    private record Migration(int version, List<Ddl> ddl) {
    }
}
