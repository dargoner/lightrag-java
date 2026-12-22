package io.github.lightrag.storage.mysql;

import io.github.lightrag.storage.jdbc.SqlStorageConfig;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import javax.sql.DataSource;

public final class MySqlSchemaManager {
    private static final String STORAGE_SCHEMA_KEY = "storage";
    private static final String CHUNKS_DOCUMENT_ORDER_INDEX = "doc_order_idx";
    private static final String CHUNK_GRAPH_SNAPSHOTS_DOCUMENT_ORDER_INDEX = "doc_order_idx";
    private static final String CHUNK_GRAPH_JOURNALS_DOCUMENT_CHUNK_INDEX = "doc_chunk_idx";

    private final DataSource dataSource;
    private final SqlStorageConfig config;
    private final List<String> bootstrapStatements;

    public MySqlSchemaManager(DataSource dataSource, MySqlStorageConfig config) {
        this(dataSource, (SqlStorageConfig) config, null);
    }

    public MySqlSchemaManager(DataSource dataSource, SqlStorageConfig config) {
        this(dataSource, config, null);
    }

    MySqlSchemaManager(DataSource dataSource, SqlStorageConfig config, List<String> bootstrapStatements) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.config = Objects.requireNonNull(config, "config");
        this.bootstrapStatements = bootstrapStatements;
    }

    public void bootstrap() {
        try (var connection = dataSource.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try (var statement = connection.createStatement()) {
                try {
                    ensureSchemaVersionTable(statement);
                    var currentVersion = loadCurrentVersion(connection);
                    if (currentVersion.isEmpty()) {
                        rejectLegacySchemaIfPresent(connection);
                        applyMissingMigrations(statement, 0);
                    } else if (currentVersion.get() > latestSchemaVersion()) {
                        throw new IllegalStateException(
                            "Unsupported MySQL schema version: found "
                                + currentVersion.get()
                                + " but this SDK supports up to "
                                + latestSchemaVersion()
                        );
                    } else if (currentVersion.get() < latestSchemaVersion()) {
                        applyMissingMigrations(statement, currentVersion.get());
                    } else {
                        replayAppliedMigrations(statement, currentVersion.get());
                    }
                    ensureDocumentStatusMetadataColumn(connection, statement);
                    ensureOutboxUncertainColumn(connection, statement);
                    validateWorkspaceColumns(connection);
                    connection.commit();
                } catch (RuntimeException exception) {
                    rollback(connection, exception);
                    throw exception;
                } catch (SQLException exception) {
                    rollback(connection, exception);
                    throw new IllegalStateException("Failed to bootstrap MySQL schema", exception);
                }
            } finally {
                restoreAutoCommit(connection, originalAutoCommit);
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("Failed to bootstrap MySQL schema", exception);
        }
    }

    private void applyMissingMigrations(Statement statement, int currentVersion) throws SQLException {
        for (var migration : migrations()) {
            if (migration.version() <= currentVersion) {
                continue;
            }
            for (var sql : migration.statements()) {
                statement.execute(sql);
            }
            storeSchemaVersion(statement.getConnection(), migration.version());
        }
    }

    private void replayAppliedMigrations(Statement statement, int currentVersion) throws SQLException {
        for (var migration : migrations()) {
            if (migration.version() > currentVersion) {
                continue;
            }
            for (var sql : migration.statements()) {
                statement.execute(sql);
            }
        }
    }

    private List<Migration> migrations() {
        return List.of(
            new Migration(1, versionOneStatements()),
            new Migration(2, versionTwoStatements()),
            new Migration(3, versionThreeStatements()),
            new Migration(4, versionFourStatements()),
            new Migration(5, versionFiveStatements()),
            new Migration(6, versionSixStatements())
        );
    }

    private int latestSchemaVersion() {
        return migrations().get(migrations().size() - 1).version();
    }

    private List<String> versionOneStatements() {
        if (bootstrapStatements != null) {
            return bootstrapStatements;
        }
        return List.of(
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(191) NOT NULL,
                    id VARCHAR(191) NOT NULL,
                    title TEXT NOT NULL,
                    content LONGTEXT NOT NULL,
                    metadata LONGTEXT NOT NULL,
                    PRIMARY KEY (workspace_id, id)
                )
                """.formatted(config.qualifiedTableName("documents")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(191) NOT NULL,
                    id VARCHAR(191) NOT NULL,
                    document_id VARCHAR(191) NOT NULL,
                    text LONGTEXT NOT NULL,
                    token_count INT NOT NULL,
                    chunk_order INT NOT NULL,
                    metadata LONGTEXT NOT NULL,
                    PRIMARY KEY (workspace_id, id),
                    KEY %s (workspace_id, document_id, chunk_order, id)
                )
                """.formatted(
                config.qualifiedTableName("chunks"),
                CHUNKS_DOCUMENT_ORDER_INDEX
            ),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(191) NOT NULL,
                    document_id VARCHAR(191) NOT NULL,
                    status VARCHAR(64) NOT NULL,
                    summary TEXT NOT NULL,
                    error_message TEXT NULL,
                    metadata LONGTEXT NOT NULL,
                    PRIMARY KEY (workspace_id, document_id)
                )
                """.formatted(config.qualifiedTableName("document_status"))
        );
    }

    private List<String> versionTwoStatements() {
        return List.of(
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(191) NOT NULL,
                    task_id VARCHAR(191) NOT NULL,
                    task_type VARCHAR(64) NOT NULL,
                    status VARCHAR(64) NOT NULL,
                    requested_at TIMESTAMP NOT NULL,
                    started_at TIMESTAMP NULL,
                    finished_at TIMESTAMP NULL,
                    summary TEXT NOT NULL,
                    error_message TEXT NULL,
                    cancel_requested BOOLEAN NOT NULL DEFAULT FALSE,
                    metadata LONGTEXT NOT NULL,
                    PRIMARY KEY (workspace_id, task_id)
                )
                """.formatted(config.qualifiedTableName("task")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(191) NOT NULL,
                    task_id VARCHAR(191) NOT NULL,
                    stage VARCHAR(64) NOT NULL,
                    status VARCHAR(64) NOT NULL,
                    sequence INT NOT NULL,
                    started_at TIMESTAMP NULL,
                    finished_at TIMESTAMP NULL,
                    message TEXT NOT NULL,
                    error_message TEXT NULL,
                    PRIMARY KEY (workspace_id, task_id, stage)
                )
                """.formatted(config.qualifiedTableName("task_stage")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(191) NOT NULL,
                    task_id VARCHAR(191) NOT NULL,
                    document_id VARCHAR(191) NOT NULL,
                    status VARCHAR(64) NOT NULL,
                    chunk_count INT NOT NULL,
                    entity_count INT NOT NULL,
                    relation_count INT NOT NULL,
                    chunk_vector_count INT NOT NULL,
                    entity_vector_count INT NOT NULL,
                    relation_vector_count INT NOT NULL,
                    error_message TEXT NULL,
                    PRIMARY KEY (workspace_id, task_id, document_id)
                )
                """.formatted(config.qualifiedTableName("task_document"))
        );
    }

    private List<String> versionThreeStatements() {
        return List.of(
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(191) NOT NULL,
                    document_id VARCHAR(191) NOT NULL,
                    version INT NOT NULL,
                    status VARCHAR(64) NOT NULL,
                    source VARCHAR(64) NOT NULL,
                    chunk_count INT NOT NULL,
                    created_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL,
                    error_message TEXT NULL,
                    PRIMARY KEY (workspace_id, document_id)
                )
                """.formatted(config.qualifiedTableName("document_graph_snapshots")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(191) NOT NULL,
                    document_id VARCHAR(191) NOT NULL,
                    chunk_id VARCHAR(191) NOT NULL,
                    chunk_order INT NOT NULL,
                    content_hash VARCHAR(255) NOT NULL,
                    extract_status VARCHAR(64) NOT NULL,
                    entities LONGTEXT NOT NULL,
                    relations LONGTEXT NOT NULL,
                    updated_at TIMESTAMP NOT NULL,
                    error_message TEXT NULL,
                    PRIMARY KEY (workspace_id, document_id, chunk_id),
                    KEY %s (workspace_id, document_id, chunk_order, chunk_id)
                )
                """.formatted(
                config.qualifiedTableName("chunk_graph_snapshots"),
                CHUNK_GRAPH_SNAPSHOTS_DOCUMENT_ORDER_INDEX
            ),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(191) NOT NULL,
                    document_id VARCHAR(191) NOT NULL,
                    snapshot_version INT NOT NULL,
                    status VARCHAR(64) NOT NULL,
                    last_mode VARCHAR(64) NOT NULL,
                    expected_entity_count INT NOT NULL,
                    expected_relation_count INT NOT NULL,
                    materialized_entity_count INT NOT NULL,
                    materialized_relation_count INT NOT NULL,
                    last_failure_stage VARCHAR(64) NULL,
                    created_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL,
                    error_message TEXT NULL,
                    PRIMARY KEY (workspace_id, document_id)
                )
                """.formatted(config.qualifiedTableName("document_graph_journals")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(191) NOT NULL,
                    document_id VARCHAR(191) NOT NULL,
                    chunk_id VARCHAR(191) NOT NULL,
                    snapshot_version INT NOT NULL,
                    merge_status VARCHAR(64) NOT NULL,
                    graph_status VARCHAR(64) NOT NULL,
                    expected_entity_keys LONGTEXT NOT NULL,
                    expected_relation_keys LONGTEXT NOT NULL,
                    materialized_entity_keys LONGTEXT NOT NULL,
                    materialized_relation_keys LONGTEXT NOT NULL,
                    last_failure_stage VARCHAR(64) NULL,
                    updated_at TIMESTAMP NOT NULL,
                    error_message TEXT NULL,
                    PRIMARY KEY (workspace_id, document_id, chunk_id),
                    KEY %s (workspace_id, document_id, chunk_id)
                )
                """.formatted(
                config.qualifiedTableName("chunk_graph_journals"),
                CHUNK_GRAPH_JOURNALS_DOCUMENT_CHUNK_INDEX
            )
        );
    }

    private List<String> versionFourStatements() {
        return List.of(
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(191) NOT NULL,
                    cache_id VARCHAR(191) NOT NULL,
                    value LONGTEXT NOT NULL,
                    PRIMARY KEY (workspace_id, cache_id)
                )
                """.formatted(config.qualifiedTableName("llm_cache"))
        );
    }

    /**
     * Bitemporal persistence: assertion layer, document validity, projection outbox and projection
     * read model. Every table is workspace scoped. Indexes are declared inline so replaying this
     * migration on an already-upgraded schema is a no-op.
     */
    private List<String> versionFiveStatements() {
        return List.of(
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    assertion_id VARCHAR(64) NOT NULL,
                    fact_id VARCHAR(64) NOT NULL,
                    version_no INT NOT NULL,
                    idempotency_key VARCHAR(128) NOT NULL,
                    ontology_version VARCHAR(128) NULL,
                    contract_hash VARCHAR(128) NULL,
                    relation_type VARCHAR(256) NOT NULL,
                    directionality VARCHAR(32) NOT NULL,
                    subject_entity_id VARCHAR(128) NULL,
                    object_entity_id VARCHAR(128) NULL,
                    valid_from_ms BIGINT NULL,
                    valid_to_ms BIGINT NULL,
                    text_valid_from_ms BIGINT NULL,
                    text_valid_to_ms BIGINT NULL,
                    valid_from_text VARCHAR(256) NULL,
                    valid_to_text VARCHAR(256) NULL,
                    time_kind VARCHAR(32) NOT NULL,
                    time_precision VARCHAR(32) NOT NULL,
                    time_zone VARCHAR(64) NULL,
                    time_unknown BOOLEAN NOT NULL DEFAULT FALSE,
                    validity_source VARCHAR(32) NOT NULL DEFAULT 'ASSERTION_ONLY',
                    source_document_validity_snapshot_json JSON NULL,
                    document_lifecycle_event_id VARCHAR(64) NULL,
                    source_provision_id VARCHAR(128) NULL,
                    provision_unresolved BOOLEAN NOT NULL DEFAULT FALSE,
                    recorded_at_ms BIGINT NOT NULL,
                    superseded_at_ms BIGINT NULL,
                    retracted_at_ms BIGINT NULL,
                    status VARCHAR(32) NOT NULL,
                    end_reason VARCHAR(32) NULL,
                    confidence DOUBLE NOT NULL,
                    description TEXT NULL,
                    keywords TEXT NULL,
                    attributes_json JSON NULL,
                    source_document_id VARCHAR(128) NULL,
                    source_revision_id VARCHAR(128) NULL,
                    source_chunk_id VARCHAR(128) NULL,
                    projection_state VARCHAR(32) NOT NULL,
                    projected_edge_id VARCHAR(64) NULL,
                    projected_at_ms BIGINT NULL,
                    PRIMARY KEY (workspace_id, assertion_id),
                    UNIQUE KEY uq_assertion_fact_version (workspace_id, fact_id, version_no),
                    UNIQUE KEY uq_assertion_idem (workspace_id, idempotency_key),
                    CONSTRAINT %s CHECK (
                        valid_from_ms IS NULL OR valid_to_ms IS NULL OR valid_from_ms < valid_to_ms
                    ),
                    CONSTRAINT %s CHECK (
                        end_reason IS NULL
                        OR end_reason IN ('NATURAL', 'CORRECTION', 'RETRACTION', 'LEGACY_SOURCE_MISSING')
                    ),
                    CONSTRAINT %s CHECK (
                        time_kind <> 'TIMELESS'
                        OR (valid_from_ms IS NULL AND valid_to_ms IS NULL AND time_unknown = FALSE
                            AND validity_source = 'ASSERTION_ONLY')
                    ),
                    KEY idx_assertion_subject (workspace_id, relation_type, subject_entity_id, valid_from_ms),
                    KEY idx_assertion_object (workspace_id, relation_type, object_entity_id, valid_from_ms),
                    KEY idx_assertion_time (workspace_id, status, valid_from_ms, valid_to_ms),
                    KEY idx_assertion_version (workspace_id, ontology_version),
                    KEY idx_assertion_document (workspace_id, source_document_id, validity_source),
                    KEY idx_assertion_fact (workspace_id, fact_id, recorded_at_ms),
                    KEY idx_assertion_txn (workspace_id, recorded_at_ms, superseded_at_ms, retracted_at_ms),
                    KEY idx_assertion_provision (workspace_id, source_provision_id),
                    KEY idx_assertion_edge (workspace_id, projected_edge_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """.formatted(
                    config.qualifiedTableName("relation_assertion"),
                    config.checkConstraintName("relation_assertion", "interval"),
                    config.checkConstraintName("relation_assertion", "end_reason"),
                    config.checkConstraintName("relation_assertion", "timeless")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    previous_assertion_id VARCHAR(64) NOT NULL,
                    next_assertion_id VARCHAR(64) NOT NULL,
                    linked_at_ms BIGINT NOT NULL,
                    link_reason VARCHAR(32) NOT NULL,
                    supersede_op_id VARCHAR(64) NOT NULL,
                    PRIMARY KEY (workspace_id, previous_assertion_id, next_assertion_id),
                    KEY idx_supersede_op (workspace_id, supersede_op_id),
                    KEY idx_supersede_next (workspace_id, next_assertion_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """.formatted(config.qualifiedTableName("assertion_supersede_link")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    relation_type VARCHAR(256) NOT NULL,
                    key_hash VARCHAR(128) NOT NULL,
                    updated_at_ms BIGINT NOT NULL,
                    PRIMARY KEY (workspace_id, relation_type, key_hash)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """.formatted(config.qualifiedTableName("assertion_cardinality_guard")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    assertion_id VARCHAR(64) NOT NULL,
                    role VARCHAR(64) NOT NULL,
                    entity_id VARCHAR(128) NOT NULL,
                    ordinal INT NOT NULL,
                    entity_type VARCHAR(128) NULL,
                    PRIMARY KEY (workspace_id, assertion_id, role, ordinal),
                    KEY idx_participant_entity (workspace_id, entity_id, role)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """.formatted(config.qualifiedTableName("relation_assertion_participant")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    assertion_id VARCHAR(64) NOT NULL,
                    chunk_id VARCHAR(128) NOT NULL,
                    document_id VARCHAR(128) NULL,
                    quote TEXT NULL,
                    start_offset INT NOT NULL,
                    end_offset INT NOT NULL,
                    confidence DOUBLE NULL,
                    source_file VARCHAR(512) NULL,
                    PRIMARY KEY (workspace_id, assertion_id, chunk_id, start_offset),
                    KEY idx_evidence_document (workspace_id, document_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """.formatted(config.qualifiedTableName("relation_assertion_evidence")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    from_entity_id VARCHAR(128) NOT NULL,
                    to_entity_id VARCHAR(128) NOT NULL,
                    effective_from_ms BIGINT NOT NULL,
                    recorded_at_ms BIGINT NOT NULL,
                    revoked_at_ms BIGINT NULL,
                    revoke_audit_id VARCHAR(64) NULL,
                    audit_id VARCHAR(64) NULL,
                    PRIMARY KEY (workspace_id, from_entity_id, effective_from_ms),
                    KEY idx_alias_resolve (workspace_id, recorded_at_ms, revoked_at_ms),
                    KEY idx_alias_target (workspace_id, to_entity_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """.formatted(config.qualifiedTableName("entity_alias_map")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    version BIGINT NOT NULL,
                    updated_at_ms BIGINT NOT NULL,
                    PRIMARY KEY (workspace_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """.formatted(config.qualifiedTableName("alias_version")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    document_id VARCHAR(128) NOT NULL,
                    document_family_id VARCHAR(128) NULL,
                    topic_key VARCHAR(256) NULL,
                    document_type VARCHAR(32) NOT NULL,
                    title VARCHAR(512) NULL,
                    issuer VARCHAR(256) NULL,
                    jurisdiction VARCHAR(256) NULL,
                    document_number VARCHAR(128) NULL,
                    version_label VARCHAR(64) NULL,
                    published_at_ms BIGINT NULL,
                    in_force_windows_json JSON NOT NULL,
                    first_in_force_ms BIGINT NULL,
                    last_in_force_ms BIGINT NULL,
                    current_window_from_ms BIGINT NULL,
                    current_window_to_ms BIGINT NULL,
                    time_precision VARCHAR(32) NULL,
                    time_zone VARCHAR(64) NULL,
                    validity_unknown BOOLEAN NOT NULL DEFAULT FALSE,
                    status VARCHAR(32) NOT NULL,
                    event_high_watermark BIGINT NOT NULL DEFAULT 0,
                    supersedes_document_id VARCHAR(128) NULL,
                    superseded_by_document_id VARCHAR(128) NULL,
                    amends_document_ids_json JSON NULL,
                    source_chunk_id VARCHAR(128) NULL,
                    updated_at_ms BIGINT NOT NULL,
                    PRIMARY KEY (workspace_id, document_id),
                    KEY idx_document_validity_type (workspace_id, document_type, status),
                    KEY idx_document_validity_number (workspace_id, document_number),
                    KEY idx_document_validity_scope (workspace_id, document_family_id, topic_key, document_type),
                    KEY idx_document_validity_range (workspace_id, document_type, first_in_force_ms, last_in_force_ms),
                    KEY idx_document_validity_latest (workspace_id, topic_key, document_type, current_window_from_ms)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """.formatted(config.qualifiedTableName("document_validity")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    event_id VARCHAR(64) NOT NULL,
                    document_id VARCHAR(128) NOT NULL,
                    sequence BIGINT NOT NULL,
                    event_key VARCHAR(128) NOT NULL,
                    event_type VARCHAR(32) NOT NULL,
                    effective_at_ms BIGINT NULL,
                    effective_to_ms BIGINT NULL,
                    recorded_at_ms BIGINT NOT NULL,
                    time_precision VARCHAR(32) NULL,
                    source_document_id VARCHAR(128) NULL,
                    target_provision_id VARCHAR(128) NULL,
                    override_document_window BOOLEAN NOT NULL DEFAULT FALSE,
                    corrects_event_id VARCHAR(64) NULL,
                    corrections_json JSON NULL,
                    reason TEXT NULL,
                    operator VARCHAR(128) NULL,
                    validity_unknown BOOLEAN NOT NULL DEFAULT FALSE,
                    PRIMARY KEY (workspace_id, event_id),
                    UNIQUE KEY uq_document_event_sequence (workspace_id, document_id, sequence),
                    UNIQUE KEY uq_document_event_key (workspace_id, document_id, event_key),
                    CONSTRAINT %s CHECK (
                        effective_at_ms IS NOT NULL OR event_type = 'PUBLISH'
                    ),
                    CONSTRAINT %s CHECK (
                        effective_to_ms IS NULL OR effective_at_ms IS NULL OR effective_to_ms > effective_at_ms
                    ),
                    CONSTRAINT %s CHECK (
                        override_document_window = FALSE
                        OR (target_provision_id IS NOT NULL AND event_type <> 'PUBLISH')
                    ),
                    KEY idx_document_event_time (workspace_id, document_id, effective_at_ms, sequence),
                    KEY idx_document_event_recorded (workspace_id, document_id, recorded_at_ms)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """.formatted(
                    config.qualifiedTableName("document_lifecycle_event"),
                    config.checkConstraintName("document_lifecycle_event", "dates"),
                    config.checkConstraintName("document_lifecycle_event", "range"),
                    config.checkConstraintName("document_lifecycle_event", "override")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    document_id VARCHAR(128) NOT NULL,
                    provision_id VARCHAR(128) NOT NULL,
                    provision_label VARCHAR(512) NULL,
                    chunk_id VARCHAR(128) NULL,
                    in_force_windows_json JSON NOT NULL,
                    first_in_force_ms BIGINT NULL,
                    last_in_force_ms BIGINT NULL,
                    time_precision VARCHAR(32) NULL,
                    time_zone VARCHAR(64) NULL,
                    validity_unknown BOOLEAN NOT NULL DEFAULT FALSE,
                    override_document_window BOOLEAN NOT NULL DEFAULT FALSE,
                    source_event_id VARCHAR(64) NULL,
                    PRIMARY KEY (workspace_id, document_id, provision_id),
                    KEY idx_document_provision_range (workspace_id, document_id, first_in_force_ms, last_in_force_ms)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """.formatted(config.qualifiedTableName("document_provision_validity")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    event_id VARCHAR(64) NOT NULL,
                    edge_id VARCHAR(64) NOT NULL,
                    assertion_id VARCHAR(64) NULL,
                    fact_id VARCHAR(64) NULL,
                    event_type VARCHAR(32) NOT NULL,
                    event_key VARCHAR(128) NOT NULL,
                    payload_version BIGINT NOT NULL,
                    source_watermark BIGINT NOT NULL,
                    projection_version BIGINT NULL,
                    attempts INT NOT NULL DEFAULT 0,
                    next_attempt_at BIGINT NULL,
                    last_error TEXT NULL,
                    lease_owner VARCHAR(128) NULL,
                    lease_until BIGINT NULL,
                    lease_generation BIGINT NOT NULL DEFAULT 0,
                    tombstone BOOLEAN NOT NULL DEFAULT FALSE,
                    dead_letter BOOLEAN NOT NULL DEFAULT FALSE,
                    processed_at BIGINT NULL,
                    projection_uncertain BOOLEAN NOT NULL DEFAULT FALSE,
                    created_at BIGINT NOT NULL,
                    PRIMARY KEY (workspace_id, event_id),
                    UNIQUE KEY uq_outbox_event_key (workspace_id, event_key),
                    KEY idx_outbox_pending (workspace_id, processed_at, lease_until, next_attempt_at),
                    KEY idx_outbox_uncertain (workspace_id, projection_uncertain),
                    KEY idx_outbox_edge (workspace_id, edge_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """.formatted(config.qualifiedTableName("relation_projection_outbox")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    edge_id VARCHAR(64) NOT NULL,
                    relation_type VARCHAR(256) NOT NULL,
                    directionality VARCHAR(32) NOT NULL,
                    src_id VARCHAR(128) NOT NULL,
                    tgt_id VARCHAR(128) NOT NULL,
                    validity_windows_json JSON NULL,
                    valid_from_ms BIGINT NULL,
                    valid_to_ms BIGINT NULL,
                    primary_time_kind VARCHAR(32) NOT NULL,
                    time_kinds_json JSON NULL,
                    time_precision VARCHAR(32) NOT NULL,
                    time_unknown BOOLEAN NOT NULL DEFAULT FALSE,
                    status VARCHAR(32) NOT NULL,
                    assertion_ids_json JSON NULL,
                    fact_ids_json JSON NULL,
                    document_scoped BOOLEAN NOT NULL DEFAULT FALSE,
                    document_ids_json JSON NULL,
                    ontology_version VARCHAR(128) NULL,
                    contract_hash VARCHAR(128) NULL,
                    confidence DOUBLE NOT NULL DEFAULT 0,
                    attributes_json JSON NULL,
                    attribute_conflicts_json JSON NULL,
                    description TEXT NULL,
                    keywords TEXT NULL,
                    weight DOUBLE NOT NULL DEFAULT 0,
                    source_chunk_ids_json JSON NULL,
                    file_paths_json JSON NULL,
                    projection_version BIGINT NOT NULL,
                    source_watermark BIGINT NOT NULL DEFAULT 0,
                    tombstone BOOLEAN NOT NULL DEFAULT FALSE,
                    projection_dirty BOOLEAN NOT NULL DEFAULT FALSE,
                    updated_at_ms BIGINT NOT NULL,
                    PRIMARY KEY (workspace_id, edge_id),
                    KEY idx_projection_tombstone (workspace_id, tombstone),
                    KEY idx_projection_watermark (workspace_id, source_watermark, projection_version)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """.formatted(config.qualifiedTableName("relation_edge_projection")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    revision BIGINT NOT NULL DEFAULT 0,
                    PRIMARY KEY (workspace_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """.formatted(config.qualifiedTableName("relation_projection_quarantine_revision"))
        );
    }

    /**
     * Source convergence: the replacement ledger written before chunks are deleted, plus the audit
     * of every assertion retracted because its source chunks were replaced. Tables are declared
     * inline with their indexes so replaying this migration on an upgraded schema is a no-op.
     */
    private List<String> versionSixStatements() {
        return List.of(
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(191) NOT NULL,
                    operation_id VARCHAR(191) NOT NULL,
                    document_id VARCHAR(191) NOT NULL,
                    replaced_chunk_ids_json JSON NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    reason VARCHAR(128) NULL,
                    actor VARCHAR(191) NULL,
                    task_id VARCHAR(191) NULL,
                    registered_at_ms BIGINT NOT NULL,
                    completed_at_ms BIGINT NULL,
                    failure_reason TEXT NULL,
                    PRIMARY KEY (workspace_id, operation_id),
                    KEY idx_source_replacement_document (workspace_id, document_id, status)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """.formatted(config.qualifiedTableName("relation_source_replacement")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(191) NOT NULL,
                    assertion_id VARCHAR(64) NOT NULL,
                    retracted_at_ms BIGINT NOT NULL,
                    reason VARCHAR(128) NOT NULL,
                    actor VARCHAR(191) NULL,
                    task_id VARCHAR(191) NULL,
                    operation_id VARCHAR(191) NULL,
                    recorded_at_ms BIGINT NOT NULL,
                    PRIMARY KEY (workspace_id, assertion_id),
                    KEY idx_retraction_operation (workspace_id, operation_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """.formatted(config.qualifiedTableName("relation_assertion_retraction"))
        );
    }

    private void ensureSchemaVersionTable(Statement statement) throws SQLException {
        statement.execute(
            """
                CREATE TABLE IF NOT EXISTS %s (
                    schema_key VARCHAR(64) PRIMARY KEY,
                    version INT NOT NULL,
                    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
                )
                """.formatted(config.qualifiedTableName("schema_version"))
        );
    }

    private Optional<Integer> loadCurrentVersion(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            """
                SELECT version
                FROM %s
                WHERE schema_key = ?
                """.formatted(config.qualifiedTableName("schema_version"))
        )) {
            statement.setString(1, STORAGE_SCHEMA_KEY);
            try (var resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return Optional.empty();
                }
                return Optional.of(resultSet.getInt("version"));
            }
        }
    }

    private void storeSchemaVersion(Connection connection, int version) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            """
                INSERT INTO %s (schema_key, version)
                VALUES (?, ?)
                ON DUPLICATE KEY UPDATE version = VALUES(version)
                """.formatted(config.qualifiedTableName("schema_version"))
        )) {
            statement.setString(1, STORAGE_SCHEMA_KEY);
            statement.setInt(2, version);
            statement.executeUpdate();
        }
    }

    private void rejectLegacySchemaIfPresent(Connection connection) throws SQLException {
        if (!storageTableExists(connection, "documents")) {
            return;
        }
        if (!columnExists(connection, "documents", "workspace_id")) {
            throw new IllegalStateException(
                "Detected legacy MySQL schema without workspace column isolation; automatic migration is not supported"
            );
        }
    }

    private void validateWorkspaceColumns(Connection connection) throws SQLException {
        if (bootstrapStatements != null) {
            return;
        }
        for (var tableName : List.of(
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
            "relation_projection_quarantine_revision"
        )) {
            if (!columnExists(connection, tableName, "workspace_id")) {
                throw new IllegalStateException("MySQL shared workspace table is missing workspace_id: " + tableName);
            }
        }
    }

    private void ensureDocumentStatusMetadataColumn(Connection connection, Statement statement) throws SQLException {
        if (!storageTableExists(connection, "document_status")
            || columnExists(connection, "document_status", "metadata")) {
            return;
        }
        statement.execute(
            """
                ALTER TABLE %s
                ADD COLUMN metadata LONGTEXT NULL
                """.formatted(config.qualifiedTableName("document_status"))
        );
    }

    /**
     * Adds the durable projection obligation marker to outboxes created before it existed. A
     * single-writer store sets it before its remote write, so a crash before acknowledgement must
     * leave the edge quarantined after a restart. MySQL has no {@code ADD COLUMN IF NOT EXISTS},
     * hence the explicit column probe; the index is probed separately because MySQL DDL is not
     * transactional and a crash between the two statements would otherwise leave the column
     * forever without its index.
     */
    private void ensureOutboxUncertainColumn(Connection connection, Statement statement) throws SQLException {
        if (!storageTableExists(connection, "relation_projection_outbox")) {
            return;
        }
        if (!columnExists(connection, "relation_projection_outbox", "projection_uncertain")) {
            statement.execute(
                """
                    ALTER TABLE %s
                    ADD COLUMN projection_uncertain BOOLEAN NOT NULL DEFAULT FALSE
                    """.formatted(config.qualifiedTableName("relation_projection_outbox"))
            );
        }
        if (!indexExists(connection, "relation_projection_outbox", "idx_outbox_uncertain")) {
            statement.execute(
                """
                    CREATE INDEX idx_outbox_uncertain ON %s (workspace_id, projection_uncertain)
                    """.formatted(config.qualifiedTableName("relation_projection_outbox"))
            );
        }
    }

    private boolean indexExists(Connection connection, String baseTableName, String indexName)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            """
                SELECT 1
                FROM information_schema.statistics
                WHERE table_schema = ?
                  AND table_name = ?
                  AND index_name = ?
                """
        )) {
            statement.setString(1, currentCatalog(connection));
            statement.setString(2, config.tableName(baseTableName));
            statement.setString(3, indexName);
            try (var resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private boolean storageTableExists(Connection connection, String baseTableName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            """
                SELECT 1
                FROM information_schema.tables
                WHERE table_schema = ?
                  AND table_name = ?
                """
        )) {
            statement.setString(1, currentCatalog(connection));
            statement.setString(2, config.tableName(baseTableName));
            try (var resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private boolean columnExists(Connection connection, String baseTableName, String columnName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            """
                SELECT 1
                FROM information_schema.columns
                WHERE table_schema = ?
                  AND table_name = ?
                  AND column_name = ?
                """
        )) {
            statement.setString(1, currentCatalog(connection));
            statement.setString(2, config.tableName(baseTableName));
            statement.setString(3, columnName);
            try (var resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private static String currentCatalog(Connection connection) throws SQLException {
        var catalog = connection.getCatalog();
        if (catalog == null || catalog.isBlank()) {
            throw new IllegalStateException("MySQL connection is missing catalog");
        }
        return catalog;
    }

    private static void rollback(Connection connection, Exception original) {
        try {
            connection.rollback();
        } catch (SQLException rollbackFailure) {
            original.addSuppressed(rollbackFailure);
        }
    }

    private static void restoreAutoCommit(Connection connection, boolean originalAutoCommit) throws SQLException {
        if (connection.getAutoCommit() != originalAutoCommit) {
            connection.setAutoCommit(originalAutoCommit);
        }
    }

    private record Migration(int version, List<String> statements) {
    }
}
