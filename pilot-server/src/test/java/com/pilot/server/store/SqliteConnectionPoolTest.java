// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.server.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SqliteConnectionPoolTest {
    @Test
    void rejectsBlankUrlAndNonPositivePoolSize() {
        assertThrows(IllegalArgumentException.class, () -> new SqliteConnectionPool("  ", 2));
        assertThrows(IllegalArgumentException.class, () -> new SqliteConnectionPool("jdbc:sqlite::memory:", 0));
    }

    @Test
    void reusesConnectionSupportsObjectMethodsAndRejectsBorrowAfterClose(@TempDir Path tempDir) throws Exception {
        Path dbFile = tempDir.resolve("pooled.db");
        SqliteConnectionPool pool = new SqliteConnectionPool("jdbc:sqlite:" + dbFile, 1);
        Connection first = pool.borrowConnection();
        assertEquals(1, readForeignKeysPragma(first));
        first.close();
        assertTrue(first.isClosed());
        assertTrue(first.toString().contains("closed=true"));
        assertNotEquals(first, new Object());
        assertThrows(SQLException.class, first::createStatement);
        pool.close();
        assertThrows(SQLException.class, pool::borrowConnection);
    }

    @Test
    void rollsBackDirtyTransactionInsteadOfCommittingOnClose(@TempDir Path tempDir) throws Exception {
        Path dbFile = tempDir.resolve("dirty.db");
        try (SqliteConnectionPool pool = new SqliteConnectionPool("jdbc:sqlite:" + dbFile, 2)) {
            createSampleTable(pool);
            try (Connection dirty = pool.borrowConnection()) {
                dirty.setAutoCommit(false);
                executeStatement(dirty, "INSERT INTO items(name) VALUES ('uncommitted')");
            }
            assertEquals(0, countSampleRows(pool));
            pool.drainIdleConnections();
        }
    }

    private static void createSampleTable(SqliteConnectionPool pool) throws SQLException {
        try (Connection connection = pool.borrowConnection()) {
            executeStatement(connection, "CREATE TABLE items (name TEXT NOT NULL)");
        }
    }

    private static void executeStatement(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static int countSampleRows(SqliteConnectionPool pool) throws SQLException {
        try (Connection connection = pool.borrowConnection(); Statement statement = connection.createStatement();
            ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM items")) {
            return rows.next() ? rows.getInt(1) : -1;
        }
    }

    private static int readForeignKeysPragma(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
            ResultSet rows = statement.executeQuery("PRAGMA foreign_keys")) {
            return rows.next() ? rows.getInt(1) : -1;
        }
    }
}
