package io.github.lightrag.storage.jdbc;

public interface SqlStorageConfig {

    String jdbcUrl();

    String username();

    String password();

    String tablePrefix();

    JdbcDialect dialect();

    String qualifiedTableName(String baseName);

    String tableName(String baseName);

    String checkConstraintName(String baseName, String suffix);

    default String indexName(String baseName, String suffix) {
        String desired = "idx_" + tableName(baseName) + "_" + suffix;
        String shortened = io.github.lightrag.storage.SqlIdentifiers.shorten(
            desired,
            dialect().maxIdentifierLength()
        );
        return shortened;
    }
}
