package io.github.lightrag.storage.mysql;

import io.github.lightrag.temporal.AssertionCursor;
import io.github.lightrag.temporal.AssertionEvidence;
import io.github.lightrag.temporal.AssertionPage;
import io.github.lightrag.temporal.AssertionParticipant;
import io.github.lightrag.temporal.AssertionQuery;
import io.github.lightrag.temporal.AssertionRetraction;
import io.github.lightrag.temporal.AssertionStatus;
import io.github.lightrag.temporal.Direction;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.EndReason;
import io.github.lightrag.temporal.FactBinding;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.ProjectionState;
import io.github.lightrag.temporal.RelationAssertion;
import io.github.lightrag.temporal.RelationAssertionStore;
import io.github.lightrag.temporal.RetractionAudit;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimeKind;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.ValiditySource;
import io.github.lightrag.temporal.assertion.AssertionLinkStore;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * MySQL assertion layer. Implements the same transaction visibility contract as
 * {@code InMemoryRelationAssertionStore}: {@code recordedAt <= k && (supersededAt is null ||
 * supersededAt > k) && (retractedAt is null || retractedAt > k)} with {@code k = knownAsOf ?? now}.
 */
public final class MySqlRelationAssertionStore implements RelationAssertionStore, AssertionLinkStore {

    /**
     * Upper bound of chunk ids per {@code IN} list; larger candidate sets are queried in batches and
     * merged by assertion id so a document-wide replacement cannot exhaust statement parameters.
     */
    private static final int SOURCE_CHUNK_BATCH_SIZE = 500;

    private static final String COLUMNS =
        "assertion_id, fact_id, version_no, idempotency_key, ontology_version, contract_hash, "
            + "relation_type, directionality, subject_entity_id, object_entity_id, valid_from_ms, valid_to_ms, "
            + "text_valid_from_ms, text_valid_to_ms, valid_from_text, valid_to_text, time_kind, time_precision, "
            + "time_zone, time_unknown, validity_source, source_document_validity_snapshot_json, "
            + "document_lifecycle_event_id, source_provision_id, provision_unresolved, recorded_at_ms, "
            + "superseded_at_ms, retracted_at_ms, status, end_reason, confidence, description, keywords, "
            + "attributes_json, source_document_id, source_revision_id, source_chunk_id, projection_state, "
            + "projected_edge_id, projected_at_ms";

    private static final String ALIASED_COLUMNS = "a.workspace_id, a." + COLUMNS.replace(", ", ", a.");

    private static final String INSERT_ASSERTION =
        "INSERT INTO %s (workspace_id, " + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, "
            + "?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private final MySqlJdbcConnectionAccess connectionAccess;
    private final String assertionTable;
    private final String participantTable;
    private final String evidenceTable;
    private final String linkTable;
    private final String retractionTable;
    private final String replacementTable;

    public MySqlRelationAssertionStore(DataSource dataSource, MySqlStorageConfig config) {
        this(MySqlJdbcConnectionAccess.forDataSource(dataSource), config);
    }

    MySqlRelationAssertionStore(MySqlJdbcConnectionAccess connectionAccess, MySqlStorageConfig config) {
        this.connectionAccess = Objects.requireNonNull(connectionAccess, "connectionAccess");
        var storageConfig = Objects.requireNonNull(config, "config");
        this.assertionTable = storageConfig.qualifiedTableName("relation_assertion");
        this.participantTable = storageConfig.qualifiedTableName("relation_assertion_participant");
        this.evidenceTable = storageConfig.qualifiedTableName("relation_assertion_evidence");
        this.linkTable = storageConfig.qualifiedTableName("assertion_supersede_link");
        this.retractionTable = storageConfig.qualifiedTableName("relation_assertion_retraction");
        this.replacementTable = storageConfig.qualifiedTableName("relation_source_replacement");
    }

    @Override
    public RelationAssertion append(RelationAssertion assertion) {
        var record = Objects.requireNonNull(assertion, "assertion");
        return connectionAccess.withConnection(connection -> inTransaction(
            connection,
            () -> appendInTransaction(connection, record)
        ));
    }

    @Override
    public Optional<RelationAssertion> find(String workspaceId, String assertionId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(assertionId, "assertionId");
        return connectionAccess.withConnection(connection -> {
            var sql = new Sql(workspaceId);
            sql.and("workspace_id = ?", workspaceId);
            sql.and("assertion_id = ?", assertionId);
            var items = read(connection, sql, assertionTable, 0);
            return items.isEmpty() ? Optional.empty() : Optional.of(items.get(0));
        });
    }

    @Override
    public AssertionPage findByFact(
        String workspaceId,
        String factId,
        AssertionQuery query,
        AssertionCursor cursor,
        int limit
    ) {
        var sql = visibilityQuery(workspaceId, query);
        sql.and("fact_id = ?", factId);
        return page(workspaceId, sql, cursor, limit);
    }

    @Override
    public AssertionPage findByEdge(
        String workspaceId,
        String edgeId,
        AssertionQuery query,
        AssertionCursor cursor,
        int limit
    ) {
        var sql = visibilityQuery(workspaceId, query);
        sql.and("projected_edge_id = ?", edgeId);
        return page(workspaceId, sql, cursor, limit);
    }

    @Override
    public AssertionPage findAdjacent(
        String workspaceId,
        String entityId,
        Direction direction,
        String relationType,
        AssertionQuery query,
        AssertionCursor cursor,
        int limit
    ) {
        var sql = visibilityQuery(workspaceId, query);
        if (entityId == null) {
            // Matches the reference store: no entity means no adjacent assertion.
            sql.and("1 = 0");
        } else {
            String subject = "(EXISTS (SELECT 1 FROM " + participantTable
                + " p WHERE p.workspace_id = a.workspace_id AND p.assertion_id = a.assertion_id"
                + " AND p.role = 'SUBJECT' AND LOWER(p.entity_id) = LOWER(?)))";
            String object = "(EXISTS (SELECT 1 FROM " + participantTable
                + " p WHERE p.workspace_id = a.workspace_id AND p.assertion_id = a.assertion_id"
                + " AND p.role = 'OBJECT' AND LOWER(p.entity_id) = LOWER(?)))";
            Direction effective = direction == null ? Direction.BOTH : direction;
            String subjectExists = subject;
            String objectExists = object;
            switch (effective) {
                case OUT -> sql.and(
                    "((a.directionality <> 'DIRECTED' AND (" + subjectExists + " OR " + objectExists + "))"
                        + " OR (a.directionality = 'DIRECTED' AND " + subjectExists + "))",
                    entityId, entityId, entityId
                );
                case IN -> sql.and(
                    "((a.directionality <> 'DIRECTED' AND (" + subjectExists + " OR " + objectExists + "))"
                        + " OR (a.directionality = 'DIRECTED' AND " + objectExists + "))",
                    entityId, entityId, entityId
                );
                case BOTH -> sql.and(
                    "(" + subjectExists + " OR " + objectExists + ")",
                    entityId, entityId
                );
            }
        }
        if (relationType != null) {
            sql.and("LOWER(relation_type) = LOWER(?)", relationType);
        }
        return page(workspaceId, sql, cursor, limit);
    }

    @Override
    public AssertionPage findAll(String workspaceId, AssertionQuery query, AssertionCursor cursor, int limit) {
        return page(workspaceId, visibilityQuery(workspaceId, query), cursor, limit);
    }

    /**
     * Candidate set for converging a replaced source. No status filter is applied: the caller
     * decides which candidates are still ACTIVE and must be retracted. Both the direct source chunk
     * and the evidence chunk index are consulted, so an assertion quoted from a replaced chunk is
     * found even when its own source chunk survived.
     */
    @Override
    public List<RelationAssertion> findBySourceChunks(String workspaceId, Collection<String> chunkIds) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        var distinct = new LinkedHashSet<String>();
        if (chunkIds != null) {
            for (String chunkId : chunkIds) {
                if (chunkId != null && !chunkId.isBlank()) {
                    distinct.add(chunkId.strip());
                }
            }
        }
        if (distinct.isEmpty()) {
            return List.of();
        }
        List<String> wanted = List.copyOf(distinct);
        return connectionAccess.withConnection(connection -> {
            Map<String, RelationAssertion> merged = new LinkedHashMap<>();
            for (int start = 0; start < wanted.size(); start += SOURCE_CHUNK_BATCH_SIZE) {
                List<String> batch = wanted.subList(
                    start,
                    Math.min(start + SOURCE_CHUNK_BATCH_SIZE, wanted.size())
                );
                var sql = new Sql(workspaceId);
                sql.and("workspace_id = ?", workspaceId);
                String placeholders = placeholders(batch.size());
                sql.and(
                    "(source_chunk_id IN (" + placeholders + ")"
                        + " OR EXISTS (SELECT 1 FROM " + evidenceTable + " ev"
                        + " WHERE ev.workspace_id = a.workspace_id"
                        + " AND ev.assertion_id = a.assertion_id"
                        + " AND ev.chunk_id IN (" + placeholders + ")))",
                    chunkParameters(batch)
                );
                for (RelationAssertion assertion : read(connection, sql, assertionTable, 0)) {
                    merged.putIfAbsent(assertion.assertionId(), assertion);
                }
            }
            List<RelationAssertion> matches = new ArrayList<>(merged.values());
            matches.sort(Comparator.comparing(RelationAssertion::recordedAt)
                .thenComparing(RelationAssertion::assertionId));
            return List.copyOf(matches);
        });
    }

    @Override
    public List<FactBinding> findActiveFacts(
        String workspaceId,
        String relationType,
        Map<String, String> keyRoles,
        TimeInterval overlap,
        Instant knownAsOf
    ) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(relationType, "relationType");
        Instant knownAt = knownAsOf == null ? Instant.now() : knownAsOf;
        Map<String, String> requested = normalizeKeyRoles(keyRoles);
        var sql = new Sql(workspaceId);
        sql.and("workspace_id = ?", workspaceId);
        sql.and("LOWER(relation_type) = LOWER(?)", relationType);
        sql.and("recorded_at_ms <= ?", knownAt);
        sql.and("(superseded_at_ms IS NULL OR superseded_at_ms > ?)", knownAt);
        sql.and("(retracted_at_ms IS NULL OR retracted_at_ms > ?)", knownAt);
        if (overlap != null) {
            sql.and(
                "(time_unknown = TRUE OR (time_kind <> 'TIMELESS' AND valid_from_ms IS NOT NULL"
                    + " AND (? IS NULL OR valid_from_ms < ?)"
                    + " AND (valid_to_ms IS NULL OR valid_to_ms > ?)))",
                MySqlTemporalCodec.millis(overlap.to()),
                MySqlTemporalCodec.millis(overlap.to()),
                MySqlTemporalCodec.millis(overlap.from())
            );
        }
        return connectionAccess.withConnection(connection -> {
            List<RelationAssertion> assertions = read(connection, sql, assertionTable, 0);
            Map<String, List<RelationAssertion>> groups = new LinkedHashMap<>();
            for (RelationAssertion assertion : assertions) {
                Map<String, String> values = keyRoleValues(assertion, requested);
                if (values == null || !keyValuesMatch(values, requested)) {
                    continue;
                }
                groups.computeIfAbsent(assertion.factId(), ignored -> new ArrayList<>()).add(assertion);
            }
            List<FactBinding> facts = new ArrayList<>(groups.size());
            for (Map.Entry<String, List<RelationAssertion>> group : groups.entrySet()) {
                List<TimeInterval> windows = new ArrayList<>();
                List<String> assertionIds = new ArrayList<>(group.getValue().size());
                for (RelationAssertion version : group.getValue()) {
                    assertionIds.add(version.assertionId());
                    if (!version.timeUnknown()
                        && version.timeKind() != TimeKind.TIMELESS
                        && version.validFrom() != null) {
                        windows.add(new TimeInterval(
                            version.validFrom(), version.validTo(), version.timePrecision()
                        ));
                    }
                }
                facts.add(new FactBinding(
                    group.getKey(),
                    keyRoleValues(group.getValue().get(0), requested),
                    windows,
                    assertionIds
                ));
            }
            facts.sort((left, right) -> left.factGroupId().compareTo(right.factGroupId()));
            return List.copyOf(facts);
        });
    }

    @Override
    public void linkSupersede(
        String workspaceId,
        String supersedeOpId,
        String previousAssertionId,
        String nextAssertionId,
        Instant at,
        String reason
    ) {
        Objects.requireNonNull(at, "at");
        connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            RelationAssertion previous = findRaw(connection, workspaceId, previousAssertionId);
            RelationAssertion next = findRaw(connection, workspaceId, nextAssertionId);
            requireValidLink(connection, workspaceId, previous, next, previousAssertionId, nextAssertionId);
            if (isLinked(connection, workspaceId, previousAssertionId, nextAssertionId)) {
                return null;
            }
            String opId = supersedeOpId == null || supersedeOpId.isBlank()
                ? supersedeOpId(nextAssertionId, previousAssertionId)
                : supersedeOpId.strip();
            insertLink(connection, new SupersedeLink(
                workspaceId,
                previousAssertionId,
                nextAssertionId,
                at,
                reason == null || reason.isBlank() ? "CORRECTION" : reason.strip(),
                opId
            ));
            applySupersede(connection, workspaceId, previousAssertionId, at);
            return null;
        }));
    }

    @Override
    public void markRetracted(String workspaceId, String assertionId, Instant at, String reason) {
        markRetracted(workspaceId, assertionId, at, RetractionAudit.manual(reason));
    }

    /**
     * Retracts the assertion and writes its audit row in one transaction. A rejected transition (the
     * assertion already left ACTIVE) leaves no audit row, so the table only describes retractions
     * this store actually performed.
     */
    @Override
    public void markRetracted(String workspaceId, String assertionId, Instant at, RetractionAudit audit) {
        Objects.requireNonNull(at, "at");
        var retractionAudit = Objects.requireNonNull(audit, "audit");
        connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            RelationAssertion current = findRaw(connection, workspaceId, assertionId);
            if (current == null) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.CORRECTION_TARGET_MISSING,
                    "assertion not found in workspace: " + assertionId
                );
            }
            if (current.status() != AssertionStatus.ACTIVE) {
                // First terminal state wins.
                return null;
            }
            if (!retract(connection, workspaceId, assertionId, at)) {
                return null;
            }
            insertRetraction(connection, new AssertionRetraction(
                workspaceId, assertionId, at, retractionAudit
            ));
            return null;
        }));
    }

    @Override
    public void recordRetraction(AssertionRetraction retraction) {
        var record = Objects.requireNonNull(retraction, "retraction");
        connectionAccess.withConnection(connection -> {
            insertRetraction(connection, record);
            return null;
        });
    }

    @Override
    public Optional<AssertionRetraction> findRetraction(String workspaceId, String assertionId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(assertionId, "assertionId");
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                """
                SELECT workspace_id, assertion_id, retracted_at_ms, reason, actor, task_id, operation_id
                FROM %s
                WHERE workspace_id = ?
                  AND assertion_id = ?
                """.formatted(retractionTable)
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, assertionId);
                try (ResultSet resultSet = statement.executeQuery()) {
                    if (!resultSet.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(readRetraction(resultSet));
                }
            }
        });
    }

    @Override
    public long deleteSourceReplacementAuditsBefore(String workspaceId, Instant cutoff, int limit) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(cutoff, "cutoff");
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive");
        }
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                """
                DELETE FROM %s
                WHERE (workspace_id, assertion_id) IN (
                    SELECT picked.workspace_id, picked.assertion_id
                    FROM (
                        SELECT r.workspace_id AS workspace_id, r.assertion_id AS assertion_id
                        FROM %s r
                        LEFT JOIN %s s
                          ON s.workspace_id = r.workspace_id
                         AND s.operation_id = r.operation_id
                        WHERE r.workspace_id = ?
                          AND r.operation_id IS NOT NULL
                          AND r.retracted_at_ms < ?
                          AND s.operation_id IS NULL
                        ORDER BY r.retracted_at_ms, r.assertion_id
                        LIMIT ?
                    ) picked
                )
                """.formatted(retractionTable, retractionTable, replacementTable)
            )) {
                statement.setString(1, workspaceId);
                MySqlTemporalCodec.setInstant(statement, 2, cutoff);
                statement.setInt(3, limit);
                return (long) statement.executeUpdate();
            }
        });
    }

    @Override
    public long purgeSourceReplacementAuditsBefore(Instant cutoff, int limit) {
        Objects.requireNonNull(cutoff, "cutoff");
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive");
        }
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                """
                DELETE FROM %s
                WHERE (workspace_id, assertion_id) IN (
                    SELECT picked.workspace_id, picked.assertion_id
                    FROM (
                        SELECT r.workspace_id AS workspace_id, r.assertion_id AS assertion_id
                        FROM %s r
                        LEFT JOIN %s s
                          ON s.workspace_id = r.workspace_id
                         AND s.operation_id = r.operation_id
                        WHERE r.operation_id IS NOT NULL
                          AND r.retracted_at_ms < ?
                          AND s.operation_id IS NULL
                        ORDER BY r.retracted_at_ms, r.assertion_id
                        LIMIT ?
                    ) picked
                )
                """.formatted(retractionTable, retractionTable, replacementTable)
            )) {
                MySqlTemporalCodec.setInstant(statement, 1, cutoff);
                statement.setInt(2, limit);
                return (long) statement.executeUpdate();
            }
        });
    }

    @Override
    public void record(SupersedeLink link) {
        Objects.requireNonNull(link, "link");
        connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            RelationAssertion previous = findRaw(connection, link.workspaceId(), link.previousAssertionId());
            RelationAssertion next = findRaw(connection, link.workspaceId(), link.nextAssertionId());
            requireValidLink(
                connection,
                link.workspaceId(),
                previous,
                next,
                link.previousAssertionId(),
                link.nextAssertionId()
            );
            insertLink(connection, link);
            return null;
        }));
    }

    @Override
    public boolean isLinked(String workspaceId, String previousAssertionId, String nextAssertionId) {
        return connectionAccess.withConnection(connection ->
            isLinked(connection, workspaceId, previousAssertionId, nextAssertionId));
    }

    @Override
    public List<SupersedeLink> linksInto(String workspaceId, String previousAssertionId) {
        return links(workspaceId, "previous_assertion_id", previousAssertionId, "linked_at_ms, next_assertion_id");
    }

    @Override
    public List<SupersedeLink> linksOutOf(String workspaceId, String nextAssertionId) {
        return links(workspaceId, "next_assertion_id", nextAssertionId, "previous_assertion_id");
    }

    @Override
    public List<SupersedeLink> links(String workspaceId) {
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                """
                SELECT workspace_id, previous_assertion_id, next_assertion_id, linked_at_ms,
                       link_reason, supersede_op_id
                FROM %s
                WHERE workspace_id = ?
                ORDER BY previous_assertion_id, next_assertion_id
                """.formatted(linkTable)
            )) {
                statement.setString(1, workspaceId);
                try (ResultSet resultSet = statement.executeQuery()) {
                    List<SupersedeLink> result = new ArrayList<>();
                    while (resultSet.next()) {
                        result.add(readLink(resultSet));
                    }
                    return List.copyOf(result);
                }
            }
        });
    }

    @Override
    public void replaceLinks(String workspaceId, List<SupersedeLink> links) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(links, "links");
        connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM " + linkTable + " WHERE workspace_id = ?"
            )) {
                statement.setString(1, workspaceId);
                statement.executeUpdate();
            }
            for (SupersedeLink link : links) {
                if (!workspaceId.equals(link.workspaceId())) {
                    throw new TemporalValidationException(
                        TemporalDiagnostics.CORRECTION_SCOPE_MISMATCH,
                        "supersede link belongs to workspace " + link.workspaceId()
                            + " instead of " + workspaceId
                    );
                }
                insertLink(connection, link);
            }
            return null;
        }));
    }

    @Override
    public void replaceAll(String workspaceId, List<RelationAssertion> assertions) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(assertions, "assertions");
        connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            for (String table : List.of(
                evidenceTable, participantTable, linkTable, retractionTable, assertionTable
            )) {
                try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM " + table + " WHERE workspace_id = ?"
                )) {
                    statement.setString(1, workspaceId);
                    statement.executeUpdate();
                }
            }
            for (RelationAssertion assertion : assertions) {
                if (!workspaceId.equals(assertion.workspaceId())) {
                    throw new TemporalValidationException(
                        TemporalDiagnostics.CORRECTION_SCOPE_MISMATCH,
                        "assertion " + assertion.assertionId() + " belongs to workspace "
                            + assertion.workspaceId() + " instead of " + workspaceId
                    );
                }
                insertAssertion(connection, assertion);
                insertChildren(connection, assertion);
            }
            return null;
        }));
    }

    private List<SupersedeLink> links(String workspaceId, String column, String value, String orderBy) {
        return connectionAccess.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                """
                SELECT workspace_id, previous_assertion_id, next_assertion_id, linked_at_ms,
                       link_reason, supersede_op_id
                FROM %s
                WHERE workspace_id = ?
                  AND %s = ?
                ORDER BY %s
                """.formatted(linkTable, column, orderBy)
            )) {
                statement.setString(1, workspaceId);
                statement.setString(2, value);
                try (ResultSet resultSet = statement.executeQuery()) {
                    List<SupersedeLink> result = new ArrayList<>();
                    while (resultSet.next()) {
                        result.add(readLink(resultSet));
                    }
                    return List.copyOf(result);
                }
            }
        });
    }

    private RelationAssertion appendInTransaction(Connection connection, RelationAssertion assertion)
        throws SQLException {
        RelationAssertion duplicate = findByIdempotency(connection, assertion.workspaceId(), assertion.idempotencyKey());
        if (duplicate != null) {
            return duplicate;
        }
        if (findRaw(connection, assertion.workspaceId(), assertion.assertionId()) != null) {
            throw new TemporalValidationException(
                TemporalDiagnostics.CORRECTION_SCOPE_MISMATCH,
                "assertionId already exists in workspace: " + assertion.assertionId()
            );
        }
        List<String> predecessors = distinctIds(assertion.supersedesAssertionIds());
        if (predecessors.contains(assertion.assertionId())) {
            throw new TemporalValidationException(
                TemporalDiagnostics.CORRECTION_CYCLE,
                "assertion must not supersede itself: " + assertion.assertionId()
            );
        }
        for (String predecessorId : predecessors) {
            RelationAssertion predecessor = findRaw(connection, assertion.workspaceId(), predecessorId);
            if (predecessor == null) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.CORRECTION_TARGET_MISSING,
                    "predecessor not found in workspace: " + predecessorId
                );
            }
            if (!predecessor.factId().equals(assertion.factId())) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.CORRECTION_SCOPE_MISMATCH,
                    "predecessor " + predecessorId + " belongs to a different fact"
                );
            }
            if (reaches(connection, assertion.workspaceId(), assertion.assertionId(), predecessorId)) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.CORRECTION_CYCLE,
                    "supersede link would create a cycle through " + predecessorId
                );
            }
        }

        RelationAssertion stored = null;
        for (int attempt = 0; attempt < 2 && stored == null; attempt++) {
            int versionNo = nextVersion(connection, assertion.workspaceId(), assertion.factId());
            RelationAssertion candidate = assertion.toBuilder().versionNo(versionNo).build();
            try {
                insertAssertion(connection, candidate);
                insertChildren(connection, candidate);
                stored = candidate;
            } catch (SQLIntegrityConstraintViolationException duplicateKey) {
                RelationAssertion winner = findByIdempotency(
                    connection, assertion.workspaceId(), assertion.idempotencyKey()
                );
                if (winner != null) {
                    return winner;
                }
                if (attempt == 1) {
                    throw duplicateKey;
                }
            }
        }
        if (stored == null) {
            throw new IllegalStateException("failed to append assertion " + assertion.assertionId());
        }
        for (String predecessorId : predecessors) {
            SupersedeLink link = new SupersedeLink(
                stored.workspaceId(),
                predecessorId,
                stored.assertionId(),
                stored.recordedAt(),
                supersedeReason(stored),
                supersedeOpId(stored.assertionId(), predecessorId)
            );
            insertLink(connection, link);
            applySupersede(connection, stored.workspaceId(), predecessorId, stored.recordedAt());
        }
        return stored;
    }

    private void insertAssertion(Connection connection, RelationAssertion assertion) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(INSERT_ASSERTION.formatted(
            assertionTable, COLUMNS
        ))) {
            int index = 1;
            statement.setString(index++, assertion.workspaceId());
            statement.setString(index++, assertion.assertionId());
            statement.setString(index++, assertion.factId());
            statement.setInt(index++, assertion.versionNo());
            statement.setString(index++, assertion.idempotencyKey());
            statement.setString(index++, assertion.ontologyVersion());
            statement.setString(index++, assertion.contractHash());
            statement.setString(index++, assertion.relationType());
            statement.setString(index++, assertion.directionality().name());
            statement.setString(index++, assertion.subject().entityId());
            statement.setString(index++, assertion.object().entityId());
            MySqlTemporalCodec.setInstant(statement, index++, assertion.validFrom());
            MySqlTemporalCodec.setInstant(statement, index++, assertion.validTo());
            MySqlTemporalCodec.setInstant(statement, index++, assertion.textValidFrom());
            MySqlTemporalCodec.setInstant(statement, index++, assertion.textValidTo());
            statement.setString(index++, null);
            statement.setString(index++, null);
            statement.setString(index++, assertion.timeKind().name());
            statement.setString(index++, assertion.timePrecision().name());
            statement.setString(index++, assertion.timeZone());
            statement.setBoolean(index++, assertion.timeUnknown());
            statement.setString(index++, assertion.validitySource().name());
            statement.setString(index++, MySqlTemporalCodec.writeSnapshot(assertion.documentValiditySnapshot()));
            statement.setString(index++, assertion.documentLifecycleEventId());
            statement.setString(index++, assertion.sourceProvisionId());
            statement.setBoolean(index++, assertion.provisionUnresolved());
            MySqlTemporalCodec.setInstant(statement, index++, assertion.recordedAt());
            MySqlTemporalCodec.setInstant(statement, index++, assertion.supersededAt());
            MySqlTemporalCodec.setInstant(statement, index++, assertion.retractedAt());
            statement.setString(index++, assertion.status().name());
            statement.setString(index++, assertion.endReason() == null ? null : assertion.endReason().name());
            statement.setDouble(index++, assertion.confidence());
            statement.setString(index++, assertion.description());
            Object keywords = assertion.attributes().get("keywords");
            statement.setString(index++, keywords == null ? null : String.valueOf(keywords));
            statement.setString(index++, MySqlJsonCodec.writeObjectMap(assertion.attributes()));
            statement.setString(index++, assertion.sourceDocumentId());
            statement.setString(index++, assertion.sourceRevisionId());
            statement.setString(index++, assertion.sourceChunkId());
            statement.setString(index++, assertion.projectionState().name());
            statement.setString(index++, assertion.projectedEdgeId());
            MySqlTemporalCodec.setInstant(statement, index, assertion.projectedAt());
            statement.executeUpdate();
        }
    }

    private void insertChildren(Connection connection, RelationAssertion assertion) throws SQLException {
        if (!assertion.participants().isEmpty()) {
            try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO %s (workspace_id, assertion_id, role, entity_id, ordinal, entity_type)
                VALUES (?, ?, ?, ?, ?, ?)
                """.formatted(participantTable)
            )) {
                for (AssertionParticipant participant : assertion.participants()) {
                    statement.setString(1, assertion.workspaceId());
                    statement.setString(2, assertion.assertionId());
                    statement.setString(3, participant.role());
                    statement.setString(4, participant.entityId());
                    statement.setInt(5, participant.ordinal());
                    statement.setString(6, participant.entityType());
                    statement.addBatch();
                }
                statement.executeBatch();
            }
        }
        if (!assertion.evidence().isEmpty()) {
            try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO %s (
                    workspace_id, assertion_id, chunk_id, document_id, quote, start_offset,
                    end_offset, confidence, source_file
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE confidence = VALUES(confidence), quote = VALUES(quote)
                """.formatted(evidenceTable)
            )) {
                for (AssertionEvidence evidence : assertion.evidence()) {
                    statement.setString(1, assertion.workspaceId());
                    statement.setString(2, assertion.assertionId());
                    statement.setString(3, evidence.chunkId());
                    statement.setString(4, evidence.documentId());
                    statement.setString(5, evidence.quote());
                    statement.setInt(6, evidence.startOffset());
                    statement.setInt(7, evidence.endOffset());
                    statement.setDouble(8, evidence.confidence());
                    statement.setString(9, evidence.sourceFile());
                    statement.addBatch();
                }
                statement.executeBatch();
            }
        }
    }

    private AssertionPage page(String workspaceId, Sql sql, AssertionCursor cursor, int limit) {
        CursorKey key = decodeCursor(cursor);
        return connectionAccess.withConnection(connection -> {
            int total = count(connection, sql, assertionTable);
            if (limit <= 0) {
                return new AssertionPage(List.of(), null, total > 0, total);
            }
            var paged = new Sql(sql);
            if (key != null) {
                paged.and(
                    "(recorded_at_ms > ? OR (recorded_at_ms = ? AND assertion_id > ?))",
                    key.recordedAtMs(),
                    key.recordedAtMs(),
                    key.assertionId()
                );
            }
            List<RelationAssertion> matches = read(connection, paged, assertionTable, limit + 1);
            boolean hasMore = matches.size() > limit;
            List<RelationAssertion> items = hasMore ? new ArrayList<>(matches.subList(0, limit)) : matches;
            String nextCursor = null;
            if (hasMore && !items.isEmpty()) {
                RelationAssertion last = items.get(items.size() - 1);
                nextCursor = last.recordedAt().toEpochMilli() + ":" + last.assertionId();
            }
            return new AssertionPage(items, nextCursor, hasMore, total);
        });
    }

    private List<RelationAssertion> read(Connection connection, Sql sql, String table, int limit)
        throws SQLException {
        String statementSql = "SELECT " + ALIASED_COLUMNS
            + " FROM " + table + " a WHERE " + sql.clause()
            + " ORDER BY a.recorded_at_ms, a.assertion_id"
            + (limit > 0 ? " LIMIT " + limit : "");
        List<RelationAssertion.Builder> builders = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(statementSql)) {
            sql.bind(statement);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    // Participants are loaded below; building here would reject the row before the
                    // identity roles are attached.
                    builders.add(builder(resultSet));
                    ids.add(resultSet.getString("assertion_id"));
                }
            }
        }
        if (builders.isEmpty()) {
            return List.of();
        }
        Map<String, List<AssertionParticipant>> participants = loadParticipants(connection, sql.workspaceId(), ids);
        Map<String, List<AssertionEvidence>> evidence = loadEvidence(connection, sql.workspaceId(), ids);
        Map<String, List<String>> supersedes = loadSupersedes(connection, sql.workspaceId(), ids);
        List<RelationAssertion> result = new ArrayList<>(builders.size());
        for (int index = 0; index < builders.size(); index++) {
            String id = ids.get(index);
            result.add(builders.get(index)
                .participants(participants.getOrDefault(id, List.of()))
                .evidence(evidence.getOrDefault(id, List.of()))
                .supersedesAssertionIds(supersedes.getOrDefault(id, List.of()))
                .build());
        }
        return List.copyOf(result);
    }

    private Map<String, List<AssertionParticipant>> loadParticipants(
        Connection connection,
        String workspaceId,
        List<String> assertionIds
    ) throws SQLException {
        Map<String, List<AssertionParticipant>> result = new LinkedHashMap<>();
        if (assertionIds.isEmpty()) {
            return result;
        }
        String placeholders = placeholders(assertionIds.size());
        try (PreparedStatement statement = connection.prepareStatement(
            """
            SELECT assertion_id, role, entity_id, ordinal, entity_type
            FROM %s
            WHERE workspace_id = ?
              AND assertion_id IN (%s)
            ORDER BY assertion_id, ordinal, role
            """.formatted(participantTable, placeholders)
        )) {
            statement.setString(1, workspaceId);
            for (int index = 0; index < assertionIds.size(); index++) {
                statement.setString(index + 2, assertionIds.get(index));
            }
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    result.computeIfAbsent(resultSet.getString("assertion_id"), ignored -> new ArrayList<>())
                        .add(new AssertionParticipant(
                            resultSet.getString("role"),
                            resultSet.getString("entity_id"),
                            resultSet.getInt("ordinal"),
                            resultSet.getString("entity_type")
                        ));
                }
            }
        }
        return result;
    }

    private Map<String, List<AssertionEvidence>> loadEvidence(
        Connection connection,
        String workspaceId,
        List<String> assertionIds
    ) throws SQLException {
        Map<String, List<AssertionEvidence>> result = new LinkedHashMap<>();
        if (assertionIds.isEmpty()) {
            return result;
        }
        String placeholders = placeholders(assertionIds.size());
        try (PreparedStatement statement = connection.prepareStatement(
            """
            SELECT assertion_id, chunk_id, document_id, quote, start_offset, end_offset,
                   confidence, source_file
            FROM %s
            WHERE workspace_id = ?
              AND assertion_id IN (%s)
            ORDER BY assertion_id, chunk_id, start_offset
            """.formatted(evidenceTable, placeholders)
        )) {
            statement.setString(1, workspaceId);
            for (int index = 0; index < assertionIds.size(); index++) {
                statement.setString(index + 2, assertionIds.get(index));
            }
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    result.computeIfAbsent(resultSet.getString("assertion_id"), ignored -> new ArrayList<>())
                        .add(new AssertionEvidence(
                            resultSet.getString("chunk_id"),
                            resultSet.getString("document_id"),
                            resultSet.getString("quote"),
                            resultSet.getInt("start_offset"),
                            resultSet.getInt("end_offset"),
                            resultSet.getDouble("confidence"),
                            resultSet.getString("source_file")
                        ));
                }
            }
        }
        return result;
    }

    private Map<String, List<String>> loadSupersedes(
        Connection connection,
        String workspaceId,
        List<String> assertionIds
    ) throws SQLException {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (assertionIds.isEmpty()) {
            return result;
        }
        String placeholders = placeholders(assertionIds.size());
        try (PreparedStatement statement = connection.prepareStatement(
            """
            SELECT next_assertion_id, previous_assertion_id
            FROM %s
            WHERE workspace_id = ?
              AND next_assertion_id IN (%s)
            ORDER BY next_assertion_id, previous_assertion_id
            """.formatted(linkTable, placeholders)
        )) {
            statement.setString(1, workspaceId);
            for (int index = 0; index < assertionIds.size(); index++) {
                statement.setString(index + 2, assertionIds.get(index));
            }
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    result.computeIfAbsent(resultSet.getString("next_assertion_id"), ignored -> new ArrayList<>())
                        .add(resultSet.getString("previous_assertion_id"));
                }
            }
        }
        return result;
    }

    private RelationAssertion findRaw(Connection connection, String workspaceId, String assertionId)
        throws SQLException {
        if (assertionId == null) {
            return null;
        }
        var sql = new Sql(workspaceId);
        sql.and("workspace_id = ?", workspaceId);
        sql.and("assertion_id = ?", assertionId);
        List<RelationAssertion> items = read(connection, sql, assertionTable, 0);
        return items.isEmpty() ? null : items.get(0);
    }

    private RelationAssertion findByIdempotency(
        Connection connection,
        String workspaceId,
        String idempotencyKey
    ) throws SQLException {
        var sql = new Sql(workspaceId);
        sql.and("workspace_id = ?", workspaceId);
        sql.and("idempotency_key = ?", idempotencyKey);
        List<RelationAssertion> items = read(connection, sql, assertionTable, 0);
        return items.isEmpty() ? null : items.get(0);
    }

    private int count(Connection connection, Sql sql, String table) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT COUNT(*) FROM " + table + " a WHERE " + sql.clause()
        )) {
            sql.bind(statement);
            try (ResultSet resultSet = statement.executeQuery()) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    private int nextVersion(Connection connection, String workspaceId, String factId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            """
            SELECT version_no
            FROM %s
            WHERE workspace_id = ?
              AND fact_id = ?
            ORDER BY version_no DESC
            LIMIT 1
            FOR UPDATE
            """.formatted(assertionTable)
        )) {
            statement.setString(1, workspaceId);
            statement.setString(2, factId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getInt(1) + 1 : 1;
            }
        }
    }

    private void requireValidLink(
        Connection connection,
        String workspaceId,
        RelationAssertion previous,
        RelationAssertion next,
        String previousAssertionId,
        String nextAssertionId
    ) throws SQLException {
        if (previous == null || next == null) {
            throw new TemporalValidationException(
                TemporalDiagnostics.CORRECTION_TARGET_MISSING,
                "supersede link endpoints must exist in workspace " + workspaceId
            );
        }
        if (previous.assertionId().equals(next.assertionId())) {
            throw new TemporalValidationException(
                TemporalDiagnostics.CORRECTION_CYCLE,
                "assertion must not supersede itself: " + previousAssertionId
            );
        }
        if (!previous.factId().equals(next.factId())) {
            throw new TemporalValidationException(
                TemporalDiagnostics.CORRECTION_SCOPE_MISMATCH,
                "supersede link must stay within one fact"
            );
        }
        if (reaches(connection, workspaceId, nextAssertionId, previousAssertionId)) {
            throw new TemporalValidationException(
                TemporalDiagnostics.CORRECTION_CYCLE,
                "supersede link would create a cycle through " + previousAssertionId
            );
        }
    }

    private boolean reaches(Connection connection, String workspaceId, String from, String to)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            """
            WITH RECURSIVE chain (assertion_id) AS (
                SELECT next_assertion_id
                FROM %s
                WHERE workspace_id = ?
                  AND previous_assertion_id = ?
                UNION
                SELECT link.next_assertion_id
                FROM %s link
                JOIN chain ON link.previous_assertion_id = chain.assertion_id
                WHERE link.workspace_id = ?
            )
            SELECT 1 FROM chain WHERE assertion_id = ? LIMIT 1
            """.formatted(linkTable, linkTable)
        )) {
            statement.setString(1, workspaceId);
            statement.setString(2, from);
            statement.setString(3, workspaceId);
            statement.setString(4, to);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private void insertLink(Connection connection, SupersedeLink link) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            """
            INSERT IGNORE INTO %s (
                workspace_id, previous_assertion_id, next_assertion_id, linked_at_ms,
                link_reason, supersede_op_id
            ) VALUES (?, ?, ?, ?, ?, ?)
            """.formatted(linkTable)
        )) {
            statement.setString(1, link.workspaceId());
            statement.setString(2, link.previousAssertionId());
            statement.setString(3, link.nextAssertionId());
            MySqlTemporalCodec.setInstant(statement, 4, link.linkedAt());
            statement.setString(5, link.reason());
            statement.setString(6, link.supersedeOpId());
            statement.executeUpdate();
        }
    }

    private void applySupersede(Connection connection, String workspaceId, String assertionId, Instant at)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            """
            UPDATE %s
            SET status = 'SUPERSEDED', superseded_at_ms = ?
            WHERE workspace_id = ?
              AND assertion_id = ?
              AND status <> 'RETRACTED'
              AND (superseded_at_ms IS NULL OR superseded_at_ms > ?)
            """.formatted(assertionTable)
        )) {
            MySqlTemporalCodec.setInstant(statement, 1, at);
            statement.setString(2, workspaceId);
            statement.setString(3, assertionId);
            MySqlTemporalCodec.setInstant(statement, 4, at);
            statement.executeUpdate();
        }
    }

    private boolean retract(Connection connection, String workspaceId, String assertionId, Instant at)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            """
            UPDATE %s
            SET status = 'RETRACTED', retracted_at_ms = ?, end_reason = 'RETRACTION'
            WHERE workspace_id = ?
              AND assertion_id = ?
              AND status = 'ACTIVE'
            """.formatted(assertionTable)
        )) {
            MySqlTemporalCodec.setInstant(statement, 1, at);
            statement.setString(2, workspaceId);
            statement.setString(3, assertionId);
            return statement.executeUpdate() > 0;
        }
    }

    /**
     * The audit row is keyed by {@code (workspace_id, assertion_id)} and an existing row wins: the
     * first reason a retraction was performed for is the one kept, which keeps a replayed
     * convergence from rewriting audit history.
     */
    private void insertRetraction(Connection connection, AssertionRetraction retraction) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            """
            INSERT INTO %s (
                workspace_id, assertion_id, retracted_at_ms, reason, actor, task_id, operation_id,
                recorded_at_ms
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE assertion_id = assertion_id
            """.formatted(retractionTable)
        )) {
            statement.setString(1, retraction.workspaceId());
            statement.setString(2, retraction.assertionId());
            MySqlTemporalCodec.setInstant(statement, 3, retraction.retractedAt());
            statement.setString(4, retraction.audit().reason());
            statement.setString(5, retraction.audit().actor());
            statement.setString(6, retraction.audit().taskId());
            statement.setString(7, retraction.audit().operationId());
            MySqlTemporalCodec.setInstant(statement, 8, Instant.now());
            statement.executeUpdate();
        }
    }

    private static AssertionRetraction readRetraction(ResultSet resultSet) throws SQLException {
        return new AssertionRetraction(
            resultSet.getString("workspace_id"),
            resultSet.getString("assertion_id"),
            MySqlTemporalCodec.instant(resultSet, "retracted_at_ms"),
            new RetractionAudit(
                resultSet.getString("reason"),
                resultSet.getString("actor"),
                resultSet.getString("task_id"),
                resultSet.getString("operation_id")
            )
        );
    }

    /**
     * Binds the chunk ids twice: once for the source-chunk branch and once for the evidence branch.
     */
    private static Object[] chunkParameters(List<String> chunkIds) {
        Object[] parameters = new Object[chunkIds.size() * 2];
        for (int index = 0; index < chunkIds.size(); index++) {
            parameters[index] = chunkIds.get(index);
            parameters[index + chunkIds.size()] = chunkIds.get(index);
        }
        return parameters;
    }

    private boolean isLinked(Connection connection, String workspaceId, String previous, String next)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            """
            SELECT 1 FROM %s
            WHERE workspace_id = ?
              AND previous_assertion_id = ?
              AND next_assertion_id = ?
            """.formatted(linkTable)
        )) {
            statement.setString(1, workspaceId);
            statement.setString(2, previous);
            statement.setString(3, next);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private static SupersedeLink readLink(ResultSet resultSet) throws SQLException {
        return new SupersedeLink(
            resultSet.getString("workspace_id"),
            resultSet.getString("previous_assertion_id"),
            resultSet.getString("next_assertion_id"),
            MySqlTemporalCodec.instant(resultSet, "linked_at_ms"),
            resultSet.getString("link_reason"),
            resultSet.getString("supersede_op_id")
        );
    }

    private static Sql visibilityQuery(String workspaceId, AssertionQuery query) {
        AssertionQuery effective = query == null ? AssertionQuery.current() : query;
        Instant knownAsOf = effective.knownAsOf() == null ? Instant.now() : effective.knownAsOf();
        var sql = new Sql(Objects.requireNonNull(workspaceId, "workspaceId"));
        sql.and("workspace_id = ?", workspaceId);
        sql.and("recorded_at_ms <= ?", knownAsOf);
        if (!effective.includeSuperseded()) {
            sql.and("(superseded_at_ms IS NULL OR superseded_at_ms > ?)", knownAsOf);
            sql.and("(retracted_at_ms IS NULL OR retracted_at_ms > ?)", knownAsOf);
        }
        if (effective.relationType() != null) {
            sql.and("LOWER(relation_type) = LOWER(?)", effective.relationType());
        }
        if (!effective.edgeIds().isEmpty()) {
            List<String> edgeIds = new ArrayList<>(effective.edgeIds());
            sql.and(
                "projected_edge_id IN (" + placeholders(edgeIds.size()) + ")",
                edgeIds.toArray()
            );
        }
        if (effective.validFrom() != null && effective.validTo() != null) {
            sql.and(
                "valid_from_ms IS NOT NULL AND valid_from_ms < ?"
                    + " AND (valid_to_ms IS NULL OR valid_to_ms > ?)",
                effective.validTo(),
                effective.validFrom()
            );
        }
        return sql;
    }

    private static Map<String, String> normalizeKeyRoles(Map<String, String> keyRoles) {
        Map<String, String> normalized = new LinkedHashMap<>();
        if (keyRoles == null) {
            return normalized;
        }
        for (Map.Entry<String, String> entry : keyRoles.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank()) {
                throw new TemporalValidationException(
                    TemporalDiagnostics.ASSERTION_PARTICIPANT_INVALID,
                    "key role must not be blank"
                );
            }
            normalized.put(entry.getKey().strip().toUpperCase(Locale.ROOT), canonical(entry.getValue()));
        }
        return normalized;
    }

    private static Map<String, String> keyRoleValues(RelationAssertion assertion, Map<String, String> requested) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String role : requested.keySet()) {
            AssertionParticipant single = singleParticipant(assertion, role);
            if (single == null) {
                return null;
            }
            values.put(role, canonical(single.entityId()));
        }
        return values;
    }

    private static AssertionParticipant singleParticipant(RelationAssertion assertion, String role) {
        AssertionParticipant found = null;
        for (AssertionParticipant participant : assertion.participants()) {
            if (participant.role().equalsIgnoreCase(role)) {
                if (found != null) {
                    return null;
                }
                found = participant;
            }
        }
        return found;
    }

    private static boolean keyValuesMatch(Map<String, String> values, Map<String, String> requested) {
        for (Map.Entry<String, String> entry : requested.entrySet()) {
            if (entry.getValue() != null && !entry.getValue().equals(values.get(entry.getKey()))) {
                return false;
            }
        }
        return true;
    }

    private static String canonical(String value) {
        return value == null ? null : value.strip().toLowerCase(Locale.ROOT);
    }

    private static String placeholders(int count) {
        return String.join(", ", java.util.Collections.nCopies(count, "?"));
    }

    private static CursorKey decodeCursor(AssertionCursor cursor) {
        if (cursor == null || cursor.value() == null || cursor.value().isBlank()) {
            return null;
        }
        String value = cursor.value();
        int separator = value.indexOf(':');
        if (separator <= 0) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_INVALID_INTERVAL,
                "invalid assertion cursor: " + value
            );
        }
        try {
            return new CursorKey(Long.parseLong(value.substring(0, separator)), value.substring(separator + 1));
        } catch (NumberFormatException exception) {
            throw new TemporalValidationException(
                TemporalDiagnostics.TEMPORAL_INVALID_INTERVAL,
                "invalid assertion cursor: " + value
            );
        }
    }

    private static List<String> distinctIds(List<String> ids) {
        List<String> distinct = new ArrayList<>();
        for (String id : ids) {
            if (id != null && !id.isBlank() && !distinct.contains(id.strip())) {
                distinct.add(id.strip());
            }
        }
        return distinct;
    }

    private static String supersedeReason(RelationAssertion successor) {
        return successor.endReason() == null ? "CORRECTION" : successor.endReason().name();
    }

    private static String supersedeOpId(String nextAssertionId, String previousAssertionId) {
        return FactIdentity.sha256(previousAssertionId + "|" + nextAssertionId);
    }

    private static <T> T inTransaction(Connection connection, SqlSupplier<T> action) throws SQLException {
        if (!connection.getAutoCommit()) {
            return action.get();
        }
        connection.setAutoCommit(false);
        try {
            T result = action.get();
            connection.commit();
            return result;
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                connection.rollback();
            } catch (SQLException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            }
            throw failure;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private static RelationAssertion.Builder builder(ResultSet resultSet) throws SQLException {
        String attributes = resultSet.getString("attributes_json");
        return RelationAssertion.builder()
            .assertionId(resultSet.getString("assertion_id"))
            .factId(resultSet.getString("fact_id"))
            .versionNo(resultSet.getInt("version_no"))
            .idempotencyKey(resultSet.getString("idempotency_key"))
            .workspaceId(resultSet.getString("workspace_id"))
            .ontologyVersion(resultSet.getString("ontology_version"))
            .contractHash(resultSet.getString("contract_hash"))
            .relationType(resultSet.getString("relation_type"))
            .directionality(Directionality.valueOf(resultSet.getString("directionality")))
            .validFrom(MySqlTemporalCodec.instant(resultSet, "valid_from_ms"))
            .validTo(MySqlTemporalCodec.instant(resultSet, "valid_to_ms"))
            .timeKind(TimeKind.valueOf(resultSet.getString("time_kind")))
            .timePrecision(TimePrecision.valueOf(resultSet.getString("time_precision")))
            .timeZone(resultSet.getString("time_zone"))
            .timeUnknown(resultSet.getBoolean("time_unknown"))
            .validitySource(ValiditySource.valueOf(resultSet.getString("validity_source")))
            .documentValiditySnapshot(MySqlTemporalCodec.readSnapshot(
                resultSet.getString("source_document_validity_snapshot_json")
            ))
            .documentLifecycleEventId(resultSet.getString("document_lifecycle_event_id"))
            .sourceProvisionId(resultSet.getString("source_provision_id"))
            .provisionUnresolved(resultSet.getBoolean("provision_unresolved"))
            .recordedAt(MySqlTemporalCodec.instant(resultSet, "recorded_at_ms"))
            .supersededAt(MySqlTemporalCodec.instant(resultSet, "superseded_at_ms"))
            .retractedAt(MySqlTemporalCodec.instant(resultSet, "retracted_at_ms"))
            .status(AssertionStatus.valueOf(resultSet.getString("status")))
            .endReason(resultSet.getString("end_reason") == null
                ? null
                : EndReason.valueOf(resultSet.getString("end_reason")))
            .confidence(resultSet.getDouble("confidence"))
            .description(resultSet.getString("description"))
            .attributes(attributes == null ? Map.of() : MySqlJsonCodec.readObjectMap(attributes))
            .sourceDocumentId(resultSet.getString("source_document_id"))
            .sourceRevisionId(resultSet.getString("source_revision_id"))
            .sourceChunkId(resultSet.getString("source_chunk_id"))
            .projectionState(ProjectionState.valueOf(resultSet.getString("projection_state")))
            .projectedEdgeId(resultSet.getString("projected_edge_id"))
            .projectedAt(MySqlTemporalCodec.instant(resultSet, "projected_at_ms"));
    }

    private record CursorKey(long recordedAtMs, String assertionId) {
    }

    @FunctionalInterface
    private interface SqlSupplier<T> {
        T get() throws SQLException;
    }

    /**
     * Accumulates a {@code WHERE} clause, its bind values and the workspace used for child lookups.
     */
    private static final class Sql {

        private final StringBuilder clause = new StringBuilder();
        private final List<Object> params = new ArrayList<>();
        private final String workspaceId;

        private Sql(String workspaceId) {
            this.workspaceId = workspaceId;
        }

        private Sql(Sql source) {
            clause.append(source.clause);
            params.addAll(source.params);
            workspaceId = source.workspaceId;
        }

        private Sql and(String sql, Object... values) {
            if (!clause.isEmpty()) {
                clause.append(" AND ");
            }
            clause.append(sql);
            for (Object value : values) {
                params.add(value);
            }
            return this;
        }

        private String clause() {
            return clause.isEmpty() ? "1 = 1" : clause.toString();
        }

        private String workspaceId() {
            return workspaceId;
        }

        private void bind(PreparedStatement statement) throws SQLException {
            int index = 1;
            for (Object value : params) {
                if (value instanceof Instant instant) {
                    statement.setLong(index++, instant.toEpochMilli());
                } else if (value instanceof Long longValue) {
                    statement.setLong(index++, longValue);
                } else if (value instanceof Integer integer) {
                    statement.setInt(index++, integer);
                } else if (value == null) {
                    statement.setNull(index++, Types.VARCHAR);
                } else {
                    statement.setString(index++, String.valueOf(value));
                }
            }
        }
    }
}
