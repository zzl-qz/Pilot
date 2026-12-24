package com.pilot.server.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 基于 PRAGMA user_version 的 SQLite 有序幂等迁移器
 */
@Slf4j
final class SqliteSchemaMigrator {

    static final int CURRENT_VERSION = 6; // 当前程序已知的最新 SQLite schema 版本

    @FunctionalInterface
    private interface MigrationStep {
        void apply(Statement statement) throws SQLException;
    }

    @Getter
    private static class Migration {

        private final int version; // 目标 schema 版本号
        private final String description; // 迁移步骤标识，用于日志追踪
        private final MigrationStep step; // 迁移 SQL 执行体

        private Migration(int version, String description, MigrationStep step) {
            this.version = version;
            this.description = description;
            this.step = step;
        }
    }

    private static final List<Migration> MIGRATIONS = List.of(
        new Migration(1, "legacy-bookmarks-block-id",
            statement -> ensureColumn(statement, "message_bookmarks", "block_id", "TEXT")),
        new Migration(2, "events-assistant-block-partial-index",
            statement -> statement.execute("CREATE INDEX IF NOT EXISTS idx_events_session_block "
                + "ON events(session_id, json_extract(payload, '$.blockId')) "
                + "WHERE type = 'assistant.block' AND json_valid(payload) = 1")),
        new Migration(3, "plan-items-verification",
            statement -> ensureColumn(statement, "plan_items", "verification", "TEXT NOT NULL DEFAULT ''")),
        new Migration(4, "project-security-preset-and-session-lineage", statement -> {
            ensureColumn(statement, "projects", "permission_mode", "TEXT");
            ensureColumn(statement, "projects", "sandbox_enabled", "INTEGER");
            ensureColumn(statement, "sessions", "forked_from_session_id", "TEXT");
            ensureColumn(statement, "sessions", "forked_at_sequence", "INTEGER NOT NULL DEFAULT 0");
            ensureColumn(statement, "sessions", "forked_from_title", "TEXT");
            ensureColumn(statement, "sessions", "scratch", "INTEGER NOT NULL DEFAULT 0");
        }),
        new Migration(5, "projects-sandbox-mode", statement -> {
            ensureColumn(statement, "projects", "sandbox_mode", "TEXT");
            // 旧布尔迁移成模式：1=工作区可写，0=完全访问；新写入两端保持一致
            statement.execute("UPDATE projects SET sandbox_mode = CASE "
                + "WHEN sandbox_enabled = 1 THEN 'WORKSPACE_WRITE' "
                + "WHEN sandbox_enabled = 0 THEN 'DANGER_FULL_ACCESS' ELSE NULL END " + "WHERE sandbox_mode IS NULL");
        }),
        new Migration(6, "tool-observation-chunked-flag", statement -> {
            // 分片观察与合法空串观察不能靠 result 是否为空区分，改用独立标记列
            ensureColumn(statement, "tool_observations", "chunked", "INTEGER NOT NULL DEFAULT 0");
        }));

    private SqliteSchemaMigrator() {
    }

    /** 读取当前数据库的 PRAGMA user_version */
    static int readUserVersion(Statement statement) throws SQLException {
        try (ResultSet rows = statement.executeQuery("PRAGMA user_version")) {
            return rows.next() ? rows.getInt(1) : 0;
        }
    }

    /** 按 PRAGMA user_version 顺序幂等推进迁移，每一步在显式事务内提交并推进版本号 */
    static void applyMigrations(Statement statement) throws SQLException {
        int current = readUserVersion(statement);
        if (current > CURRENT_VERSION) {
            log.warn("SQLite schema 版本 {} 高于当前程序已知版本 {}，跳过向下迁移", current, CURRENT_VERSION);
            return;
        }

        for (Migration migration : MIGRATIONS) {
            if (migration.getVersion() <= current) continue;
            applySingleMigration(statement, migration);
            current = migration.getVersion();
        }
    }

    /** 一次迁移和它对应的版本号一起提交，中途失败下次仍从原版本开始。 */
    private static void applySingleMigration(Statement statement, Migration migration) throws SQLException {
        statement.execute("BEGIN IMMEDIATE");
        try {
            migration.getStep().apply(statement);
            statement.execute("PRAGMA user_version = " + migration.getVersion());
            statement.execute("COMMIT");
            log.debug("已应用 SQLite 迁移 v{} ({})", migration.getVersion(), migration.getDescription());
        } catch (SQLException | RuntimeException failure) {
            rollbackQuietly(statement, failure);
            throw failure;
        }
    }

    private static void rollbackQuietly(Statement statement, Throwable failure) {
        try {
            statement.execute("ROLLBACK");
        } catch (SQLException rollback) {
            failure.addSuppressed(rollback);
        }
    }

    /** 旧库的 CREATE TABLE IF NOT EXISTS 不会补列；供迁移步骤按需补列 */
    private static void ensureColumn(Statement statement, String table, String column, String type) throws SQLException {
        try (ResultSet columns = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
            if (containsColumn(columns, column)) return;
        }
        statement.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
    }

    private static boolean containsColumn(ResultSet columns, String column) throws SQLException {
        while (columns.next()) {
            if (column.equalsIgnoreCase(columns.getString("name"))) return true;
        }
        return false;
    }
}
