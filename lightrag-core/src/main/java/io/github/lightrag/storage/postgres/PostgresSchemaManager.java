package io.github.lightrag.storage.postgres;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

public final class PostgresSchemaManager {
    /**
     * Highest schema version this SDK understands. Declared once so callers and tests never
     * hardcode a version that a new migration would silently invalidate.
     */
    public static final int LATEST_SCHEMA_VERSION = 10;

    private static final String STORAGE_SCHEMA_KEY = "storage";

    private final DataSource dataSource;
    private final PostgresStorageConfig config;
    private final List<String> bootstrapStatements;
    private String vectorExtensionSchema;

    public PostgresSchemaManager(DataSource dataSource, PostgresStorageConfig config) {
        this(dataSource, config, null);
    }

    PostgresSchemaManager(DataSource dataSource, PostgresStorageConfig config, List<String> bootstrapStatements) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.config = Objects.requireNonNull(config, "config");
        this.bootstrapStatements = bootstrapStatements;
    }

    public void bootstrap() {
        try (var connection = dataSource.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                try {
                    statement.execute("CREATE SCHEMA IF NOT EXISTS " + config.schemaName());
                    ensureSchemaVersionTable(statement);
                    vectorExtensionSchema = config.vectorDialect().requiresVectorExtension()
                        ? resolveVectorExtensionSchema(connection, statement)
                        : null;

                    Optional<Integer> currentVersion = loadCurrentVersion(connection);
                    // Must run before the migration replay: the replayed temporal statements create
                    // the obligation index, and on an upgraded schema the table exists without the
                    // column yet, so the index would fail and roll the whole bootstrap back.
                    ensureOutboxUncertainColumn(statement);
                    if (currentVersion.isEmpty()) {
                        rejectLegacySchemaIfPresent(connection);
                        applyMissingMigrations(statement, 0);
                    } else if (currentVersion.get() > latestSchemaVersion()) {
                        throw new IllegalStateException(
                            "Unsupported PostgreSQL schema version: found "
                                + currentVersion.get()
                                + " but this SDK supports up to "
                                + latestSchemaVersion()
                        );
                    } else if (currentVersion.get() < latestSchemaVersion() && currentVersion.get() < 5) {
                        throw new IllegalStateException(
                            "Detected legacy PostgreSQL schema version "
                                + currentVersion.get()
                                + "; automatic migration to workspace column isolation is not supported"
                        );
                    } else if (currentVersion.get() < latestSchemaVersion()) {
                        applyMissingMigrations(statement, currentVersion.get());
                    } else {
                        replayAppliedMigrations(statement, currentVersion.get());
                    }
                    ensureDocumentStatusMetadataColumn(connection, statement);
                    ensureEntityFilePathColumn(connection, statement);
                    ensureAttributesColumn(statement);
                    validateWorkspaceColumns(connection);
                    validateVectorDimensions(connection);
                    connection.commit();
                } catch (RuntimeException exception) {
                    rollback(connection, exception);
                    throw exception;
                } catch (SQLException exception) {
                    rollback(connection, exception);
                    throw new IllegalStateException("Failed to bootstrap PostgreSQL schema", exception);
                }
            } finally {
                restoreAutoCommit(connection, originalAutoCommit);
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("Failed to bootstrap PostgreSQL schema", exception);
        }
    }

    private void applyMissingMigrations(Statement statement, int currentVersion) throws SQLException {
        for (Migration migration : migrations()) {
            if (migration.version() <= currentVersion) {
                continue;
            }
            for (String sql : migration.statements()) {
                statement.execute(sql);
            }
            storeSchemaVersion(statement.getConnection(), migration.version());
        }
    }

    private void replayAppliedMigrations(Statement statement, int currentVersion) throws SQLException {
        for (Migration migration : migrations()) {
            if (migration.version() > currentVersion) {
                continue;
            }
            for (String sql : migration.statements()) {
                statement.execute(sql);
            }
        }
    }

    private List<Migration> migrations() {
        return List.of(
            new Migration(3, versionThreeStatements()),
            new Migration(4, versionFourStatements()),
            new Migration(5, versionFiveStatements()),
            new Migration(6, versionSixStatements()),
            new Migration(7, versionSevenStatements()),
            new Migration(8, versionEightStatements()),
            new Migration(9, versionNineStatements()),
            new Migration(LATEST_SCHEMA_VERSION, replacementStatements(config))
        );
    }

    private int latestSchemaVersion() {
        return LATEST_SCHEMA_VERSION;
    }

    private List<String> versionThreeStatements() {
        if (bootstrapStatements != null) {
            return bootstrapStatements;
        }
        var statements = new java.util.ArrayList<String>();
        if (config.vectorDialect().requiresVectorExtension()) {
            statements.add("CREATE EXTENSION IF NOT EXISTS vector");
        }
        statements.addAll(List.of(
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id TEXT NOT NULL,
                    id TEXT NOT NULL,
                    title TEXT NOT NULL,
                    content TEXT NOT NULL,
                    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
                    PRIMARY KEY (workspace_id, id)
                )
                """.formatted(config.qualifiedTableName("documents")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id TEXT NOT NULL,
                    id TEXT NOT NULL,
                    document_id TEXT NOT NULL,
                    text TEXT NOT NULL,
                    token_count INTEGER NOT NULL,
                    chunk_order INTEGER NOT NULL,
                    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
                    PRIMARY KEY (workspace_id, id)
                )
                """.formatted(config.qualifiedTableName("chunks")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id TEXT NOT NULL,
                    id TEXT NOT NULL,
                    name TEXT NOT NULL,
                    type TEXT NOT NULL,
                    description TEXT NOT NULL,
                    file_path VARCHAR(32768) NOT NULL DEFAULT '',
                    attributes TEXT NOT NULL DEFAULT '{}',
                    PRIMARY KEY (workspace_id, id)
                )
                """.formatted(config.qualifiedTableName("entities")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id TEXT NOT NULL,
                    entity_id TEXT NOT NULL,
                    alias TEXT NOT NULL,
                    PRIMARY KEY (workspace_id, entity_id, alias)
                )
                """.formatted(config.qualifiedTableName("entity_aliases")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id TEXT NOT NULL,
                    entity_id TEXT NOT NULL,
                    chunk_id TEXT NOT NULL,
                    PRIMARY KEY (workspace_id, entity_id, chunk_id)
                )
                """.formatted(config.qualifiedTableName("entity_chunks")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id TEXT NOT NULL,
                    id VARCHAR(64) NOT NULL,
                    src_id VARCHAR(256) NOT NULL,
                    tgt_id VARCHAR(256) NOT NULL,
                    keywords TEXT NOT NULL,
                    description TEXT NOT NULL,
                    weight DOUBLE PRECISION NOT NULL,
                    source_id TEXT NOT NULL DEFAULT '',
                    file_path VARCHAR(32768) NOT NULL DEFAULT '',
                    attributes TEXT NOT NULL DEFAULT '{}',
                    PRIMARY KEY (workspace_id, id)
                )
                """.formatted(config.qualifiedTableName("relations")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id TEXT NOT NULL,
                    relation_id TEXT NOT NULL,
                    chunk_id TEXT NOT NULL,
                    PRIMARY KEY (workspace_id, relation_id, chunk_id)
                )
                """.formatted(config.qualifiedTableName("relation_chunks")),
            dropConstraintSql("chunks", config.constraintName("chunks", "document_id_fkey")),
            dropConstraintSql("entity_aliases", config.constraintName("entity_aliases", "entity_id_fkey")),
            dropConstraintSql("entity_chunks", config.constraintName("entity_chunks", "entity_id_fkey")),
            dropConstraintSql("entity_chunks", config.constraintName("entity_chunks", "chunk_id_fkey")),
            dropConstraintSql("relations", config.constraintName("relations", "source_entity_id_fkey")),
            dropConstraintSql("relations", config.constraintName("relations", "target_entity_id_fkey")),
            dropConstraintSql("relation_chunks", config.constraintName("relation_chunks", "relation_id_fkey")),
            dropConstraintSql("relation_chunks", config.constraintName("relation_chunks", "chunk_id_fkey")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id TEXT NOT NULL,
                    namespace TEXT NOT NULL,
                    vector_id TEXT NOT NULL,
                    embedding %s NOT NULL,
                    PRIMARY KEY (workspace_id, namespace, vector_id)
                )
                """.formatted(
                    config.qualifiedTableName("vectors"),
                    config.vectorDialect().columnType(config.vectorDimensions())
                ),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id TEXT NOT NULL,
                    document_id TEXT NOT NULL,
                    status TEXT NOT NULL,
                    summary TEXT NOT NULL DEFAULT '',
                    error_message TEXT,
                    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
                    PRIMARY KEY (workspace_id, document_id)
                )
                """.formatted(config.qualifiedTableName("document_status"))
        ));
        return List.copyOf(statements);
    }

    private List<String> versionFourStatements() {
        return List.of(
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id TEXT NOT NULL,
                    task_id TEXT NOT NULL,
                    task_type TEXT NOT NULL,
                    status TEXT NOT NULL,
                    requested_at TIMESTAMPTZ NOT NULL,
                    started_at TIMESTAMPTZ NULL,
                    finished_at TIMESTAMPTZ NULL,
                    summary TEXT NOT NULL DEFAULT '',
                    error_message TEXT NULL,
                    cancel_requested BOOLEAN NOT NULL DEFAULT FALSE,
                    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
                    PRIMARY KEY (workspace_id, task_id)
                )
                """.formatted(config.qualifiedTableName("task")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id TEXT NOT NULL,
                    task_id TEXT NOT NULL,
                    stage TEXT NOT NULL,
                    status TEXT NOT NULL,
                    sequence INTEGER NOT NULL,
                    started_at TIMESTAMPTZ NULL,
                    finished_at TIMESTAMPTZ NULL,
                    message TEXT NOT NULL DEFAULT '',
                    error_message TEXT NULL,
                    PRIMARY KEY (workspace_id, task_id, stage)
                )
                """.formatted(config.qualifiedTableName("task_stage")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id TEXT NOT NULL,
                    task_id TEXT NOT NULL,
                    document_id TEXT NOT NULL,
                    status TEXT NOT NULL,
                    chunk_count INTEGER NOT NULL,
                    entity_count INTEGER NOT NULL,
                    relation_count INTEGER NOT NULL,
                    chunk_vector_count INTEGER NOT NULL,
                    entity_vector_count INTEGER NOT NULL,
                    relation_vector_count INTEGER NOT NULL,
                    error_message TEXT NULL,
                    PRIMARY KEY (workspace_id, task_id, document_id)
                )
                """.formatted(config.qualifiedTableName("task_document")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id TEXT NOT NULL,
                    document_id TEXT NOT NULL,
                    version INTEGER NOT NULL,
                    status TEXT NOT NULL,
                    source TEXT NOT NULL,
                    chunk_count INTEGER NOT NULL,
                    created_at TIMESTAMPTZ NOT NULL,
                    updated_at TIMESTAMPTZ NOT NULL,
                    error_message TEXT NULL,
                    PRIMARY KEY (workspace_id, document_id)
                )
                """.formatted(config.qualifiedTableName("document_graph_snapshots")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id TEXT NOT NULL,
                    document_id TEXT NOT NULL,
                    chunk_id TEXT NOT NULL,
                    chunk_order INTEGER NOT NULL,
                    content_hash TEXT NOT NULL,
                    extract_status TEXT NOT NULL,
                    entities JSONB NOT NULL DEFAULT '[]'::jsonb,
                    relations JSONB NOT NULL DEFAULT '[]'::jsonb,
                    updated_at TIMESTAMPTZ NOT NULL,
                    error_message TEXT NULL,
                    PRIMARY KEY (workspace_id, document_id, chunk_id)
                )
                """.formatted(config.qualifiedTableName("chunk_graph_snapshots")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id TEXT NOT NULL,
                    document_id TEXT NOT NULL,
                    snapshot_version INTEGER NOT NULL,
                    status TEXT NOT NULL,
                    last_mode TEXT NOT NULL,
                    expected_entity_count INTEGER NOT NULL,
                    expected_relation_count INTEGER NOT NULL,
                    materialized_entity_count INTEGER NOT NULL,
                    materialized_relation_count INTEGER NOT NULL,
                    last_failure_stage TEXT NULL,
                    created_at TIMESTAMPTZ NOT NULL,
                    updated_at TIMESTAMPTZ NOT NULL,
                    error_message TEXT NULL,
                    PRIMARY KEY (workspace_id, document_id)
                )
                """.formatted(config.qualifiedTableName("document_graph_journals")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id TEXT NOT NULL,
                    document_id TEXT NOT NULL,
                    chunk_id TEXT NOT NULL,
                    snapshot_version INTEGER NOT NULL,
                    merge_status TEXT NOT NULL,
                    graph_status TEXT NOT NULL,
                    expected_entity_keys JSONB NOT NULL DEFAULT '[]'::jsonb,
                    expected_relation_keys JSONB NOT NULL DEFAULT '[]'::jsonb,
                    materialized_entity_keys JSONB NOT NULL DEFAULT '[]'::jsonb,
                    materialized_relation_keys JSONB NOT NULL DEFAULT '[]'::jsonb,
                    last_failure_stage TEXT NULL,
                    updated_at TIMESTAMPTZ NOT NULL,
                    error_message TEXT NULL,
                    PRIMARY KEY (workspace_id, document_id, chunk_id)
                )
                """.formatted(config.qualifiedTableName("chunk_graph_journals"))
        );
    }

    private List<String> versionFiveStatements() {
        return List.of(
            "DROP TABLE IF EXISTS %s".formatted(config.qualifiedTableName("relation_chunks"))
        );
    }

    private List<String> versionSixStatements() {
        return List.of(
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id TEXT NOT NULL,
                    cache_id TEXT NOT NULL,
                    value TEXT NOT NULL,
                    PRIMARY KEY (workspace_id, cache_id)
                )
                """.formatted(config.qualifiedTableName("llm_cache"))
        );
    }

    private List<String> versionSevenStatements() {
        return List.of(
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id TEXT NOT NULL,
                    model_identity TEXT NOT NULL,
                    dimensions INTEGER NOT NULL,
                    recorded_at TEXT NOT NULL,
                    PRIMARY KEY (workspace_id)
                )
                """.formatted(config.qualifiedTableName("embedding_space"))
        );
    }

    private List<String> versionEightStatements() {
        return List.of(
            """
                CREATE INDEX IF NOT EXISTS %s
                ON %s USING hnsw (embedding %s)
                """.formatted(
                quoteIdentifier(config.indexName("vectors", "embedding_hnsw")),
                config.qualifiedTableName("vectors"),
                vectorInnerProductOperatorClass()
            )
        );
    }

    private List<String> versionNineStatements() {
        return temporalStatements(config);
    }

    /**
     * Bitemporal persistence tables shared by every PostgreSQL bootstrap path (versioned migrations
     * and the family provider's embedded bootstrap). All statements are replay-safe.
     */
    static List<String> temporalStatements(PostgresStorageConfig config) {
        return List.of(
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id TEXT NOT NULL,
                    assertion_id VARCHAR(64) NOT NULL,
                    fact_id VARCHAR(64) NOT NULL,
                    version_no INTEGER NOT NULL,
                    idempotency_key VARCHAR(128) NOT NULL,
                    ontology_version VARCHAR(128),
                    contract_hash VARCHAR(128),
                    relation_type VARCHAR(256) NOT NULL,
                    directionality VARCHAR(32) NOT NULL,
                    subject_entity_id VARCHAR(128),
                    object_entity_id VARCHAR(128),
                    valid_from_ms BIGINT,
                    valid_to_ms BIGINT,
                    text_valid_from_ms BIGINT,
                    text_valid_to_ms BIGINT,
                    valid_from_text VARCHAR(256),
                    valid_to_text VARCHAR(256),
                    time_kind VARCHAR(32) NOT NULL,
                    time_precision VARCHAR(32) NOT NULL,
                    time_zone VARCHAR(64),
                    time_unknown BOOLEAN NOT NULL DEFAULT FALSE,
                    validity_source VARCHAR(32) NOT NULL DEFAULT 'ASSERTION_ONLY',
                    source_document_validity_snapshot_json JSONB,
                    document_lifecycle_event_id VARCHAR(64),
                    source_provision_id VARCHAR(128),
                    provision_unresolved BOOLEAN NOT NULL DEFAULT FALSE,
                    recorded_at_ms BIGINT NOT NULL,
                    superseded_at_ms BIGINT,
                    retracted_at_ms BIGINT,
                    status VARCHAR(32) NOT NULL,
                    end_reason VARCHAR(32),
                    confidence DOUBLE PRECISION NOT NULL,
                    description TEXT,
                    keywords TEXT,
                    attributes_json JSONB,
                    source_document_id VARCHAR(128),
                    source_revision_id VARCHAR(128),
                    source_chunk_id VARCHAR(128),
                    projection_state VARCHAR(32) NOT NULL,
                    projected_edge_id VARCHAR(64),
                    projected_at_ms BIGINT,
                    PRIMARY KEY (workspace_id, assertion_id),
                    UNIQUE (workspace_id, fact_id, version_no),
                    UNIQUE (workspace_id, idempotency_key),
                    CONSTRAINT ck_assertion_interval CHECK (
                        valid_from_ms IS NULL OR valid_to_ms IS NULL OR valid_from_ms < valid_to_ms
                    ),
                    CONSTRAINT ck_assertion_end_reason CHECK (
                        end_reason IS NULL
                        OR end_reason IN ('NATURAL', 'CORRECTION', 'RETRACTION', 'LEGACY_SOURCE_MISSING')
                    ),
                    CONSTRAINT ck_assertion_timeless CHECK (
                        time_kind <> 'TIMELESS'
                        OR (valid_from_ms IS NULL AND valid_to_ms IS NULL AND time_unknown = FALSE
                            AND validity_source = 'ASSERTION_ONLY')
                    )
                )
                """.formatted(config.qualifiedTableName("relation_assertion")),
            indexSql(config, "relation_assertion", "subject",
                "workspace_id, relation_type, subject_entity_id, valid_from_ms"),
            indexSql(config, "relation_assertion", "object",
                "workspace_id, relation_type, object_entity_id, valid_from_ms"),
            indexSql(config, "relation_assertion", "time",
                "workspace_id, status, valid_from_ms, valid_to_ms"),
            indexSql(config, "relation_assertion", "version", "workspace_id, ontology_version"),
            indexSql(config, "relation_assertion", "document",
                "workspace_id, source_document_id, validity_source"),
            indexSql(config, "relation_assertion", "fact", "workspace_id, fact_id, recorded_at_ms"),
            indexSql(config, "relation_assertion", "txn",
                "workspace_id, recorded_at_ms, superseded_at_ms, retracted_at_ms"),
            indexSql(config, "relation_assertion", "provision", "workspace_id, source_provision_id"),
            indexSql(config, "relation_assertion", "edge", "workspace_id, projected_edge_id"),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    previous_assertion_id VARCHAR(64) NOT NULL,
                    next_assertion_id VARCHAR(64) NOT NULL,
                    linked_at_ms BIGINT NOT NULL,
                    link_reason VARCHAR(32) NOT NULL,
                    supersede_op_id VARCHAR(64) NOT NULL,
                    PRIMARY KEY (workspace_id, previous_assertion_id, next_assertion_id)
                )
                """.formatted(config.qualifiedTableName("assertion_supersede_link")),
            indexSql(config, "assertion_supersede_link", "op", "workspace_id, supersede_op_id"),
            indexSql(config, "assertion_supersede_link", "next", "workspace_id, next_assertion_id"),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    relation_type VARCHAR(256) NOT NULL,
                    key_hash VARCHAR(128) NOT NULL,
                    updated_at_ms BIGINT NOT NULL,
                    PRIMARY KEY (workspace_id, relation_type, key_hash)
                )
                """.formatted(config.qualifiedTableName("assertion_cardinality_guard")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    assertion_id VARCHAR(64) NOT NULL,
                    role VARCHAR(64) NOT NULL,
                    entity_id VARCHAR(128) NOT NULL,
                    ordinal INTEGER NOT NULL,
                    entity_type VARCHAR(128),
                    PRIMARY KEY (workspace_id, assertion_id, role, ordinal)
                )
                """.formatted(config.qualifiedTableName("relation_assertion_participant")),
            indexSql(config, "relation_assertion_participant", "entity", "workspace_id, entity_id, role"),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    assertion_id VARCHAR(64) NOT NULL,
                    chunk_id VARCHAR(128) NOT NULL,
                    document_id VARCHAR(128),
                    quote TEXT,
                    start_offset INTEGER,
                    end_offset INTEGER,
                    confidence DOUBLE PRECISION,
                    source_file VARCHAR(512),
                    PRIMARY KEY (workspace_id, assertion_id, chunk_id, start_offset)
                )
                """.formatted(config.qualifiedTableName("relation_assertion_evidence")),
            indexSql(config, "relation_assertion_evidence", "document", "workspace_id, document_id"),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    from_entity_id VARCHAR(128) NOT NULL,
                    to_entity_id VARCHAR(128) NOT NULL,
                    effective_from_ms BIGINT NOT NULL,
                    recorded_at_ms BIGINT NOT NULL,
                    revoked_at_ms BIGINT,
                    revoke_audit_id VARCHAR(64),
                    audit_id VARCHAR(64),
                    PRIMARY KEY (workspace_id, from_entity_id, effective_from_ms)
                )
                """.formatted(config.qualifiedTableName("entity_alias_map")),
            indexSql(config, "entity_alias_map", "resolve", "workspace_id, recorded_at_ms, revoked_at_ms"),
            indexSql(config, "entity_alias_map", "target", "workspace_id, to_entity_id"),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    version BIGINT NOT NULL,
                    updated_at_ms BIGINT NOT NULL,
                    PRIMARY KEY (workspace_id)
                )
                """.formatted(config.qualifiedTableName("alias_version")),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    document_id VARCHAR(128) NOT NULL,
                    document_family_id VARCHAR(128),
                    topic_key VARCHAR(256),
                    document_type VARCHAR(32) NOT NULL,
                    title VARCHAR(512),
                    issuer VARCHAR(256),
                    jurisdiction VARCHAR(256),
                    document_number VARCHAR(128),
                    version_label VARCHAR(64),
                    published_at_ms BIGINT,
                    in_force_windows_json JSONB NOT NULL,
                    first_in_force_ms BIGINT,
                    last_in_force_ms BIGINT,
                    current_window_from_ms BIGINT,
                    current_window_to_ms BIGINT,
                    time_precision VARCHAR(32),
                    time_zone VARCHAR(64),
                    validity_unknown BOOLEAN NOT NULL DEFAULT FALSE,
                    status VARCHAR(32) NOT NULL,
                    event_high_watermark BIGINT NOT NULL DEFAULT 0,
                    supersedes_document_id VARCHAR(128),
                    superseded_by_document_id VARCHAR(128),
                    amends_document_ids_json JSONB,
                    source_chunk_id VARCHAR(128),
                    updated_at_ms BIGINT NOT NULL,
                    PRIMARY KEY (workspace_id, document_id)
                )
                """.formatted(config.qualifiedTableName("document_validity")),
            indexSql(config, "document_validity", "type", "workspace_id, document_type, status"),
            indexSql(config, "document_validity", "number", "workspace_id, document_number"),
            indexSql(config, "document_validity", "scope",
                "workspace_id, document_family_id, topic_key, document_type"),
            indexSql(config, "document_validity", "range",
                "workspace_id, document_type, first_in_force_ms, last_in_force_ms"),
            indexSql(config, "document_validity", "latest",
                "workspace_id, topic_key, document_type, current_window_from_ms"),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    event_id VARCHAR(64) NOT NULL,
                    document_id VARCHAR(128) NOT NULL,
                    "sequence" BIGINT NOT NULL,
                    event_key VARCHAR(128) NOT NULL,
                    event_type VARCHAR(32) NOT NULL,
                    effective_at_ms BIGINT,
                    effective_to_ms BIGINT,
                    recorded_at_ms BIGINT NOT NULL,
                    time_precision VARCHAR(32),
                    source_document_id VARCHAR(128),
                    target_provision_id VARCHAR(128),
                    override_document_window BOOLEAN NOT NULL DEFAULT FALSE,
                    corrects_event_id VARCHAR(64),
                    corrections_json JSONB,
                    reason TEXT,
                    "operator" VARCHAR(128),
                    validity_unknown BOOLEAN NOT NULL DEFAULT FALSE,
                    PRIMARY KEY (workspace_id, event_id),
                    UNIQUE (workspace_id, document_id, "sequence"),
                    UNIQUE (workspace_id, document_id, event_key),
                    CONSTRAINT ck_document_event_dates CHECK (
                        effective_at_ms IS NOT NULL OR event_type = 'PUBLISH'
                    ),
                    CONSTRAINT ck_document_event_range CHECK (
                        effective_to_ms IS NULL OR effective_at_ms IS NULL OR effective_to_ms > effective_at_ms
                    ),
                    CONSTRAINT ck_document_event_override CHECK (
                        override_document_window = FALSE
                        OR (target_provision_id IS NOT NULL AND event_type <> 'PUBLISH')
                    )
                )
                """.formatted(config.qualifiedTableName("document_lifecycle_event")),
            indexSql(config, "document_lifecycle_event", "time",
                "workspace_id, document_id, effective_at_ms, \"sequence\""),
            indexSql(config, "document_lifecycle_event", "recorded",
                "workspace_id, document_id, recorded_at_ms"),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    document_id VARCHAR(128) NOT NULL,
                    provision_id VARCHAR(128) NOT NULL,
                    provision_label VARCHAR(512),
                    chunk_id VARCHAR(128),
                    in_force_windows_json JSONB NOT NULL,
                    first_in_force_ms BIGINT,
                    last_in_force_ms BIGINT,
                    time_precision VARCHAR(32),
                    time_zone VARCHAR(64),
                    validity_unknown BOOLEAN NOT NULL DEFAULT FALSE,
                    override_document_window BOOLEAN NOT NULL DEFAULT FALSE,
                    source_event_id VARCHAR(64),
                    PRIMARY KEY (workspace_id, document_id, provision_id)
                )
                """.formatted(config.qualifiedTableName("document_provision_validity")),
            indexSql(config, "document_provision_validity", "range",
                "workspace_id, document_id, first_in_force_ms, last_in_force_ms"),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    event_id VARCHAR(64) NOT NULL,
                    edge_id VARCHAR(64) NOT NULL,
                    assertion_id VARCHAR(64),
                    fact_id VARCHAR(64),
                    event_type VARCHAR(32) NOT NULL,
                    event_key VARCHAR(128) NOT NULL,
                    payload_version BIGINT NOT NULL,
                    source_watermark BIGINT NOT NULL,
                    projection_version BIGINT,
                    attempts INTEGER NOT NULL DEFAULT 0,
                    next_attempt_at BIGINT,
                    last_error TEXT,
                    lease_owner VARCHAR(128),
                    lease_until BIGINT,
                    lease_generation BIGINT NOT NULL DEFAULT 0,
                    tombstone BOOLEAN NOT NULL DEFAULT FALSE,
                    dead_letter BOOLEAN NOT NULL DEFAULT FALSE,
                    processed_at BIGINT,
                    projection_uncertain BOOLEAN NOT NULL DEFAULT FALSE,
                    created_at BIGINT NOT NULL,
                    PRIMARY KEY (workspace_id, event_id),
                    UNIQUE (workspace_id, event_key)
                )
                """.formatted(config.qualifiedTableName("relation_projection_outbox")),
            indexSql(config, "relation_projection_outbox", "pending",
                "workspace_id, processed_at, lease_until, next_attempt_at"),
            indexSql(config, "relation_projection_outbox", "uncertain",
                "workspace_id, projection_uncertain"),
            indexSql(config, "relation_projection_outbox", "edge", "workspace_id, edge_id"),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    edge_id VARCHAR(64) NOT NULL,
                    relation_type VARCHAR(256) NOT NULL,
                    directionality VARCHAR(32) NOT NULL,
                    src_id VARCHAR(128) NOT NULL,
                    tgt_id VARCHAR(128) NOT NULL,
                    validity_windows_json JSONB,
                    valid_from_ms BIGINT,
                    valid_to_ms BIGINT,
                    primary_time_kind VARCHAR(32) NOT NULL,
                    time_kinds_json JSONB,
                    time_precision VARCHAR(32) NOT NULL,
                    time_unknown BOOLEAN NOT NULL DEFAULT FALSE,
                    status VARCHAR(32) NOT NULL,
                    assertion_ids_json JSONB,
                    fact_ids_json JSONB,
                    document_scoped BOOLEAN NOT NULL DEFAULT FALSE,
                    document_ids_json JSONB,
                    ontology_version VARCHAR(128),
                    contract_hash VARCHAR(128),
                    confidence DOUBLE PRECISION NOT NULL DEFAULT 0,
                    attributes_json JSONB,
                    attribute_conflicts_json JSONB,
                    description TEXT,
                    keywords TEXT,
                    weight DOUBLE PRECISION NOT NULL DEFAULT 0,
                    source_chunk_ids_json JSONB,
                    file_paths_json JSONB,
                    projection_version BIGINT NOT NULL,
                    source_watermark BIGINT NOT NULL DEFAULT 0,
                    tombstone BOOLEAN NOT NULL DEFAULT FALSE,
                    projection_dirty BOOLEAN NOT NULL DEFAULT FALSE,
                    updated_at_ms BIGINT NOT NULL,
                    PRIMARY KEY (workspace_id, edge_id)
                )
                """.formatted(config.qualifiedTableName("relation_edge_projection")),
            indexSql(config, "relation_edge_projection", "tombstone", "workspace_id, tombstone"),
            indexSql(config, "relation_edge_projection", "watermark",
                "workspace_id, source_watermark, projection_version"),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    revision BIGINT NOT NULL DEFAULT 0,
                    PRIMARY KEY (workspace_id)
                )
                """.formatted(config.qualifiedTableName("relation_projection_quarantine_revision"))
        );
    }

    /**
     * Source replacement ledger and retraction audit shared by every PostgreSQL bootstrap path
     * (versioned migrations and the family provider's embedded bootstrap). All statements are
     * replay-safe.
     */
    static List<String> replacementStatements(PostgresStorageConfig config) {
        return List.of(
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id TEXT NOT NULL,
                    operation_id VARCHAR(191) NOT NULL,
                    document_id VARCHAR(128) NOT NULL,
                    replaced_chunk_ids_json JSONB NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    reason VARCHAR(128),
                    actor VARCHAR(191),
                    task_id VARCHAR(191),
                    registered_at_ms BIGINT NOT NULL,
                    completed_at_ms BIGINT,
                    failure_reason TEXT,
                    PRIMARY KEY (workspace_id, operation_id),
                    CONSTRAINT ck_source_replacement_status CHECK (
                        status IN ('REGISTERED', 'APPLIED', 'FAILED')
                    )
                )
                """.formatted(config.qualifiedTableName("relation_source_replacement")),
            indexSql(config, "relation_source_replacement", "document",
                "workspace_id, document_id, status"),
            """
                CREATE TABLE IF NOT EXISTS %s (
                    workspace_id VARCHAR(128) NOT NULL,
                    assertion_id VARCHAR(64) NOT NULL,
                    retracted_at_ms BIGINT NOT NULL,
                    reason VARCHAR(128) NOT NULL,
                    actor VARCHAR(191),
                    task_id VARCHAR(191),
                    operation_id VARCHAR(191),
                    recorded_at_ms BIGINT NOT NULL,
                    PRIMARY KEY (workspace_id, assertion_id)
                )
                """.formatted(config.qualifiedTableName("relation_assertion_retraction")),
            indexSql(config, "relation_assertion_retraction", "operation",
                "workspace_id, operation_id")
        );
    }

    private static String indexSql(
        PostgresStorageConfig config,
        String baseTableName,
        String suffix,
        String columns
    ) {
        return "CREATE INDEX IF NOT EXISTS %s ON %s (%s)".formatted(
            quoteIdentifier(config.indexName(baseTableName, suffix)),
            config.qualifiedTableName(baseTableName),
            columns
        );
    }

    /**
     * Qualifies the operator class with the schema that owns the vector extension: index definitions are
     * parsed - and operator classes resolved - before the {@code IF NOT EXISTS} existence check, so an
     * unqualified name fails on connections whose {@code search_path} excludes the extension schema.
     */
    private String vectorInnerProductOperatorClass() {
        var operatorClass = config.vectorDialect().innerProductOperatorClass();
        if (!config.vectorDialect().requiresVectorExtension()
            || vectorExtensionSchema == null
            || vectorExtensionSchema.isBlank()) {
            return operatorClass;
        }
        return quoteIdentifier(vectorExtensionSchema) + "." + operatorClass;
    }

    private String resolveVectorExtensionSchema(Connection connection, Statement statement) throws SQLException {
        try (var resultSet = statement.executeQuery(
            """
                SELECT namespace.nspname
                FROM pg_extension extension
                JOIN pg_namespace namespace ON namespace.oid = extension.extnamespace
                WHERE extension.extname = 'vector'
                """
        )) {
            if (resultSet.next()) {
                return resultSet.getString(1);
            }
        }
        try (var resultSet = statement.executeQuery("SELECT current_schema()")) {
            return resultSet.next() ? resultSet.getString(1) : null;
        }
    }

    private void ensureSchemaVersionTable(Statement statement) throws SQLException {
        statement.execute(
            """
                CREATE TABLE IF NOT EXISTS %s (
                    schema_key TEXT PRIMARY KEY,
                    version INTEGER NOT NULL,
                    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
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
                INSERT INTO %s (schema_key, version, updated_at)
                VALUES (?, ?, NOW())
                ON CONFLICT (schema_key)
                DO UPDATE SET version = EXCLUDED.version, updated_at = EXCLUDED.updated_at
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
                "Detected legacy PostgreSQL schema without workspace column isolation; automatic migration is not supported"
            );
        }
    }

    private void ensureDocumentStatusMetadataColumn(Connection connection, Statement statement) throws SQLException {
        if (bootstrapStatements != null
            || !storageTableExists(connection, "document_status")
            || columnExists(connection, "document_status", "metadata")) {
            return;
        }
        statement.execute(
            """
                ALTER TABLE %s
                ADD COLUMN metadata JSONB NOT NULL DEFAULT '{}'::jsonb
                """.formatted(config.qualifiedTableName("document_status"))
        );
    }

    private void ensureEntityFilePathColumn(Connection connection, Statement statement) throws SQLException {
        if (bootstrapStatements != null
            || !storageTableExists(connection, "entities")
            || columnExists(connection, "entities", "file_path")) {
            return;
        }
        statement.execute(
            """
                ALTER TABLE %s
                ADD COLUMN file_path VARCHAR(32768) NOT NULL DEFAULT ''
                """.formatted(config.qualifiedTableName("entities"))
        );
    }

    /**
     * Adds the durable projection obligation marker to outboxes created before it existed. Both
     * statements are replay-safe: a custom bootstrap that never created the outbox is skipped and
     * an upgraded schema converges on one pass.
     */
    private void ensureOutboxUncertainColumn(Statement statement) throws SQLException {
        if (bootstrapStatements != null) {
            return;
        }
        statement.execute(
            """
                ALTER TABLE IF EXISTS %s
                ADD COLUMN IF NOT EXISTS projection_uncertain BOOLEAN NOT NULL DEFAULT FALSE
                """.formatted(config.qualifiedTableName("relation_projection_outbox"))
        );
    }

    /**
     * Adds the materialized attribute bag column to entity and relation tables created before the
     * column existed. Both statements are replay-safe: {@code ALTER TABLE IF EXISTS} skips a table
     * a custom bootstrap never created and {@code ADD COLUMN IF NOT EXISTS} skips a table that
     * already has the column, so every bootstrap (new or upgraded schema) converges in one pass.
     * Existing rows read back the {@code '{}'} default, i.e. the empty attribute map.
     */
    private void ensureAttributesColumn(Statement statement) throws SQLException {
        if (bootstrapStatements != null) {
            return;
        }
        for (String sql : attributesColumnStatements(config)) {
            statement.execute(sql);
        }
    }

    static List<String> attributesColumnStatements(PostgresStorageConfig config) {
        Objects.requireNonNull(config, "config");
        return List.of(
            """
                ALTER TABLE IF EXISTS %s
                ADD COLUMN IF NOT EXISTS attributes TEXT NOT NULL DEFAULT '{}'
                """.formatted(config.qualifiedTableName("entities")),
            """
                ALTER TABLE IF EXISTS %s
                ADD COLUMN IF NOT EXISTS attributes TEXT NOT NULL DEFAULT '{}'
                """.formatted(config.qualifiedTableName("relations"))
        );
    }

    private void validateWorkspaceColumns(Connection connection) throws SQLException {
        if (bootstrapStatements != null) {
            return;
        }
        for (String tableName : List.of(
            "documents",
            "chunks",
            "entities",
            "entity_aliases",
            "entity_chunks",
            "relations",
            "vectors",
            "document_status",
            "llm_cache",
            "embedding_space",
            "document_graph_snapshots",
            "chunk_graph_snapshots",
            "document_graph_journals",
            "chunk_graph_journals",
            "relation_assertion",
            "assertion_supersede_link",
            "assertion_cardinality_guard",
            "relation_assertion_participant",
            "relation_assertion_evidence",
            "entity_alias_map",
            "alias_version",
            "document_validity",
            "document_lifecycle_event",
            "document_provision_validity",
            "relation_projection_outbox",
            "relation_edge_projection",
            "relation_projection_quarantine_revision",
            "relation_source_replacement",
            "relation_assertion_retraction"
        )) {
            if (!columnExists(connection, tableName, "workspace_id")) {
                throw new IllegalStateException("PostgreSQL shared workspace table is missing workspace_id: " + tableName);
            }
        }
    }

    private void validateVectorDimensions(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            """
                SELECT format_type(attribute.atttypid, attribute.atttypmod)
                FROM pg_attribute attribute
                JOIN pg_class klass ON klass.oid = attribute.attrelid
                JOIN pg_namespace namespace ON namespace.oid = klass.relnamespace
                WHERE namespace.nspname = ?
                  AND klass.relname = ?
                  AND attribute.attname = 'embedding'
                  AND NOT attribute.attisdropped
                """
        )) {
            statement.setString(1, config.schema());
            statement.setString(2, config.tableName("vectors"));
            try (var resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new IllegalStateException("PostgreSQL vector table is missing embedding column");
                }

                String actualType = resultSet.getString(1);
                String expectedType = config.vectorDialect().columnType(config.vectorDimensions());
                if (!expectedType.equals(normalizeTypeName(actualType))) {
                    throw new IllegalStateException(
                        "Configured vector dimensions do not match existing schema: expected "
                            + expectedType
                            + " but found "
                            + actualType
                    );
                }
            }
        }
    }

    private static String normalizeTypeName(String typeName) {
        if (typeName == null) {
            return null;
        }
        int parameterIndex = typeName.indexOf('(');
        int schemaSeparatorIndex = typeName.lastIndexOf('.', parameterIndex >= 0 ? parameterIndex : typeName.length());
        if (schemaSeparatorIndex < 0) {
            return typeName;
        }
        return typeName.substring(schemaSeparatorIndex + 1);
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
            statement.setString(1, config.schema());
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
            statement.setString(1, config.schema());
            statement.setString(2, config.tableName(baseTableName));
            statement.setString(3, columnName);
            try (var resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private String dropConstraintSql(String tableBaseName, String constraintName) {
        return "ALTER TABLE "
            + config.qualifiedTableName(tableBaseName)
            + " DROP CONSTRAINT IF EXISTS "
            + quoteIdentifier(constraintName);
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

    private static String quoteIdentifier(String value) {
        return "\"" + value + "\"";
    }

    private record Migration(int version, List<String> statements) {
    }
}
