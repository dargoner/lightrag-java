package io.github.lightrag.storage.jdbc;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Portable JDBC write helpers. Upsert and insert-if-absent are implemented with a transaction-safe
 * update/insert flow instead of vendor SQL, so the same code works on MySQL, Oracle and OceanBase.
 */
public final class JdbcStatements {

    private JdbcStatements() {
    }

    public static int upsert(
        Connection connection,
        String table,
        List<String> keyColumns,
        List<String> updateColumns,
        Map<String, Object> values,
        JdbcDialect dialect
    ) throws SQLException {
        if (updateColumns.isEmpty()) {
            return insertIfAbsent(connection, table, values, dialect);
        }
        int updated = update(connection, table, keyColumns, updateColumns, values, dialect);
        if (updated > 0) {
            return updated;
        }
        try {
            insert(connection, table, values, dialect);
            return 1;
        } catch (SQLException exception) {
            if (!isDuplicateKey(exception)) {
                throw exception;
            }
            return update(connection, table, keyColumns, updateColumns, values, dialect);
        }
    }

    public static int insertIfAbsent(
        Connection connection,
        String table,
        Map<String, Object> values,
        JdbcDialect dialect
    ) throws SQLException {
        try {
            insert(connection, table, values, dialect);
            return 1;
        } catch (SQLException exception) {
            if (isDuplicateKey(exception)) {
                return 0;
            }
            throw exception;
        }
    }

    public static int incrementOrInsert(
        Connection connection,
        String table,
        List<String> keyColumns,
        List<String> counterColumns,
        Map<String, Object> keyValues,
        Map<String, Object> counterValues,
        JdbcDialect dialect
    ) throws SQLException {
        String sql = "UPDATE " + table + " SET "
            + String.join(", ", counterColumns.stream()
                .map(column -> column + " = " + column + " + ?")
                .toList())
            + " WHERE " + keyPredicate(keyColumns);
        int updated;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            int index = 1;
            for (String column : counterColumns) {
                bindValue(statement, index++, counterValues.get(column), dialect);
            }
            for (String column : keyColumns) {
                bindValue(statement, index, keyValues.get(column), dialect);
                index++;
            }
            updated = statement.executeUpdate();
        }
        if (updated > 0) {
            return updated;
        }
        Map<String, Object> inserted = new java.util.LinkedHashMap<>(keyValues);
        inserted.putAll(counterValues);
        try {
            insert(connection, table, inserted, dialect);
            return 1;
        } catch (SQLException exception) {
            if (!isDuplicateKey(exception)) {
                throw exception;
            }
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                int index = 1;
                for (String column : counterColumns) {
                    bindValue(statement, index++, counterValues.get(column), dialect);
                }
                for (String column : keyColumns) {
                    bindValue(statement, index, keyValues.get(column), dialect);
                    index++;
                }
                return statement.executeUpdate();
            }
        }
    }

    public static void insert(
        Connection connection,
        String table,
        Map<String, Object> values,
        JdbcDialect dialect
    ) throws SQLException {
        List<String> columns = new ArrayList<>(values.keySet());
        String sql = "INSERT INTO " + table + " (" + String.join(", ", columns) + ") VALUES ("
            + String.join(", ", java.util.Collections.nCopies(columns.size(), "?")) + ")";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            int index = 1;
            for (String column : columns) {
                bindValue(statement, index++, values.get(column), dialect);
            }
            statement.executeUpdate();
        }
    }

    private static int update(
        Connection connection,
        String table,
        List<String> keyColumns,
        List<String> updateColumns,
        Map<String, Object> values,
        JdbcDialect dialect
    ) throws SQLException {
        String sql = "UPDATE " + table + " SET "
            + String.join(", ", updateColumns.stream().map(column -> column + " = ?").toList())
            + " WHERE " + keyPredicate(keyColumns);
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            int index = 1;
            for (String column : updateColumns) {
                bindValue(statement, index++, values.get(column), dialect);
            }
            for (String column : keyColumns) {
                bindValue(statement, index++, values.get(column), dialect);
            }
            return statement.executeUpdate();
        }
    }

    private static String keyPredicate(List<String> keyColumns) {
        return String.join(" AND ", keyColumns.stream().map(column -> column + " = ?").toList());
    }

    public static void bindValue(
        PreparedStatement statement,
        int index,
        Object value,
        JdbcDialect dialect
    ) throws SQLException {
        if (value == null) {
            statement.setObject(index, null);
        } else if (value instanceof String text) {
            dialect.bindString(statement, index, text);
        } else if (value instanceof Long longValue) {
            statement.setLong(index, longValue);
        } else if (value instanceof Integer intValue) {
            statement.setInt(index, intValue);
        } else if (value instanceof Double doubleValue) {
            statement.setDouble(index, doubleValue);
        } else if (value instanceof Boolean booleanValue) {
            dialect.bindBoolean(statement, index, booleanValue);
        } else if (value instanceof java.sql.Timestamp timestamp) {
            statement.setTimestamp(index, timestamp);
        } else if (value instanceof byte[] bytes) {
            statement.setBytes(index, bytes);
        } else {
            statement.setObject(index, value);
        }
    }

    public static boolean isDuplicateKey(SQLException exception) {
        SQLException current = exception;
        while (current != null) {
            if (current instanceof SQLIntegrityConstraintViolationException) {
                return true;
            }
            String state = current.getSQLState();
            int code = current.getErrorCode();
            if ((state != null && state.startsWith("23"))
                || code == 1062
                || code == 23505
                || code == 1) {
                return true;
            }
            current = current.getNextException();
        }
        return false;
    }
}
