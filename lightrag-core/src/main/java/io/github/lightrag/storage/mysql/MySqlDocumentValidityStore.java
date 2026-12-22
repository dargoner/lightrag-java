package io.github.lightrag.storage.mysql;

import io.github.lightrag.storage.jdbc.JdbcDialect;
import io.github.lightrag.storage.jdbc.JdbcStatements;
import io.github.lightrag.storage.jdbc.SqlStorageConfig;

import io.github.lightrag.temporal.DocumentEventType;
import io.github.lightrag.temporal.DocumentLifecycleEvent;
import io.github.lightrag.temporal.DocumentProvisionValidity;
import io.github.lightrag.temporal.DocumentScope;
import io.github.lightrag.temporal.DocumentStatus;
import io.github.lightrag.temporal.DocumentStatusFilter;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.DocumentValidity;
import io.github.lightrag.temporal.DocumentValidityStore;
import io.github.lightrag.temporal.TemporalDiagnostics;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimeInterval;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.document.DocumentEndingEvents;
import io.github.lightrag.temporal.document.DocumentLifecycleReducer;
import io.github.lightrag.temporal.document.DocumentWindowResult;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * MySQL document validity store. The append-only lifecycle event stream is authoritative; the
 * materialized validity/provision rows are recomputed from events inside the same transaction.
 */
public final class MySqlDocumentValidityStore implements DocumentValidityStore {

    private static final int HARD_SCAN_CAP = 10_000;
    private static final int SCAN_BATCH = 500;

    private static final String VALIDITY_COLUMNS =
        "workspace_id, document_id, document_family_id, topic_key, document_type, title, issuer, "
            + "jurisdiction, document_number, version_label, published_at_ms, in_force_windows_json, "
            + "first_in_force_ms, last_in_force_ms, current_window_from_ms, current_window_to_ms, "
            + "time_precision, time_zone, validity_unknown, status, event_high_watermark, "
            + "supersedes_document_id, superseded_by_document_id, amends_document_ids_json, "
            + "source_chunk_id, updated_at_ms";

    private static final String EVENT_COLUMNS =
        "workspace_id, event_id, document_id, sequence, event_key, event_type, effective_at_ms, "
            + "effective_to_ms, recorded_at_ms, time_precision, source_document_id, target_provision_id, "
            + "override_document_window, corrects_event_id, corrections_json, reason, operator, "
            + "validity_unknown";

    private final MySqlJdbcConnectionAccess connectionAccess;
    private final String validityTable;
    private final String eventTable;
    private final String provisionTable;
    private final JdbcDialect dialect;

    public MySqlDocumentValidityStore(DataSource dataSource, SqlStorageConfig config) {
        this(MySqlJdbcConnectionAccess.forDataSource(dataSource), config);
    }

    MySqlDocumentValidityStore(MySqlJdbcConnectionAccess connectionAccess, SqlStorageConfig config) {
        this.connectionAccess = Objects.requireNonNull(connectionAccess, "connectionAccess");
        var storageConfig = Objects.requireNonNull(config, "config");
        this.validityTable = storageConfig.qualifiedTableName("document_validity");
        this.eventTable = storageConfig.qualifiedTableName("document_lifecycle_event");
        this.provisionTable = storageConfig.qualifiedTableName("document_provision_validity");
        this.dialect = storageConfig.dialect();
    }

    @Override
    public DocumentValidity upsert(DocumentValidity validity) {
        var value = Objects.requireNonNull(validity, "validity");
        return connectionAccess.withConnection(connection -> inTransaction(
            connection,
            () -> upsertInTransaction(connection, value)
        ));
    }

    public DocumentValidity upsertMetadata(DocumentValidity metadata) {
        return upsert(metadata);
    }

    @Override
    public boolean insertIfAbsent(DocumentValidity validity) {
        var value = Objects.requireNonNull(validity, "validity");
        return connectionAccess.withConnection(connection -> JdbcStatements.insertIfAbsent(
            connection, validityTable, validityValues(value), dialect
        ) > 0);
    }

    @Override
    public boolean deleteAll(String workspaceId, String documentId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(documentId, "documentId");
        return connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            deleteByDocument(connection, provisionTable, workspaceId, documentId);
            deleteByDocument(connection, eventTable, workspaceId, documentId);
            return deleteByDocument(connection, validityTable, workspaceId, documentId) > 0;
        }));
    }

    private static int deleteByDocument(
        Connection connection, String table, String workspaceId, String documentId
    ) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "DELETE FROM " + table + " WHERE workspace_id = ? AND document_id = ?"
        )) {
            statement.setString(1, workspaceId);
            statement.setString(2, documentId);
            return statement.executeUpdate();
        }
    }

    @Override
    public Optional<DocumentValidity> find(String workspaceId, String documentId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(documentId, "documentId");
        return connectionAccess.withConnection(connection -> {
            DocumentValidity metadata = readValidity(connection, workspaceId, documentId);
            if (metadata == null) {
                return Optional.empty();
            }
            List<DocumentLifecycleEvent> events = loadEvents(connection, workspaceId, documentId);
            return Optional.of(view(metadata, events, null).validity());
        });
    }

    @Override
    public Optional<DocumentValidity> findAsOf(String workspaceId, String documentId, Instant knownAsOf) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(documentId, "documentId");
        return connectionAccess.withConnection(connection -> {
            DocumentValidity metadata = readValidity(connection, workspaceId, documentId);
            if (metadata == null) {
                return Optional.empty();
            }
            List<DocumentLifecycleEvent> events = loadEvents(connection, workspaceId, documentId);
            return Optional.of(view(metadata, events, knownAsOf).validity());
        });
    }

    @Override
    public DocumentPage findByWorkspace(
        String workspaceId,
        DocumentStatusFilter filter,
        Instant knownAsOf,
        String cursor,
        int limit
    ) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        DocumentStatusFilter effectiveFilter = filter == null ? DocumentStatusFilter.ANY : filter;
        Instant reference = knownAsOf == null ? Instant.now() : knownAsOf;
        return connectionAccess.withConnection(connection -> {
            Scan scan = scan(connection, workspaceId, cursor);
            List<DocumentValidity> matched = new ArrayList<>();
            for (Scanned document : scan.documents()) {
                View view = view(document.metadata(), document.events(), knownAsOf);
                boolean inForce = inForceAt(view, reference);
                boolean include = switch (effectiveFilter) {
                    case ANY -> true;
                    case IN_FORCE -> inForce;
                    case REPEALED -> !inForce && DocumentEndingEvents.hasEndingEvent(
                        document.events(), knownAsOf, reference, null, null
                    );
                };
                if (include) {
                    matched.add(view.validity());
                }
            }
            return page(matched, cursor, limit, scan);
        });
    }

    @Override
    public DocumentPage findInForceAt(
        String workspaceId,
        Set<DocumentType> types,
        Instant asOf,
        Instant knownAsOf,
        DocumentScope scope,
        String cursor,
        int limit
    ) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(asOf, "asOf");
        return connectionAccess.withConnection(connection -> {
            Scan scan = scan(connection, workspaceId, cursor);
            List<DocumentValidity> matched = new ArrayList<>();
            for (Scanned document : scan.documents()) {
                View view = view(document.metadata(), document.events(), knownAsOf);
                if (!matchesTypes(view.validity(), types) || !matchesScope(view.validity(), scope)) {
                    continue;
                }
                if (inForceAt(view, asOf)) {
                    matched.add(view.validity());
                }
            }
            return page(matched, cursor, limit, scan);
        });
    }

    @Override
    public DocumentPage findOverlapping(
        String workspaceId,
        Set<DocumentType> types,
        TimeInterval overlap,
        Instant knownAsOf,
        DocumentScope scope,
        String cursor,
        int limit
    ) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(overlap, "overlap");
        return connectionAccess.withConnection(connection -> {
            Scan scan = scan(connection, workspaceId, cursor);
            List<DocumentValidity> matched = new ArrayList<>();
            for (Scanned document : scan.documents()) {
                View view = view(document.metadata(), document.events(), knownAsOf);
                if (!matchesTypes(view.validity(), types) || !matchesScope(view.validity(), scope)) {
                    continue;
                }
                if (inForceOverlapping(view, overlap.from(), overlap.to())) {
                    matched.add(view.validity());
                }
            }
            return page(matched, cursor, limit, scan);
        });
    }

    @Override
    public DocumentPage findLatestInForce(
        String workspaceId,
        Set<DocumentType> types,
        Instant asOf,
        Instant knownAsOf,
        DocumentScope scope,
        int limit
    ) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(asOf, "asOf");
        if (scope == null || scope.isEmpty()) {
            throw new TemporalValidationException(
                TemporalDiagnostics.SCOPE_REQUIRED,
                "latest in force requires a non-empty document scope"
            );
        }
        return connectionAccess.withConnection(connection -> {
            Scan scan = scan(connection, workspaceId, null);
            Map<ScopeKey, List<View>> groups = new LinkedHashMap<>();
            for (Scanned document : scan.documents()) {
                View view = view(document.metadata(), document.events(), knownAsOf);
                if (!matchesTypes(view.validity(), types) || !scope.matches(view.validity())) {
                    continue;
                }
                if (!inForceAt(view, asOf)) {
                    continue;
                }
                DocumentValidity validity = view.validity();
                ScopeKey key = new ScopeKey(
                    validity.jurisdiction(), validity.issuer(), validity.documentType()
                );
                groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(view);
            }
            List<DocumentValidity> latest = new ArrayList<>();
            for (List<View> group : groups.values()) {
                Instant newest = null;
                for (View view : group) {
                    Instant start = containingWindowStart(view, asOf);
                    if (start != null && (newest == null || start.isAfter(newest))) {
                        newest = start;
                    }
                }
                if (newest == null) {
                    continue;
                }
                for (View view : group) {
                    if (newest.equals(containingWindowStart(view, asOf))) {
                        latest.add(view.validity());
                    }
                }
            }
            latest.sort(Comparator
                .comparing(DocumentValidity::jurisdiction, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(DocumentValidity::issuer, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(DocumentValidity::documentType)
                .thenComparing(DocumentValidity::documentId));
            int total = latest.size();
            boolean complete = scan.complete();
            if (limit > 0 && total > limit) {
                return new DocumentPage(
                    new ArrayList<>(latest.subList(0, limit)), null, true,
                    complete ? total : -1, complete
                );
            }
            return new DocumentPage(latest, null, !complete, complete ? total : -1, complete);
        });
    }

    @Override
    public List<DocumentProvisionValidity> provisions(String workspaceId, String documentId) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(documentId, "documentId");
        return connectionAccess.withConnection(connection -> {
            DocumentValidity metadata = readValidity(connection, workspaceId, documentId);
            if (metadata == null) {
                return List.of();
            }
            List<DocumentLifecycleEvent> events = loadEvents(connection, workspaceId, documentId);
            return view(metadata, events, null).provisions();
        });
    }

    @Override
    public List<DocumentProvisionValidity> provisionsAsOf(
        String workspaceId,
        String documentId,
        Instant knownAsOf
    ) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(documentId, "documentId");
        return connectionAccess.withConnection(connection -> {
            DocumentValidity metadata = readValidity(connection, workspaceId, documentId);
            if (metadata == null) {
                return List.of();
            }
            List<DocumentLifecycleEvent> events = loadEvents(connection, workspaceId, documentId);
            return view(metadata, events, knownAsOf).provisions();
        });
    }

    @Override
    public DocumentLifecycleEvent appendEvent(DocumentLifecycleEvent event) {
        var value = Objects.requireNonNull(event, "event");
        return connectionAccess.withConnection(connection -> inTransaction(
            connection,
            () -> appendInTransaction(connection, value)
        ));
    }

    @Override
    public List<DocumentLifecycleEvent> events(
        String workspaceId,
        String documentId,
        Instant knownAsOf,
        long cursorSequence,
        int limit
    ) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(documentId, "documentId");
        return connectionAccess.withConnection(connection -> {
            var sql = "SELECT " + EVENT_COLUMNS + " FROM " + eventTable
                + " WHERE workspace_id = ? AND document_id = ? AND sequence > ?";
            if (knownAsOf != null) {
                sql += " AND recorded_at_ms <= ?";
            }
            sql += " ORDER BY sequence ASC, recorded_at_ms ASC, event_id ASC";
            if (limit > 0) {
                sql += dialect.limitClause(limit);
            }
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, workspaceId);
                statement.setString(2, documentId);
                statement.setLong(3, cursorSequence);
                if (knownAsOf != null) {
                    MySqlTemporalCodec.setInstant(statement, 4, knownAsOf);
                }
                try (ResultSet resultSet = statement.executeQuery()) {
                    List<DocumentLifecycleEvent> result = new ArrayList<>();
                    while (resultSet.next()) {
                        result.add(readEvent(resultSet));
                    }
                    return List.copyOf(result);
                }
            }
        });
    }

    @Override
    public void replaceAll(
        String workspaceId,
        List<DocumentValidity> validities,
        List<DocumentLifecycleEvent> events,
        List<DocumentProvisionValidity> provisions
    ) {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(validities, "validities");
        Objects.requireNonNull(events, "events");
        connectionAccess.withConnection(connection -> inTransaction(connection, () -> {
            for (String table : List.of(provisionTable, eventTable, validityTable)) {
                try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM " + table + " WHERE workspace_id = ?"
                )) {
                    statement.setString(1, workspaceId);
                    statement.executeUpdate();
                }
            }
            for (DocumentValidity validity : validities) {
                if (!workspaceId.equals(validity.workspaceId())) {
                    throw new TemporalValidationException(
                        TemporalDiagnostics.DOCUMENT_VALIDITY_INCONSISTENT,
                        "document " + validity.documentId() + " belongs to workspace "
                            + validity.workspaceId() + " instead of " + workspaceId
                    );
                }
                writeValidity(connection, validity);
            }
            List<DocumentLifecycleEvent> ordered = new ArrayList<>(events);
            ordered.sort(Comparator
                .comparing(DocumentLifecycleEvent::documentId)
                .thenComparingLong(DocumentLifecycleEvent::sequence));
            for (DocumentLifecycleEvent event : ordered) {
                if (!workspaceId.equals(event.workspaceId())) {
                    throw new TemporalValidationException(
                        TemporalDiagnostics.DOCUMENT_VALIDITY_INCONSISTENT,
                        "event " + event.eventId() + " belongs to workspace "
                            + event.workspaceId() + " instead of " + workspaceId
                    );
                }
                insertEvent(connection, event);
            }
            // The event stream is authoritative: recompute materialized windows for documents
            // that carry events. Exported provision rows are derived and intentionally ignored.
            for (String documentId : new LinkedHashSet<>(ordered.stream()
                .map(DocumentLifecycleEvent::documentId).toList())) {
                List<DocumentLifecycleEvent> replayed = loadEvents(connection, workspaceId, documentId);
                DocumentValidity metadata = readValidity(connection, workspaceId, documentId);
                if (metadata == null) {
                    metadata = new DocumentValidity(
                        workspaceId, documentId, null, null, DocumentType.OTHER,
                        null, null, null, null, null, null, List.of(), TimePrecision.UNKNOWN, null,
                        false, DocumentStatus.UNKNOWN, 0L, null, null, List.of(), null
                    );
                }
                View view = view(metadata, replayed, null);
                writeValidity(connection, view.validity());
                replaceProvisions(connection, view.provisions());
            }
            return null;
        }));
    }

    private DocumentValidity upsertInTransaction(Connection connection, DocumentValidity validity)
        throws SQLException {
        List<DocumentLifecycleEvent> events = loadEvents(
            connection, validity.workspaceId(), validity.documentId()
        );
        if (events.isEmpty()) {
            writeValidity(connection, validity);
            deleteProvisions(connection, validity.workspaceId(), validity.documentId());
            return validity;
        }
        View view = view(validity, events, null);
        writeValidity(connection, view.validity());
        replaceProvisions(connection, view.provisions());
        return view.validity();
    }

    private DocumentLifecycleEvent appendInTransaction(Connection connection, DocumentLifecycleEvent event)
        throws SQLException {
        List<DocumentLifecycleEvent> existing = loadEvents(
            connection, event.workspaceId(), event.documentId()
        );
        DocumentLifecycleEvent duplicate = findDuplicate(existing, event);
        if (duplicate != null) {
            return duplicate;
        }
        if (event.eventType() == DocumentEventType.PUBLISH
            && event.targetProvisionId() == null
            && existing.stream().anyMatch(candidate ->
                candidate.eventType() == DocumentEventType.PUBLISH
                    && candidate.targetProvisionId() == null)) {
            throw new TemporalValidationException(
                TemporalDiagnostics.DUPLICATE_PUBLISH_BASELINE,
                "document already has a PUBLISH baseline: " + event.documentId()
            );
        }
        long maxSequence = existing.stream()
            .mapToLong(DocumentLifecycleEvent::sequence)
            .max()
            .orElse(-1L);
        DocumentLifecycleEvent stored = event.sequence() <= maxSequence
            ? withSequence(event, maxSequence + 1L)
            : event;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                insertEvent(connection, stored);
                break;
            } catch (SQLException duplicateKey) {
                if (!JdbcStatements.isDuplicateKey(duplicateKey)) {
                    throw duplicateKey;
                }
                DocumentLifecycleEvent winner = findDuplicate(
                    loadEvents(connection, event.workspaceId(), event.documentId()), event
                );
                if (winner != null) {
                    return winner;
                }
                if (attempt == 1) {
                    throw duplicateKey;
                }
                long latest = loadEvents(connection, event.workspaceId(), event.documentId()).stream()
                    .mapToLong(DocumentLifecycleEvent::sequence)
                    .max()
                    .orElse(-1L);
                stored = withSequence(event, latest + 1L);
            }
        }
        List<DocumentLifecycleEvent> replayed = loadEvents(
            connection, event.workspaceId(), event.documentId()
        );
        DocumentValidity metadata = readValidity(connection, event.workspaceId(), event.documentId());
        if (metadata == null) {
            metadata = new DocumentValidity(
                event.workspaceId(), event.documentId(), null, null, DocumentType.OTHER,
                null, null, null, null, null, null, List.of(), TimePrecision.UNKNOWN, null,
                false, DocumentStatus.UNKNOWN, 0L, null, null, List.of(), null
            );
        }
        View view = view(metadata, replayed, null);
        writeValidity(connection, view.validity());
        replaceProvisions(connection, view.provisions());
        return stored;
    }

    private void insertEvent(Connection connection, DocumentLifecycleEvent event) throws SQLException {
        var values = new LinkedHashMap<String, Object>();
        values.put("workspace_id", event.workspaceId());
        values.put("event_id", event.eventId());
        values.put("document_id", event.documentId());
        values.put("sequence", event.sequence());
        values.put("event_key", event.eventKey());
        values.put("event_type", event.eventType().name());
        values.put("effective_at_ms", MySqlTemporalCodec.millis(event.effectiveAt()));
        values.put("effective_to_ms", MySqlTemporalCodec.millis(event.effectiveTo()));
        values.put("recorded_at_ms", MySqlTemporalCodec.millis(event.recordedAt()));
        values.put("time_precision", event.precision().name());
        values.put("source_document_id", event.sourceDocumentId());
        values.put("target_provision_id", event.targetProvisionId());
        values.put("override_document_window", event.overrideDocumentWindow());
        values.put("corrects_event_id", event.correctsEventId());
        values.put("corrections_json", MySqlTemporalCodec.writeCorrections(event.corrections()));
        values.put("reason", event.reason());
        values.put("operator", event.operator());
        values.put("validity_unknown", event.validityUnknown());
        JdbcStatements.insert(connection, eventTable, values, dialect);
    }

    private void writeValidity(Connection connection, DocumentValidity validity) throws SQLException {
        var values = validityValues(validity);
        var updateColumns = values.keySet().stream()
            .filter(column -> !column.equals("workspace_id") && !column.equals("document_id"))
            .toList();
        JdbcStatements.upsert(
            connection,
            validityTable,
            List.of("workspace_id", "document_id"),
            updateColumns,
            values,
            dialect
        );
    }

    private Map<String, Object> validityValues(DocumentValidity validity) {
        List<TimeInterval> windows = validity.inForceWindows();
        Instant first = firstInForce(windows);
        Instant last = lastInForce(windows);
        TimeInterval current = currentWindow(windows, Instant.now());
        var values = new LinkedHashMap<String, Object>();
        values.put("workspace_id", validity.workspaceId());
        values.put("document_id", validity.documentId());
        values.put("document_family_id", validity.documentFamilyId());
        values.put("topic_key", validity.topicKey());
        values.put("document_type", validity.documentType().name());
        values.put("title", validity.title());
        values.put("issuer", validity.issuer());
        values.put("jurisdiction", validity.jurisdiction());
        values.put("document_number", validity.documentNumber());
        values.put("version_label", validity.versionLabel());
        values.put("published_at_ms", MySqlTemporalCodec.millis(validity.publishedAt()));
        values.put("in_force_windows_json", MySqlTemporalCodec.writeIntervals(windows));
        values.put("first_in_force_ms", MySqlTemporalCodec.millis(first));
        values.put("last_in_force_ms", MySqlTemporalCodec.millis(last));
        values.put("current_window_from_ms", MySqlTemporalCodec.millis(current == null ? null : current.from()));
        values.put("current_window_to_ms", MySqlTemporalCodec.millis(current == null ? null : current.to()));
        values.put("time_precision", validity.precision().name());
        values.put("time_zone", validity.timeZone());
        values.put("validity_unknown", validity.validityUnknown());
        values.put("status", validity.status().name());
        values.put("event_high_watermark", validity.eventHighWatermark());
        values.put("supersedes_document_id", validity.supersedesDocumentId());
        values.put("superseded_by_document_id", validity.supersededByDocumentId());
        values.put("amends_document_ids_json", validity.amendsDocumentIds().isEmpty()
            ? null : MySqlTemporalCodec.writeStringList(validity.amendsDocumentIds()));
        values.put("source_chunk_id", validity.sourceChunkId());
        values.put("updated_at_ms", MySqlTemporalCodec.millis(Instant.now()));
        return values;
    }

    private void replaceProvisions(Connection connection, List<DocumentProvisionValidity> provisions)
        throws SQLException {
        if (!provisions.isEmpty()) {
            deleteProvisions(connection, provisions.get(0).workspaceId(), provisions.get(0).documentId());
        }
        for (DocumentProvisionValidity provision : provisions) {
            var values = new LinkedHashMap<String, Object>();
            values.put("workspace_id", provision.workspaceId());
            values.put("document_id", provision.documentId());
            values.put("provision_id", provision.provisionId());
            values.put("provision_label", provision.provisionLabel());
            values.put("chunk_id", provision.chunkId());
            values.put("in_force_windows_json", MySqlTemporalCodec.writeIntervals(provision.inForceWindows()));
            values.put("first_in_force_ms", MySqlTemporalCodec.millis(firstInForce(provision.inForceWindows())));
            values.put("last_in_force_ms", MySqlTemporalCodec.millis(lastInForce(provision.inForceWindows())));
            values.put("time_precision", provision.precision().name());
            values.put("time_zone", provision.timeZone());
            values.put("validity_unknown", provision.validityUnknown());
            values.put("override_document_window", provision.overrideDocumentWindow());
            values.put("source_event_id", provision.sourceEventId());
            JdbcStatements.insert(connection, provisionTable, values, dialect);
        }
    }

    private void deleteProvisions(Connection connection, String workspaceId, String documentId)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "DELETE FROM " + provisionTable + " WHERE workspace_id = ? AND document_id = ?"
        )) {
            statement.setString(1, workspaceId);
            statement.setString(2, documentId);
            statement.executeUpdate();
        }
    }

    private Scan scan(Connection connection, String workspaceId, String cursor) throws SQLException {
        List<Scanned> documents = new ArrayList<>();
        String after = cursor == null || cursor.isBlank() ? null : cursor;
        boolean exhausted = false;
        String lastDocumentId = after;
        while (documents.size() < HARD_SCAN_CAP) {
            int batch = Math.min(SCAN_BATCH, HARD_SCAN_CAP - documents.size());
            List<DocumentValidity> metadataRows = loadValidityBatch(connection, workspaceId, after, batch);
            if (metadataRows.isEmpty()) {
                exhausted = true;
                break;
            }
            List<String> documentIds = metadataRows.stream().map(DocumentValidity::documentId).toList();
            Map<String, List<DocumentLifecycleEvent>> events = loadEvents(connection, workspaceId, documentIds);
            for (DocumentValidity metadata : metadataRows) {
                documents.add(new Scanned(
                    metadata,
                    events.getOrDefault(metadata.documentId(), List.of())
                ));
                lastDocumentId = metadata.documentId();
            }
            after = lastDocumentId;
            if (metadataRows.size() < batch) {
                exhausted = true;
                break;
            }
        }
        return new Scan(List.copyOf(documents), exhausted, lastDocumentId);
    }

    private List<DocumentValidity> loadValidityBatch(
        Connection connection,
        String workspaceId,
        String after,
        int limit
    ) throws SQLException {
        String sql = "SELECT " + VALIDITY_COLUMNS + " FROM " + validityTable
            + " WHERE workspace_id = ?"
            + (after == null ? "" : " AND document_id > ?")
            + " ORDER BY document_id ASC" + dialect.limitClause(limit);
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, workspaceId);
            if (after != null) {
                statement.setString(2, after);
            }
            try (ResultSet resultSet = statement.executeQuery()) {
                List<DocumentValidity> result = new ArrayList<>();
                while (resultSet.next()) {
                    result.add(readValidity(resultSet));
                }
                return result;
            }
        }
    }

    private DocumentValidity readValidity(Connection connection, String workspaceId, String documentId)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT " + VALIDITY_COLUMNS + " FROM " + validityTable
                + " WHERE workspace_id = ? AND document_id = ?"
        )) {
            statement.setString(1, workspaceId);
            statement.setString(2, documentId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? readValidity(resultSet) : null;
            }
        }
    }

    private DocumentValidity readValidity(ResultSet resultSet) throws SQLException {
        String precision = resultSet.getString("time_precision");
        return new DocumentValidity(
            resultSet.getString("workspace_id"),
            resultSet.getString("document_id"),
            resultSet.getString("document_family_id"),
            resultSet.getString("topic_key"),
            documentType(resultSet.getString("document_type")),
            resultSet.getString("title"),
            resultSet.getString("issuer"),
            resultSet.getString("jurisdiction"),
            resultSet.getString("document_number"),
            resultSet.getString("version_label"),
            MySqlTemporalCodec.instant(resultSet, "published_at_ms"),
            MySqlTemporalCodec.readIntervals(resultSet.getString("in_force_windows_json")),
            precision == null ? TimePrecision.UNKNOWN : TimePrecision.valueOf(precision),
            resultSet.getString("time_zone"),
            dialect.readBoolean(resultSet, "validity_unknown"),
            DocumentStatus.valueOf(resultSet.getString("status")),
            resultSet.getLong("event_high_watermark"),
            resultSet.getString("supersedes_document_id"),
            resultSet.getString("superseded_by_document_id"),
            MySqlTemporalCodec.readStringList(resultSet.getString("amends_document_ids_json")),
            resultSet.getString("source_chunk_id")
        );
    }

    private List<DocumentLifecycleEvent> loadEvents(
        Connection connection,
        String workspaceId,
        String documentId
    ) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT " + EVENT_COLUMNS + " FROM " + eventTable
                + " WHERE workspace_id = ? AND document_id = ? ORDER BY sequence ASC"
        )) {
            statement.setString(1, workspaceId);
            statement.setString(2, documentId);
            try (ResultSet resultSet = statement.executeQuery()) {
                List<DocumentLifecycleEvent> result = new ArrayList<>();
                while (resultSet.next()) {
                    result.add(readEvent(resultSet));
                }
                return List.copyOf(result);
            }
        }
    }

    private Map<String, List<DocumentLifecycleEvent>> loadEvents(
        Connection connection,
        String workspaceId,
        List<String> documentIds
    ) throws SQLException {
        Map<String, List<DocumentLifecycleEvent>> result = new LinkedHashMap<>();
        for (String documentId : documentIds) {
            result.put(documentId, new ArrayList<>());
        }
        if (documentIds.isEmpty()) {
            return result;
        }
        String placeholders = String.join(", ", java.util.Collections.nCopies(documentIds.size(), "?"));
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT " + EVENT_COLUMNS + " FROM " + eventTable
                + " WHERE workspace_id = ? AND document_id IN (" + placeholders + ")"
                + " ORDER BY document_id ASC, sequence ASC"
        )) {
            statement.setString(1, workspaceId);
            for (int index = 0; index < documentIds.size(); index++) {
                statement.setString(index + 2, documentIds.get(index));
            }
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    DocumentLifecycleEvent event = readEvent(resultSet);
                    result.computeIfAbsent(event.documentId(), ignored -> new ArrayList<>()).add(event);
                }
            }
        }
        return result;
    }

    private DocumentLifecycleEvent readEvent(ResultSet resultSet) throws SQLException {
        String precision = resultSet.getString("time_precision");
        return new DocumentLifecycleEvent(
            resultSet.getString("event_id"),
            resultSet.getString("workspace_id"),
            resultSet.getString("document_id"),
            resultSet.getLong("sequence"),
            resultSet.getString("event_key"),
            DocumentEventType.valueOf(resultSet.getString("event_type")),
            MySqlTemporalCodec.instant(resultSet, "effective_at_ms"),
            MySqlTemporalCodec.instant(resultSet, "effective_to_ms"),
            MySqlTemporalCodec.instant(resultSet, "recorded_at_ms"),
            precision == null ? TimePrecision.UNKNOWN : TimePrecision.valueOf(precision),
            resultSet.getString("source_document_id"),
            resultSet.getString("target_provision_id"),
            dialect.readBoolean(resultSet, "override_document_window"),
            resultSet.getString("corrects_event_id"),
            MySqlTemporalCodec.readCorrections(resultSet.getString("corrections_json")),
            dialect.readBoolean(resultSet, "validity_unknown"),
            resultSet.getString("reason"),
            resultSet.getString("operator")
        );
    }

    private static View view(
        DocumentValidity metadata,
        List<DocumentLifecycleEvent> events,
        Instant knownAsOf
    ) {
        if (events.isEmpty()) {
            return new View(metadata, List.of());
        }
        List<DocumentLifecycleEvent> visible = new ArrayList<>();
        for (DocumentLifecycleEvent event : events) {
            if (knownAsOf == null || !event.recordedAt().isAfter(knownAsOf)) {
                visible.add(event);
            }
        }
        DocumentWindowResult result = DocumentLifecycleReducer.reduce(visible, knownAsOf);
        TimePrecision precision = metadata.precision() != TimePrecision.UNKNOWN
            ? metadata.precision()
            : baselinePrecision(visible);
        long watermark = visible.stream()
            .mapToLong(DocumentLifecycleEvent::sequence)
            .max()
            .orElse(0L);
        DocumentValidity validity = new DocumentValidity(
            metadata.workspaceId(),
            metadata.documentId(),
            metadata.documentFamilyId(),
            metadata.topicKey(),
            metadata.documentType(),
            metadata.title(),
            metadata.issuer(),
            metadata.jurisdiction(),
            metadata.documentNumber(),
            metadata.versionLabel(),
            metadata.publishedAt(),
            result.windows(),
            precision,
            metadata.timeZone(),
            result.validityUnknown(),
            deriveStatus(visible, result.windows(), result.validityUnknown(), metadata),
            watermark,
            metadata.supersedesDocumentId(),
            metadata.supersededByDocumentId(),
            metadata.amendsDocumentIds(),
            metadata.sourceChunkId()
        );
        return new View(validity, buildProvisions(metadata, result));
    }

    private static List<DocumentProvisionValidity> buildProvisions(
        DocumentValidity metadata,
        DocumentWindowResult result
    ) {
        List<DocumentProvisionValidity> provisions = new ArrayList<>();
        for (Map.Entry<String, DocumentWindowResult.ProvisionWindow> entry : result.provisions().entrySet()) {
            DocumentWindowResult.ProvisionWindow provision = entry.getValue();
            provisions.add(new DocumentProvisionValidity(
                metadata.workspaceId(),
                metadata.documentId(),
                entry.getKey(),
                null,
                null,
                provision.windows(),
                provision.precision(),
                metadata.timeZone(),
                provision.validityUnknown(),
                provision.overrideDocumentWindow(),
                provision.sourceEventId()
            ));
        }
        provisions.sort(Comparator.comparing(DocumentProvisionValidity::provisionId));
        return List.copyOf(provisions);
    }

    private static DocumentStatus deriveStatus(
        List<DocumentLifecycleEvent> visible,
        List<TimeInterval> windows,
        boolean unknown,
        DocumentValidity metadata
    ) {
        DocumentLifecycleEvent last = null;
        for (DocumentLifecycleEvent event : visible) {
            if (!event.isDocumentScoped() || event.eventType() == DocumentEventType.CORRECT) {
                continue;
            }
            if (last == null
                || event.sequence() > last.sequence()
                || (event.sequence() == last.sequence() && event.recordedAt().isAfter(last.recordedAt()))) {
                last = event;
            }
        }
        if (last == null) {
            if (windows.isEmpty() && unknown) {
                return DocumentStatus.UNKNOWN;
            }
            return metadata.status();
        }
        return switch (last.eventType()) {
            case REPEAL -> DocumentStatus.REPEALED;
            case SUPERSEDE -> DocumentStatus.SUPERSEDED;
            case SUSPEND -> DocumentStatus.SUSPENDED;
            default -> windows.isEmpty()
                ? (unknown ? DocumentStatus.UNKNOWN : DocumentStatus.DRAFT)
                : DocumentStatus.EFFECTIVE;
        };
    }

    private static TimePrecision baselinePrecision(List<DocumentLifecycleEvent> visible) {
        DocumentLifecycleEvent baseline = null;
        for (DocumentLifecycleEvent event : visible) {
            if (event.eventType() == DocumentEventType.PUBLISH && event.targetProvisionId() == null
                && (baseline == null
                    || event.recordedAt().isBefore(baseline.recordedAt())
                    || (event.recordedAt().equals(baseline.recordedAt())
                        && event.sequence() < baseline.sequence()))) {
                baseline = event;
            }
        }
        return baseline == null ? TimePrecision.UNKNOWN : baseline.precision();
    }

    private static boolean matchesTypes(DocumentValidity validity, Set<DocumentType> types) {
        return types == null || types.isEmpty() || types.contains(validity.documentType());
    }

    private static boolean matchesScope(DocumentValidity validity, DocumentScope scope) {
        return scope == null || scope.matches(validity);
    }

    private static boolean inForceAt(View view, Instant instant) {
        if (view.validity().inForceAt(instant)) {
            return true;
        }
        for (DocumentProvisionValidity provision : view.provisions()) {
            if (provision.overrideDocumentWindow() && provision.inForceAt(instant)) {
                return true;
            }
        }
        return false;
    }

    private static boolean inForceOverlapping(View view, Instant from, Instant to) {
        if (view.validity().inForceOverlapping(from, to)) {
            return true;
        }
        Instant rangeTo = to == null ? Instant.MAX : to;
        for (DocumentProvisionValidity provision : view.provisions()) {
            if (!provision.overrideDocumentWindow()) {
                continue;
            }
            for (TimeInterval window : provision.inForceWindows()) {
                if (window.overlaps(from, rangeTo)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Instant containingWindowStart(View view, Instant asOf) {
        Instant start = null;
        for (TimeInterval window : view.validity().inForceWindows()) {
            if (window.contains(asOf) && (start == null || window.from().isAfter(start))) {
                start = window.from();
            }
        }
        for (DocumentProvisionValidity provision : view.provisions()) {
            if (!provision.overrideDocumentWindow()) {
                continue;
            }
            for (TimeInterval window : provision.inForceWindows()) {
                if (window.contains(asOf) && (start == null || window.from().isAfter(start))) {
                    start = window.from();
                }
            }
        }
        return start;
    }

    private static DocumentPage page(
        List<DocumentValidity> matched,
        String cursor,
        int limit,
        Scan scan
    ) {
        if (scan.complete()) {
            int total = matched.size();
            List<DocumentValidity> items = limit > 0 && total > limit
                ? new ArrayList<>(matched.subList(0, limit))
                : matched;
            boolean hasMore = items.size() < total;
            String nextCursor = hasMore && !items.isEmpty()
                ? items.get(items.size() - 1).documentId()
                : null;
            return new DocumentPage(items, nextCursor, hasMore, total, true);
        }
        List<DocumentValidity> items = limit > 0 && matched.size() > limit
            ? new ArrayList<>(matched.subList(0, limit))
            : matched;
        String nextCursor = items.size() >= limit && limit > 0 && !items.isEmpty()
            ? items.get(items.size() - 1).documentId()
            : scan.lastDocumentId();
        return new DocumentPage(items, nextCursor, true, -1, false);
    }

    private static DocumentLifecycleEvent findDuplicate(
        List<DocumentLifecycleEvent> existing,
        DocumentLifecycleEvent event
    ) {
        for (DocumentLifecycleEvent candidate : existing) {
            if (candidate.eventId().equals(event.eventId())
                || candidate.eventKey().equals(event.eventKey())) {
                return candidate;
            }
        }
        return null;
    }

    private static DocumentLifecycleEvent withSequence(DocumentLifecycleEvent event, long sequence) {
        return new DocumentLifecycleEvent(
            event.eventId(), event.workspaceId(), event.documentId(), sequence, event.eventKey(),
            event.eventType(), event.effectiveAt(), event.effectiveTo(), event.recordedAt(),
            event.precision(), event.sourceDocumentId(), event.targetProvisionId(),
            event.overrideDocumentWindow(), event.correctsEventId(), event.corrections(),
            event.validityUnknown(), event.reason(), event.operator()
        );
    }

    private static Instant firstInForce(List<TimeInterval> windows) {
        Instant first = null;
        for (TimeInterval window : windows) {
            if (first == null || window.from().isBefore(first)) {
                first = window.from();
            }
        }
        return first;
    }

    private static Instant lastInForce(List<TimeInterval> windows) {
        Instant last = null;
        for (TimeInterval window : windows) {
            if (window.to() == null) {
                return null;
            }
            if (last == null || window.to().isAfter(last)) {
                last = window.to();
            }
        }
        return last;
    }

    private static TimeInterval currentWindow(List<TimeInterval> windows, Instant now) {
        TimeInterval current = null;
        for (TimeInterval window : windows) {
            if (window.contains(now) && (current == null || window.from().isAfter(current.from()))) {
                current = window;
            }
        }
        return current;
    }

    private static DocumentType documentType(String value) {
        if (value == null || value.isBlank()) {
            return DocumentType.OTHER;
        }
        return DocumentType.valueOf(value);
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

    private record View(DocumentValidity validity, List<DocumentProvisionValidity> provisions) {
    }

    private record ScopeKey(String jurisdiction, String issuer, DocumentType documentType) {
    }

    private record Scanned(DocumentValidity metadata, List<DocumentLifecycleEvent> events) {
    }

    private record Scan(List<Scanned> documents, boolean complete, String lastDocumentId) {
    }

    @FunctionalInterface
    private interface SqlSupplier<T> {
        T get() throws SQLException;
    }
}
