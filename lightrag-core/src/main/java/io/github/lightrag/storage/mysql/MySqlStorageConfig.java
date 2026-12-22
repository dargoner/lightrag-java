package io.github.lightrag.storage.mysql;

import io.github.lightrag.storage.SqlIdentifiers;
import io.github.lightrag.storage.jdbc.JdbcDialect;
import io.github.lightrag.storage.jdbc.SqlStorageConfig;
import java.util.Objects;
import java.util.regex.Pattern;

public record MySqlStorageConfig(
    String jdbcUrl,
    String username,
    String password,
    String tablePrefix
) implements SqlStorageConfig {
    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final int MAX_IDENTIFIER_LENGTH = 64;

    public MySqlStorageConfig {
        jdbcUrl = requireNonBlank(jdbcUrl, "jdbcUrl");
        username = requireNonBlank(username, "username");
        password = Objects.requireNonNull(password, "password");
        tablePrefix = validatePrefix(tablePrefix);
    }

    @Override
    public JdbcDialect dialect() {
        return JdbcDialect.MYSQL;
    }

    @Override
    public String qualifiedTableName(String baseName) {
        return quoteIdentifier(tableName(baseName));
    }

    @Override
    public String tableName(String baseName) {
        String desired = tablePrefix + requireNonBlank(baseName, "baseName");
        return validateIdentifier(
            SqlIdentifiers.shorten(desired, MAX_IDENTIFIER_LENGTH),
            "table name");
    }

    /**
     * MySQL scopes CHECK constraint names to the schema, so each name must embed the table identity
     * and stay within the identifier limit.
     */
    @Override
    public String checkConstraintName(String baseName, String suffix) {
        String desired = "ck_" + tableName(baseName) + "_" + requireNonBlank(suffix, "suffix");
        return validateIdentifier(
            SqlIdentifiers.shorten(desired, MAX_IDENTIFIER_LENGTH),
            "constraint name");
    }

    private static String validatePrefix(String prefix) {
        Objects.requireNonNull(prefix, "tablePrefix");
        if (prefix.isEmpty()) {
            return prefix;
        }
        if (!IDENTIFIER_PATTERN.matcher(prefix).matches()) {
            throw new IllegalArgumentException("tablePrefix must be a valid identifier prefix");
        }
        return prefix;
    }

    private static String validateIdentifier(String value, String label) {
        var normalized = requireNonBlank(value, label);
        if (!IDENTIFIER_PATTERN.matcher(normalized).matches()) {
            throw new IllegalArgumentException(label + " must be a valid SQL identifier");
        }
        return normalized;
    }

    private static String requireNonBlank(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
        return value;
    }

    private static String quoteIdentifier(String identifier) {
        return "`" + identifier + "`";
    }
}
