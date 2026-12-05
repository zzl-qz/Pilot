package com.pilot.server.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SqliteStoreMigrationTest {
    @TempDir
    Path dir;

    @Test
    void initializesCompleteSchemaAndIndexesDirectly() throws Exception {
        Path db = dir.resolve("pilot.db");
        SqliteStore store = new SqliteStore(db);

        try (Connection connection = store.open(); Statement statement = connection.createStatement()) {
            List<String> sessionCols = columnNames(statement, "sessions");
            assertTrue(sessionCols.containsAll(List.of("project_id", "is_blank", "archived", "parent_session_id",
                "history_revision", "updated_at", "pinned", "unread", "title_manual")), sessionCols.toString());

            List<String> messageCols = columnNames(statement, "conversation_messages");
            assertTrue(messageCols.containsAll(List.of("attachments", "image_positions", "reasoning_content")),
                messageCols.toString());

            List<String> planCols = columnNames(statement, "plan_items");
            assertTrue(planCols.contains("note"), planCols.toString());

            List<String> indexes = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery("PRAGMA index_list(sessions)")) {
                while (rows.next()) {
                    indexes.add(rows.getString("name"));
                }
            }
            assertTrue(indexes.containsAll(List.of("idx_sessions_project", "idx_sessions_parent",
                "idx_sessions_activity", "idx_sessions_project_activity")), indexes.toString());
        }
    }

    @Test
    void addsBlockIdToLegacyBookmarkTable() throws Exception {
        Path db = dir.resolve("legacy-bookmarks.db");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db);
            Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE message_bookmarks (session_id TEXT NOT NULL, sequence INTEGER NOT NULL, "
                + "title TEXT NOT NULL, preview TEXT NOT NULL, created_at TEXT NOT NULL, PRIMARY KEY(session_id,sequence))");
        }

        SqliteStore store = new SqliteStore(db);

        try (Connection connection = store.open(); Statement statement = connection.createStatement()) {
            assertTrue(columnNames(statement, "message_bookmarks").contains("block_id"));
        }
    }

    @Test
    void appliesConnectionPragmasAndIgnoresMalformedJsonInSearchTrigger() throws Exception {
        Path db = dir.resolve("connection-pragmas.db");
        SqliteStore store = new SqliteStore(db);
        try (Connection connection = store.open(); Statement statement = connection.createStatement()) {
            try (ResultSet rows = statement.executeQuery("PRAGMA foreign_keys")) {
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1));
            }
            try (ResultSet rows = statement.executeQuery("PRAGMA synchronous")) {
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1));
            }
            try (ResultSet rows = statement.executeQuery("PRAGMA temp_store")) {
                assertTrue(rows.next());
                assertEquals(2, rows.getInt(1));
            }
            statement.execute("INSERT INTO events(session_id,sequence,run_id,type,payload,created_at) "
                + "VALUES('s1',1,'run_1','run.started','not-json','2026-01-01T00:00:00.000000000Z')");
            try (ResultSet rows = statement.executeQuery("SELECT count(*) FROM message_search")) {
                assertTrue(rows.next());
                assertEquals(0, rows.getInt(1));
            }
        }
    }

    private static List<String> columnNames(Statement statement, String table) throws Exception {
        List<String> columns = new ArrayList<>();
        try (ResultSet rows = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rows.next()) {
                columns.add(rows.getString("name"));
            }
        }
        return columns;
    }
}
