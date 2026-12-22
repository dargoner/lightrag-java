package io.github.lightrag.storage.jdbc;

import javax.sql.DataSource;
import java.io.StringReader;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Locale;

public enum JdbcDialect {

    MYSQL {
        @Override
        public String quoteIdentifier(String identifier) {
            return "`" + identifier + "`";
        }

        @Override
        public int maxIdentifierLength() {
            return 64;
        }

        @Override
        public void bindBoolean(PreparedStatement statement, int index, boolean value)
            throws SQLException {
            statement.setBoolean(index, value);
        }

        @Override
        public boolean readBoolean(ResultSet resultSet, String column) throws SQLException {
            return resultSet.getBoolean(column);
        }

        @Override
        public String booleanLiteral(boolean value) {
            return value ? "TRUE" : "FALSE";
        }

        @Override
        public String limitClause(int limit) {
            return " LIMIT " + limit;
        }
    },

    ORACLE {
        @Override
        public String quoteIdentifier(String identifier) {
            return identifier;
        }

        @Override
        public int maxIdentifierLength() {
            return 128;
        }

        @Override
        public void bindBoolean(PreparedStatement statement, int index, boolean value)
            throws SQLException {
            statement.setInt(index, value ? 1 : 0);
        }

        @Override
        public boolean readBoolean(ResultSet resultSet, String column) throws SQLException {
            int value = resultSet.getInt(column);
            return !resultSet.wasNull() && value != 0;
        }

        @Override
        public String booleanLiteral(boolean value) {
            return value ? "1" : "0";
        }

        @Override
        public String limitClause(int limit) {
            return " FETCH FIRST " + limit + " ROWS ONLY";
        }

        @Override
        public boolean supportsLimitWithForUpdate() {
            return false;
        }

        @Override
        public String selectForUpdateWaitClause(int seconds) {
            return " FOR UPDATE WAIT " + seconds;
        }

        @Override
        public void bindString(PreparedStatement statement, int index, String value)
            throws SQLException {
            if (value == null) {
                statement.setNull(index, Types.VARCHAR);
            } else if (value.length() > 4000) {
                statement.setCharacterStream(
                    index, new SurrogateBoundarySafeReader(new StringReader(value)), value.length());
            } else {
                statement.setString(index, value);
            }
        }
    };

    public abstract String quoteIdentifier(String identifier);

    public abstract int maxIdentifierLength();

    public abstract void bindBoolean(PreparedStatement statement, int index, boolean value)
        throws SQLException;

    public abstract boolean readBoolean(ResultSet resultSet, String column) throws SQLException;

    public boolean readBoolean(ResultSet resultSet, int columnIndex) throws SQLException {
        int value = resultSet.getInt(columnIndex);
        return !resultSet.wasNull() && value != 0;
    }

    public abstract String booleanLiteral(boolean value);

    public abstract String limitClause(int limit);

    public boolean supportsLimitWithForUpdate() {
        return true;
    }

    public void bindString(PreparedStatement statement, int index, String value)
        throws SQLException {
        statement.setString(index, value);
    }

    public String selectForUpdateSkipLockedClause() {
        return " FOR UPDATE SKIP LOCKED";
    }

    public String selectForUpdateWaitClause(int seconds) {
        return " FOR UPDATE";
    }

    public static JdbcDialect detect(DataSource dataSource) {
        try (Connection connection = dataSource.getConnection()) {
            DatabaseMetaData metaData = connection.getMetaData();
            return fromProductName(metaData.getDatabaseProductName());
        } catch (SQLException exception) {
            throw new IllegalStateException("Cannot detect JDBC database dialect", exception);
        }
    }

    public static JdbcDialect fromProductName(String productName) {
        String normalized = productName == null ? "" : productName.toLowerCase(Locale.ROOT);
        if (normalized.contains("mysql") || normalized.contains("mariadb")) {
            return MYSQL;
        }
        if (normalized.contains("oracle") || normalized.contains("oceanbase")) {
            return ORACLE;
        }
        throw new IllegalStateException("Unsupported JDBC database product: " + productName);
    }
}
