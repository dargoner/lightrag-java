package io.github.lightrag.storage.mysql;

import io.github.lightrag.exception.StorageException;
import io.github.lightrag.storage.jdbc.JdbcDialect;
import io.github.lightrag.storage.jdbc.JdbcStatements;
import io.github.lightrag.storage.jdbc.SqlStorageConfig;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;

final class MySqlNamedLockManager {
    private static final int DEFAULT_TIMEOUT_SECONDS = 30;

    private final DataSource dataSource;
    private final SqlStorageConfig config;
    private final JdbcDialect dialect;
    private final String lockName;
    private final String lockTable;

    MySqlNamedLockManager(DataSource dataSource, SqlStorageConfig config) {
        this(dataSource, config, "default");
    }

    MySqlNamedLockManager(DataSource dataSource, SqlStorageConfig config, String workspaceId) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.config = Objects.requireNonNull(config, "config");
        this.dialect = config.dialect();
        this.lockTable = config.qualifiedTableName("storage_lock");
        this.lockName = deriveLockName(config.tablePrefix() + ":" + Objects.requireNonNull(workspaceId, "workspaceId"));
    }

    void withExclusiveLock(Runnable runnable) {
        withExclusiveLock(() -> {
            runnable.run();
            return null;
        });
    }

    <T> T withExclusiveLock(RuntimeSupplier<T> supplier) {
        Objects.requireNonNull(supplier, "supplier");
        if (dialect == JdbcDialect.ORACLE) {
            return withOracleExclusiveLock(supplier);
        }
        try (var connection = dataSource.getConnection()) {
            acquire(connection);
            Throwable primaryFailure = null;
            try {
                return supplier.get();
            } catch (RuntimeException | Error failure) {
                primaryFailure = failure;
                throw failure;
            } finally {
                release(connection, primaryFailure);
            }
        } catch (SQLException exception) {
            throw new StorageException("Failed to coordinate SQL named lock", exception);
        }
    }

    <T> T withSharedLock(RuntimeSupplier<T> supplier) {
        return withExclusiveLock(supplier);
    }

    private void acquire(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT GET_LOCK(?, ?)")) {
            statement.setString(1, lockName);
            statement.setInt(2, DEFAULT_TIMEOUT_SECONDS);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next() || resultSet.getInt(1) != 1) {
                    throw new StorageException("Timed out acquiring SQL named lock: " + lockName);
                }
            }
        }
    }

    private void release(Connection connection, Throwable primaryFailure) {
        try (PreparedStatement statement = connection.prepareStatement("SELECT RELEASE_LOCK(?)")) {
            statement.setString(1, lockName);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next() || resultSet.getObject(1) == null || resultSet.getInt(1) != 1) {
                    throw new StorageException("SQL named lock was not held during release");
                }
            }
        } catch (SQLException | StorageException exception) {
            if (primaryFailure != null) {
                primaryFailure.addSuppressed(exception);
                return;
            }
            throw new StorageException("Failed to release SQL named lock", exception);
        }
    }

    private <T> T withOracleExclusiveLock(RuntimeSupplier<T> supplier) {
        try (var connection = dataSource.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            Throwable primaryFailure = null;
            try {
                acquireOracle(connection);
                return supplier.get();
            } catch (RuntimeException | Error failure) {
                primaryFailure = failure;
                throw failure;
            } catch (SQLException exception) {
                primaryFailure = exception;
                throw new StorageException("Failed to coordinate Oracle named lock", exception);
            } finally {
                releaseOracle(connection, primaryFailure);
                try {
                    if (connection.getAutoCommit() != originalAutoCommit) {
                        connection.setAutoCommit(originalAutoCommit);
                    }
                } catch (SQLException exception) {
                    if (primaryFailure != null) {
                        primaryFailure.addSuppressed(exception);
                    } else {
                        throw new StorageException("Failed to restore Oracle lock connection state", exception);
                    }
                }
            }
        } catch (SQLException exception) {
            throw new StorageException("Failed to coordinate Oracle named lock", exception);
        }
    }

    private void acquireOracle(Connection connection) throws SQLException {
        JdbcStatements.insertIfAbsent(
            connection,
            lockTable,
            Map.of("lock_name", lockName),
            dialect
        );
        String sql = "SELECT lock_name FROM " + lockTable + " WHERE lock_name = ?"
            + dialect.selectForUpdateWaitClause(DEFAULT_TIMEOUT_SECONDS);
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, lockName);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new StorageException("Timed out acquiring Oracle named lock: " + lockName);
                }
            }
        }
    }

    private void releaseOracle(Connection connection, Throwable primaryFailure) {
        try {
            if (primaryFailure != null) {
                connection.rollback();
            } else {
                connection.commit();
            }
        } catch (SQLException exception) {
            if (primaryFailure != null) {
                primaryFailure.addSuppressed(exception);
            } else {
                throw new StorageException("Failed to release Oracle named lock", exception);
            }
        }
    }

    private static String deriveLockName(String namespace) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(namespace.getBytes(StandardCharsets.UTF_8));
            return "lightrag:" + HexFormat.of().formatHex(digest).substring(0, 55);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 digest is unavailable", exception);
        }
    }

    @FunctionalInterface
    interface RuntimeSupplier<T> {
        T get();
    }
}
