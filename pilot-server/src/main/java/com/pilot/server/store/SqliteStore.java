package com.pilot.server.store;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;

/**
 * SQLite 连接与建表。
 *
 * <p>单用户本地应用，直接用 DriverManager 取连接、不引入连接池；
 * 通过 {@code busy_timeout} 与 WAL 降低并发写冲突。
 */
@Slf4j
public final class SqliteStore implements AutoCloseable {
    @FunctionalInterface
    public interface Binder {
        void bind(PreparedStatement statement) throws SQLException;
    }

    @FunctionalInterface
    public interface RowMapper<T> {
        T map(ResultSet rows) throws SQLException;
    }

    @FunctionalInterface
    public interface TransactionWork {
        void run(Connection connection) throws SQLException;
    }

    @FunctionalInterface
    public interface TransactionQuery<T> {
        T run(Connection connection) throws SQLException;
    }

    public static final String ACTIVE_CHECKPOINT_STATUSES = "'RUNNING', 'INTERRUPTED', 'PAUSED'";
    /** 当前 SQLite schema 版本，通过 {@code PRAGMA user_version} 持久化驱动有序迁移。 */
    public static final int SCHEMA_VERSION = 6;
    private static final int WRITE_RETRY_ATTEMPTS = 4;
    private static final long[] WRITE_RETRY_DELAYS_MS = {25L, 60L, 120L};
    private static final int QUARANTINE_MOVE_ATTEMPTS = 3;
    private static final long QUARANTINE_MOVE_DELAY_MS = 50L;
    private static final int SQLITE_MIN_HEADER_BYTES = 100;
    private static final byte[] SQLITE_MAGIC = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);
    private static final List<String> SIDECAR_SUFFIXES = List.of("-wal", "-shm", "-journal");
    private static final DateTimeFormatter CORRUPT_TIMESTAMP =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC);

    private static final Binder NO_BIND = statement -> {
    };

    private static final DateTimeFormatter INSTANT_FORMAT =
        new DateTimeFormatterBuilder().appendInstant(9).toFormatter();

    private static final String[] SCHEMA = {
        "CREATE TABLE IF NOT EXISTS automation_documents (kind TEXT NOT NULL, id TEXT NOT NULL, version INTEGER NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(kind,id))",
        "CREATE INDEX IF NOT EXISTS idx_automation_state ON automation_documents(kind, json_extract(payload,'$.state'))",
        "CREATE TABLE IF NOT EXISTS result_receipts (id TEXT PRIMARY KEY, revision TEXT NOT NULL, seen INTEGER NOT NULL DEFAULT 0, handled INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS scheduled_tasks (id TEXT PRIMARY KEY, version INTEGER NOT NULL, payload TEXT NOT NULL)",
        """
            CREATE TABLE IF NOT EXISTS queue_holds (
                session_id TEXT PRIMARY KEY,
                held INTEGER NOT NULL
            )""", """
            CREATE TABLE IF NOT EXISTS sessions (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                workspace TEXT,
                created_at TEXT NOT NULL,
                status TEXT NOT NULL,
                sequence INTEGER NOT NULL DEFAULT 0,
                project_id TEXT,
                is_blank INTEGER NOT NULL DEFAULT 0,
                archived INTEGER NOT NULL DEFAULT 0,
                parent_session_id TEXT,
                history_revision INTEGER NOT NULL DEFAULT 0,
                updated_at TEXT NOT NULL,
                pinned INTEGER NOT NULL DEFAULT 0,
                unread INTEGER NOT NULL DEFAULT 0,
                title_manual INTEGER NOT NULL DEFAULT 0,
                forked_from_session_id TEXT,
                forked_at_sequence INTEGER NOT NULL DEFAULT 0,
                forked_from_title TEXT,
                scratch INTEGER NOT NULL DEFAULT 0
            )""", """
            CREATE TABLE IF NOT EXISTS projects (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                base_commit TEXT,
                permission_mode TEXT,
                sandbox_enabled INTEGER
            )""", """
            CREATE TABLE IF NOT EXISTS project_folders (
                project_id TEXT NOT NULL,
                position INTEGER NOT NULL,
                path TEXT NOT NULL,
                PRIMARY KEY (project_id, position)
            )""", """
            CREATE TABLE IF NOT EXISTS events (
                session_id TEXT NOT NULL,
                sequence INTEGER NOT NULL,
                run_id TEXT NOT NULL,
                type TEXT NOT NULL,
                payload TEXT NOT NULL,
                created_at TEXT NOT NULL,
                PRIMARY KEY (session_id, sequence)
            )""", """
            CREATE TABLE IF NOT EXISTS assistant_blocks (
                session_id TEXT NOT NULL,
                run_id TEXT NOT NULL,
                block_id TEXT NOT NULL,
                sequence INTEGER NOT NULL,
                ordinal INTEGER NOT NULL,
                kind TEXT NOT NULL,
                phase TEXT,
                revision INTEGER NOT NULL,
                text TEXT NOT NULL,
                tool_json TEXT,
                settled INTEGER NOT NULL,
                updated_at TEXT NOT NULL,
                PRIMARY KEY (session_id, block_id)
            )""",
        "CREATE INDEX IF NOT EXISTS idx_assistant_blocks_run ON assistant_blocks(session_id, run_id, ordinal)",
        "CREATE INDEX IF NOT EXISTS idx_assistant_blocks_sequence ON assistant_blocks(session_id, sequence)", """
            CREATE TABLE IF NOT EXISTS runs (
                id TEXT PRIMARY KEY,
                session_id TEXT NOT NULL,
                status TEXT NOT NULL,
                started_at TEXT NOT NULL,
                finished_at TEXT
            )""", """
            CREATE TABLE IF NOT EXISTS settings (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )""", """
            CREATE TABLE IF NOT EXISTS conversation_messages (
                session_id TEXT NOT NULL,
                seq INTEGER NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                tool_calls TEXT,
                tool_call_id TEXT,
                attachments TEXT,
                image_positions TEXT,
                reasoning_content TEXT,
                created_at TEXT NOT NULL,
                PRIMARY KEY (session_id, seq)
            )""", """
            CREATE TABLE IF NOT EXISTS plan_items (
                session_id TEXT NOT NULL,
                ord INTEGER NOT NULL,
                step TEXT NOT NULL,
                status TEXT NOT NULL,
                note TEXT NOT NULL DEFAULT '',
                verification TEXT NOT NULL DEFAULT '',
                PRIMARY KEY (session_id, ord)
            )""", "CREATE INDEX IF NOT EXISTS idx_runs_session ON runs(session_id, status)",
        "CREATE INDEX IF NOT EXISTS idx_sessions_project ON sessions(project_id, created_at)",
        "CREATE INDEX IF NOT EXISTS idx_sessions_parent ON sessions(parent_session_id)",
        "CREATE INDEX IF NOT EXISTS idx_sessions_activity ON sessions(pinned DESC, updated_at DESC, id)",
        "CREATE INDEX IF NOT EXISTS idx_sessions_project_activity ON sessions(project_id, pinned DESC, updated_at DESC, id)",
        "CREATE TABLE IF NOT EXISTS queued_messages (session_id TEXT NOT NULL, position INTEGER NOT NULL, content TEXT NOT NULL, PRIMARY KEY (session_id, position))",
        // 可恢复调度状态：重启后靠它判断「做到哪一步、下一步做什么、谁持有租约」。
        // 事件与消息历史只记录发生过什么，不能替代这份最小接管状态。
        """
            CREATE TABLE IF NOT EXISTS run_checkpoints (
                run_id TEXT PRIMARY KEY,
                session_id TEXT NOT NULL,
                phase TEXT NOT NULL,
                step INTEGER NOT NULL DEFAULT 0,
                last_tool_call_id TEXT,
                last_successful_step TEXT,
                next_action TEXT,
                workspace TEXT,
                status TEXT NOT NULL,
                owner TEXT,
                lease_expires_at TEXT,
                heartbeat_at TEXT,
                updated_at TEXT NOT NULL,
                execution_mode TEXT NOT NULL DEFAULT 'act',
                skill TEXT,
                journal_group_id TEXT,
                deferred_tools TEXT NOT NULL DEFAULT '[]'
            )""", "CREATE INDEX IF NOT EXISTS idx_run_checkpoints_session ON run_checkpoints(session_id, status)",
        // 工具调用幂等账本：同一运行里参数相同的写文件调用只真正执行一次。
        """
            CREATE TABLE IF NOT EXISTS tool_call_journal (
                run_id TEXT NOT NULL,
                session_id TEXT NOT NULL,
                fingerprint TEXT NOT NULL,
                tool TEXT NOT NULL,
                result TEXT NOT NULL,
                changed_paths TEXT,
                checks TEXT,
                post_hash TEXT,
                created_at TEXT NOT NULL,
                PRIMARY KEY (run_id, fingerprint)
            )""", """
            CREATE TABLE IF NOT EXISTS tool_observations (
                run_id TEXT NOT NULL,
                session_id TEXT NOT NULL,
                call_id TEXT NOT NULL,
                fingerprint TEXT NOT NULL,
                tool TEXT NOT NULL,
                result TEXT NOT NULL,
                chunked INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL,
                PRIMARY KEY (run_id, call_id)
            )""",
        "CREATE INDEX IF NOT EXISTS idx_tool_observations_session ON tool_observations(session_id, created_at)",
        """
            CREATE TABLE IF NOT EXISTS tool_observation_chunks (
                run_id TEXT NOT NULL,
                call_id TEXT NOT NULL,
                session_id TEXT NOT NULL,
                seq INTEGER NOT NULL,
                content TEXT NOT NULL,
                PRIMARY KEY (run_id, call_id, seq)
            )""",
        "CREATE INDEX IF NOT EXISTS idx_tool_observation_chunks_session ON tool_observation_chunks(session_id)",
        "CREATE INDEX IF NOT EXISTS idx_events_result_time ON events(type, created_at DESC)",
        "CREATE INDEX IF NOT EXISTS idx_events_run_sequence ON events(run_id, sequence DESC)",
        "CREATE TABLE IF NOT EXISTS validation_pending (session_id TEXT PRIMARY KEY)",
        "CREATE TABLE IF NOT EXISTS history_commits (operation_id TEXT PRIMARY KEY, result TEXT NOT NULL)"};

    private final String url;
    private final Path path;
    private final SqliteConnectionPool connectionPool;
    private final ThreadLocal<Transaction> transaction = new ThreadLocal<>();

    private static final class Transaction {
        final Connection connection;
        boolean rollbackOnly;

        Transaction(Connection connection) {
            this.connection = connection;
        }
    }

    /** 同一线程、同一数据库的 repository 调用共享事务；内层不能提前提交或关闭连接。 */
    public <T> T transaction(Supplier<T> work) {
        Transaction current = transaction.get();
        if (current != null) {
            try {
                return work.get();
            } catch (RuntimeException | Error failure) {
                current.rollbackOnly = true;
                throw failure;
            }
        }
        RuntimeException lastRuntime = null;
        SQLException lastSql = null;
        for (int attempt = 1; attempt <= WRITE_RETRY_ATTEMPTS; attempt++) {
            try (Connection connection = open(); Statement statement = connection.createStatement()) {
                statement.execute("BEGIN IMMEDIATE");
                Transaction scope = new Transaction(connection);
                transaction.set(scope);
                try {
                    T result = work.get();
                    Checks.isTrue(!scope.rollbackOnly, () -> new IllegalStateException("事务已标记回滚，不能提交部分历史修改"));
                    statement.execute("COMMIT");
                    return result;
                } catch (RuntimeException | Error | SQLException failure) {
                    try {
                        statement.execute("ROLLBACK");
                    } catch (SQLException rollback) {
                        failure.addSuppressed(rollback);
                    }
                    throw failure;
                } finally {
                    transaction.remove();
                }
            } catch (SQLException failure) {
                lastSql = failure;
                Checks.isTrue(isBusy(failure) && attempt < WRITE_RETRY_ATTEMPTS,
                    () -> new IllegalStateException("历史事务失败", failure));
                if (!sleepBeforeRetry(attempt)) {
                    throw new IllegalStateException("历史事务等待锁时被中断", failure);
                }
            } catch (RuntimeException failure) {
                lastRuntime = failure;
                if (!isBusy(failure) || attempt >= WRITE_RETRY_ATTEMPTS) {
                    throw failure;
                }
                if (!sleepBeforeRetry(attempt)) {
                    throw failure;
                }
            }
        }
        if (lastRuntime != null) {
            throw lastRuntime;
        }
        throw new IllegalStateException("历史事务失败", lastSql);
    }

    public SqliteStore(Path path) {
        this(path, true, false);
    }

    private SqliteStore(Path path, boolean initialize) {
        this(path, initialize, false);
    }

    private SqliteStore(Path path, boolean initialize, boolean pooled) {
        this.path = path.toAbsolutePath().normalize();
        this.url = jdbcUrl(this.path);
        this.connectionPool = pooled ? new SqliteConnectionPool(this.url, SqliteConnectionPool.DEFAULT_MAX_IDLE) : null;
        if (initialize) {
            try {
                initialize();
            } catch (RuntimeException | Error initError) {
                // 初始化或自检失败时立即关闭连接池，避免 Windows 下残留句柄阻断损坏库隔离搬迁。
                close();
                throw initError;
            }
        }
    }

    /** 生产环境启用连接复用池，避免热路径每次查询新建物理连接并重跑 5 条 PRAGMA。 */
    public static SqliteStore openPooled(Path path) {
        return new SqliteStore(path, true, true);
    }

    /** 生产环境带自检与隔离恢复的池化数据库入口。 */
    public static SqliteStore openPooledOrRecover(Path path, StorageHealthService storageHealth) {
        return openOrRecover(path, storageHealth, true);
    }

    public static SqliteStore openOrRecover(Path path, StorageHealthService storageHealth) {
        return openOrRecover(path, storageHealth, false);
    }

    private static SqliteStore openOrRecover(Path path, StorageHealthService storageHealth, boolean pooled) {
        Path normalized = path.toAbsolutePath().normalize();
        try {
            return new SqliteStore(normalized, true, pooled);
        } catch (RuntimeException failure) {
            if (!isRecoverableCorruption(normalized, failure)) {
                throw failure;
            }
            String detail = corruptionSummary(failure);
            Path backup = quarantineCorruptDatabase(normalized, failure);
            log.warn("已将损坏的 SQLite 数据库隔离备份至 {}，准备重建空库（原因：{}）", backup, detail);
            SqliteStore recovered = new SqliteStore(normalized, true, pooled);
            Checks.isTrue(recovered.quickCheck(),
                () -> new IllegalStateException("重建后的 SQLite 数据库未通过完整性校验: " + normalized));
            log.error("检测到 SQLite 数据库损坏，已将原文件隔离备份至 {} 并重建空库（原因：{}）", backup, detail, failure);
            if (storageHealth != null) {
                storageHealth.markDegraded("database",
                    "检测到 SQLite 数据库损坏，已隔离备份至 " + backup + " 并重建空库（原因：" + detail + "）");
            }
            return recovered;
        }
    }

    /** 释放池内空闲句柄（供 Windows 备份/恢复文件操作前安全解占用）。 */
    public void drainIdleConnections() {
        if (connectionPool != null) {
            connectionPool.drainIdleConnections();
        }
    }

    /** 打开独立非池化物理连接（供在线备份 BEGIN IMMEDIATE 等独占写锁场景使用，关闭即释放锁与句柄）。 */
    public Connection openUnpooled() throws SQLException {
        return SqliteConnectionPool.openConfiguredConnection(url);
    }

    @Override
    public void close() {
        if (connectionPool != null) {
            connectionPool.close();
        }
    }

    static String jdbcUrl(Path normalizedPath) {
        String raw = normalizedPath.toString();
        if (raw.indexOf('?') >= 0 || raw.indexOf('#') >= 0 || raw.startsWith("file:") || raw.startsWith(":")) {
            return "jdbc:sqlite:" + normalizedPath.toUri();
        }
        return "jdbc:sqlite:" + raw;
    }

    public static SqliteStore existing(Path path) {
        Checks.isTrue(Files.isRegularFile(path), () -> new IllegalArgumentException("数据库文件不存在：" + path));
        return new SqliteStore(path, false);
    }

    public Path path() {
        return path;
    }

    /** 查询多行；返回不可变列表。非共享事务读路径遇短暂 SQLITE_BUSY（如 checkpoint/WAL 恢复）自动退避重试。 */
    public <T> List<T> query(String sql, Binder binder, RowMapper<T> mapper, String failure) {
        int maxAttempts = transaction.get() == null ? WRITE_RETRY_ATTEMPTS : 1;
        SQLException last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try (Connection connection = open(); PreparedStatement statement = connection.prepareStatement(sql)) {
                binder.bind(statement);
                try (ResultSet rows = statement.executeQuery()) {
                    ArrayList<T> result = new ArrayList<>();
                    while (rows.next()) {
                        result.add(mapper.map(rows));
                    }
                    return List.copyOf(result);
                }
            } catch (SQLException e) {
                last = e;
                if (!isBusy(e) || attempt >= maxAttempts || !sleepBeforeRetry(attempt)) {
                    break;
                }
            }
        }
        throw new IllegalStateException(failure, last);
    }

    /** 查询多行（无参数）；返回不可变列表。 */
    public <T> List<T> query(String sql, RowMapper<T> mapper, String failure) {
        return query(sql, NO_BIND, mapper, failure);
    }

    /** 查询单行；没有结果返回空。 */
    public <T> Optional<T> queryOne(String sql, Binder binder, RowMapper<T> mapper, String failure) {
        List<T> rows = query(sql, binder, mapper, failure);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /** 执行一条写语句并返回影响行数；非共享事务写路径遇到短暂 SQLITE_BUSY 自动退避重试。 */
    public int update(String sql, Binder binder, String failure) {
        int maxAttempts = transaction.get() == null ? WRITE_RETRY_ATTEMPTS : 1;
        SQLException last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try (Connection connection = open()) {
                return exec(connection, sql, binder);
            } catch (SQLException e) {
                last = e;
                if (!isBusy(e) || attempt >= maxAttempts || !sleepBeforeRetry(attempt)) {
                    break;
                }
            }
        }
        throw new IllegalStateException(failure, last);
    }

    /** 判断异常链中是否包含 SQLite 锁竞争错误（SQLITE_BUSY / SQLITE_LOCKED 及扩展码）。 */
    public static boolean isBusy(Throwable error) {
        Throwable cursor = error;
        for (int depth = 0; cursor != null && depth < 12; depth++, cursor = cursor.getCause()) {
            if (cursor instanceof SQLException sql) {
                int primary = sql.getErrorCode() & 0xFF;
                if (primary == 5 || primary == 6) {
                    return true;
                }
                String message = sql.getMessage();
                if (message != null && (message.contains("SQLITE_BUSY") || message.contains("SQLITE_LOCKED")
                    || message.contains("database is locked") || message.contains("database table is locked"))) {
                    return true;
                }
            }
        }
        return false;
    }

    static boolean sleepBeforeRetry(int attempt) {
        int index = Math.min(Math.max(0, attempt - 1), WRITE_RETRY_DELAYS_MS.length - 1);
        try {
            Thread.sleep(WRITE_RETRY_DELAYS_MS[index]);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 执行一条无参写语句并返回影响行数。 */
    public int update(String sql, String failure) {
        return update(sql, NO_BIND, failure);
    }

    /** 事务内执行；抛异常自动回滚，成功后提交。 */
    public void inTransaction(TransactionWork work, String failure) {
        inTransaction(connection -> {
            work.run(connection);
            return null;
        }, failure);
    }

    /** 事务内执行并返回结果；抛异常自动回滚，成功后提交。 */
    public <T> T inTransaction(TransactionQuery<T> work, String failure) {
        return transaction(() -> {
            try (Connection connection = open()) {
                return work.run(connection);
            } catch (SQLException e) {
                throw new IllegalStateException(failure, e);
            }
        });
    }

    /** 事务内的单条写语句。 */
    public int exec(Connection connection, String sql, Binder binder) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            binder.bind(statement);
            return statement.executeUpdate();
        }
    }

    /** 事务内的批量写语句。 */
    public void batch(Connection connection, String sql, List<Binder> binders) throws SQLException {
        if (binders.isEmpty()) {
            return;
        }
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (Binder binder : binders) {
                binder.bind(statement);
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    public Optional<String> historyCommit(String operationId) {
        return queryOne("SELECT result FROM history_commits WHERE operation_id = ?",
            statement -> statement.setString(1, operationId), rows -> rows.getString(1), "读取历史操作提交记录失败");
    }

    public void commitHistoryOperation(String operationId, String result) {
        update("INSERT INTO history_commits(operation_id, result) VALUES (?, ?)", statement -> {
            statement.setString(1, operationId);
            statement.setString(2, result);
        }, "保存历史操作提交记录失败");
    }

    public Connection open() throws SQLException {
        Transaction current = transaction.get();
        if (current != null) {
            return (Connection)Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "close", "commit":
                            return null;
                        case "setAutoCommit":
                            Checks.isTrue(!Boolean.TRUE.equals(args[0]), () -> new SQLException("不能在共享事务中开启自动提交"));
                            return null;
                        case "rollback":
                            current.rollbackOnly = true;
                            return null;
                        default:
                            try {
                                return method.invoke(current.connection, args);
                            } catch (InvocationTargetException failure) {
                                throw failure.getCause();
                            }
                    }
                });
        }
        if (connectionPool != null) {
            return connectionPool.borrowConnection();
        }
        return SqliteConnectionPool.openConfiguredConnection(url);
    }

    public boolean validationPending(String sessionId) {
        return queryOne("SELECT 1 FROM validation_pending WHERE session_id = ?",
            statement -> statement.setString(1, sessionId), rows -> true, "读取校验证据待写入状态失败").isPresent();
    }

    public List<String> pendingValidationSessions() {
        return query("SELECT session_id FROM validation_pending", rows -> rows.getString(1), "读取校验证据待写入状态失败");
    }

    public void setValidationPending(String sessionId, boolean pending) {
        String sql = pending ? "INSERT OR IGNORE INTO validation_pending(session_id) VALUES (?)"
            : "DELETE FROM validation_pending WHERE session_id = ?";
        update(sql, statement -> statement.setString(1, sessionId), "更新校验证据待写入状态失败");
    }

    /** 删除早于 {@code cutoff} 的事件，返回删除条数。 */
    public int deleteEventsBefore(Instant cutoff) {
        return deleteEventsBefore(cutoff, Set.of());
    }

    public int deleteEventsBefore(Instant cutoff, Set<String> liveSessions) {
        String timestamp = canonicalInstant(cutoff);
        String excludeLive = liveSessions.isEmpty() ? ""
            : " AND session_id NOT IN (" + String.join(",", Collections.nCopies(liveSessions.size(), "?")) + ")";
        return transaction(() -> {
            try (Connection connection = open();
                PreparedStatement statement = connection.prepareStatement("DELETE FROM events WHERE created_at < ? "
                    + "AND NOT EXISTS (SELECT 1 FROM run_checkpoints c WHERE c.session_id = events.session_id "
                    + "AND (c.status IN ('RUNNING', 'PAUSED') OR (c.status = 'INTERRUPTED' AND c.updated_at >= ?)))"
                    + excludeLive + " RETURNING session_id")) {
                statement.setString(1, timestamp);
                statement.setString(2, timestamp);
                int parameter = 3;
                for (String session : liveSessions) {
                    statement.setString(parameter++, session);
                }
                Set<String> changed = new HashSet<>();
                int removed = 0;
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        changed.add(rows.getString(1));
                        removed++;
                    }
                }
                for (String session : changed) {
                    exec(connection, "UPDATE sessions SET history_revision = history_revision + 1 WHERE id = ?",
                        update -> update.setString(1, session));
                }
                return removed;
            } catch (SQLException e) {
                throw new IllegalStateException("清理历史事件失败", e);
            }
        });
    }

    public Set<String> activeRunIds() {
        return recoverableIds("run_id", null, "读取可恢复运行失败");
    }

    public Set<String> activeRunIds(Instant interruptedNotBefore) {
        return recoverableIds("run_id", interruptedNotBefore, "读取可恢复运行失败");
    }

    public Set<String> activeSessionIds() {
        return recoverableIds("session_id", null, "读取可恢复会话失败");
    }

    public Set<String> activeSessionIds(Instant interruptedNotBefore) {
        return recoverableIds("session_id", interruptedNotBefore, "读取可恢复会话失败");
    }

    private Set<String> recoverableIds(String column, Instant interruptedNotBefore, String failure) {
        if (interruptedNotBefore == null) {
            return Set.copyOf(query("SELECT DISTINCT " + column + " FROM run_checkpoints WHERE status IN ("
                + ACTIVE_CHECKPOINT_STATUSES + ")", rows -> rows.getString(1), failure));
        }
        String cutoff = canonicalInstant(interruptedNotBefore);
        return Set.copyOf(query("SELECT DISTINCT " + column
            + " FROM run_checkpoints WHERE status IN ('RUNNING', 'PAUSED') OR (status = 'INTERRUPTED' AND updated_at >= ?)",
            statement -> statement.setString(1, cutoff), rows -> rows.getString(1), failure));
    }

    public record EventReferences(Set<String> runs, Set<String> sessions) {
    }

    public EventReferences retainedEventReferences() {
        Set<String> runs = new HashSet<>();
        Set<String> sessions = new HashSet<>();
        try (Connection connection = open(); Statement statement = connection.createStatement();
            ResultSet rows = statement.executeQuery("SELECT DISTINCT session_id, run_id FROM events")) {
            while (rows.next()) {
                sessions.add(rows.getString(1));
                runs.add(rows.getString(2));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取保留事件引用失败", e);
        }
        return new EventReferences(Set.copyOf(runs), Set.copyOf(sessions));
    }

    /** 将时间格式化为固定 9 位小数纳秒精度的 ISO-8601 UTC 字符串，保证 SQLite 字典序与时间序完全一致。 */
    public static String canonicalInstant(Instant instant) {
        return instant == null ? null : INSTANT_FORMAT.format(instant);
    }

    /** 收缩 WAL：删除大量行之后，把日志文件截回去，避免磁盘只涨不落。 */
    public void checkpoint() {
        try (Connection connection = open(); Statement statement = connection.createStatement();
            ResultSet rows = statement.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
            if (rows.next() && rows.getInt(1) != 0) {
                log.debug("WAL checkpoint 存在并发读者未完全截断（busy={}, log={}, checkpointed={}）", rows.getInt(1),
                    rows.getInt(2), rows.getInt(3));
            }
        } catch (SQLException e) {
            log.debug("WAL checkpoint 失败（不影响使用）", e);
        }
    }

    @FunctionalInterface
    private interface SchemaMigrationStep {
        void apply(Statement statement) throws SQLException;
    }

    private record SchemaMigration(int version, String description, SchemaMigrationStep step) {
    }

    private static final List<SchemaMigration> MIGRATIONS = List.of(
        new SchemaMigration(1, "legacy-bookmarks-block-id",
            statement -> ensureColumn(statement, "message_bookmarks", "block_id", "TEXT")),
        new SchemaMigration(2, "events-assistant-block-partial-index",
            statement -> statement.execute("CREATE INDEX IF NOT EXISTS idx_events_session_block "
                + "ON events(session_id, json_extract(payload, '$.blockId')) "
                + "WHERE type = 'assistant.block' AND json_valid(payload) = 1")),
        new SchemaMigration(3, "plan-items-verification",
            statement -> ensureColumn(statement, "plan_items", "verification", "TEXT NOT NULL DEFAULT ''")),
        new SchemaMigration(4, "project-security-preset-and-session-lineage", statement -> {
            ensureColumn(statement, "projects", "permission_mode", "TEXT");
            ensureColumn(statement, "projects", "sandbox_enabled", "INTEGER");
            ensureColumn(statement, "sessions", "forked_from_session_id", "TEXT");
            ensureColumn(statement, "sessions", "forked_at_sequence", "INTEGER NOT NULL DEFAULT 0");
            ensureColumn(statement, "sessions", "forked_from_title", "TEXT");
            ensureColumn(statement, "sessions", "scratch", "INTEGER NOT NULL DEFAULT 0");
        }), new SchemaMigration(5, "projects-sandbox-mode", statement -> {
            ensureColumn(statement, "projects", "sandbox_mode", "TEXT");
            // 旧布尔迁移成模式：1=工作区可写，0=完全访问；新写入两端保持一致。
            statement.execute("UPDATE projects SET sandbox_mode = CASE "
                + "WHEN sandbox_enabled = 1 THEN 'WORKSPACE_WRITE' "
                + "WHEN sandbox_enabled = 0 THEN 'DANGER_FULL_ACCESS' ELSE NULL END " + "WHERE sandbox_mode IS NULL");
        }), new SchemaMigration(6, "tool-observation-chunked-flag", statement -> {
            // 分片观察与合法空串观察不能靠 result 是否为空区分，改用独立标记列
            ensureColumn(statement, "tool_observations", "chunked", "INTEGER NOT NULL DEFAULT 0");
        }));

    /** 读取当前数据库的 {@code PRAGMA user_version}。 */
    public int schemaVersion() {
        try (Connection connection = open(); Statement statement = connection.createStatement()) {
            return readUserVersion(statement);
        } catch (SQLException e) {
            throw new IllegalStateException("读取 SQLite schema 版本失败", e);
        }
    }

    private static int readUserVersion(Statement statement) throws SQLException {
        try (ResultSet rows = statement.executeQuery("PRAGMA user_version")) {
            return rows.next() ? rows.getInt(1) : 0;
        }
    }

    /** 按 {@code PRAGMA user_version} 顺序幂等推进迁移，每一步在显式事务内提交并推进版本号。 */
    private static void applyMigrations(Connection connection, Statement statement) throws SQLException {
        int current = readUserVersion(statement);
        if (current > SCHEMA_VERSION) {
            log.warn("SQLite schema 版本 {} 高于当前程序已知版本 {}，跳过向下迁移", current, SCHEMA_VERSION);
            return;
        }
        for (SchemaMigration migration : MIGRATIONS) {
            if (migration.version() <= current) {
                continue;
            }
            statement.execute("BEGIN IMMEDIATE");
            try {
                migration.step().apply(statement);
                statement.execute("PRAGMA user_version = " + migration.version());
                statement.execute("COMMIT");
                current = migration.version();
                log.debug("已应用 SQLite 迁移 v{} ({})", migration.version(), migration.description());
            } catch (SQLException | RuntimeException failure) {
                try {
                    statement.execute("ROLLBACK");
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        }
    }

    /** 旧库的 CREATE TABLE IF NOT EXISTS 不会补列；供迁移步骤按需补列。 */
    private static void ensureColumn(Statement s, String table, String column, String type) throws SQLException {
        try (ResultSet columns = s.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (columns.next()) {
                if (column.equalsIgnoreCase(columns.getString("name"))) {
                    return;
                }
            }
        }
        s.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
    }

    private static void initializeSearch(Statement s) throws SQLException {
        s.execute(
            "CREATE TABLE IF NOT EXISTS message_bookmarks (session_id TEXT NOT NULL, sequence INTEGER NOT NULL, title TEXT NOT NULL, preview TEXT NOT NULL, created_at TEXT NOT NULL, block_id TEXT, PRIMARY KEY(session_id,sequence))");
        s.execute(
            "CREATE VIRTUAL TABLE IF NOT EXISTS message_search USING fts5(session_id UNINDEXED, sequence UNINDEXED, text, tokenize='trigram')");
        String blockIsLatest = "NOT EXISTS ("
            + "SELECT 1 FROM events prev WHERE prev.session_id = new.session_id AND prev.type = 'assistant.block' "
            + "AND json_valid(prev.payload) = 1 "
            + "AND json_extract(prev.payload,'$.blockId') = json_extract(new.payload,'$.blockId') "
            + "AND prev.rowid != new.rowid AND (" + "COALESCE(json_extract(prev.payload,'$.aborted'), 0) = 1 "
            + "OR COALESCE(json_extract(prev.payload,'$.revision'), 0) >= COALESCE(json_extract(new.payload,'$.revision'), 0)))";
        String indexedCondition = "json_valid(new.payload) = 1 AND (" + "new.type IN ('run.started','run.steered') "
            + "OR (new.type = 'assistant.block' AND json_extract(new.payload,'$.kind') = 'text' "
            + "AND json_extract(new.payload,'$.settled') = 1 AND COALESCE(json_extract(new.payload,'$.aborted'), 0) = 0 "
            + "AND " + blockIsLatest + "))";
        String pruneSupersededBlock = "DELETE FROM message_search WHERE new.type = 'assistant.block' "
            + "AND json_valid(new.payload) = 1 AND rowid IN ("
            + "SELECT prev.rowid FROM events prev WHERE prev.session_id = new.session_id "
            + "AND prev.type = 'assistant.block' AND json_valid(prev.payload) = 1 "
            + "AND json_extract(prev.payload,'$.blockId') = json_extract(new.payload,'$.blockId') "
            + "AND prev.rowid != new.rowid AND (" + "COALESCE(json_extract(new.payload,'$.aborted'), 0) = 1 "
            + "OR COALESCE(json_extract(prev.payload,'$.revision'), 0) < COALESCE(json_extract(new.payload,'$.revision'), 0))); ";
        s.execute("DROP TRIGGER IF EXISTS message_search_insert");
        s.execute("DROP TRIGGER IF EXISTS message_search_delete");
        s.execute("DROP TRIGGER IF EXISTS message_search_update");
        s.execute("CREATE TRIGGER message_search_insert AFTER INSERT ON events "
            + "WHEN new.type IN ('run.started','run.steered','assistant.block') BEGIN " + pruneSupersededBlock
            + "INSERT INTO message_search(rowid,session_id,sequence,text) "
            + "SELECT new.rowid,new.session_id,new.sequence,"
            + "COALESCE(json_extract(new.payload,'$.input'),json_extract(new.payload,'$.text'),'') " + "WHERE "
            + indexedCondition + "; END");
        s.execute("CREATE TRIGGER message_search_delete AFTER DELETE ON events BEGIN "
            + "DELETE FROM message_search WHERE rowid=old.rowid; "
            + "DELETE FROM message_bookmarks WHERE session_id=old.session_id AND sequence=old.sequence; "
            + "DELETE FROM assistant_blocks WHERE session_id=old.session_id AND sequence=old.sequence; END");
        s.execute("CREATE TRIGGER message_search_update AFTER UPDATE ON events BEGIN "
            + "DELETE FROM message_search WHERE rowid=old.rowid; " + pruneSupersededBlock
            + "INSERT INTO message_search(rowid,session_id,sequence,text) "
            + "SELECT new.rowid,new.session_id,new.sequence,"
            + "COALESCE(json_extract(new.payload,'$.input'),json_extract(new.payload,'$.text'),'') " + "WHERE "
            + indexedCondition + "; END");
    }

    /** 执行轻量 SQLite 完整性检查，供启动期与诊断接口核验底层页结构。 */
    public boolean quickCheck() {
        try (Connection connection = open(); Statement statement = connection.createStatement();
            ResultSet rows = statement.executeQuery("PRAGMA quick_check(1)")) {
            return rows.next() && "ok".equalsIgnoreCase(rows.getString(1));
        } catch (SQLException e) {
            return false;
        }
    }

    private void initialize() {
        try {
            Path parent = path.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            if ((!Files.exists(path) || (Files.isRegularFile(path) && Files.size(path) == 0))
                && hasNonEmptyRecoverySidecar(path)) {
                throw new CorruptDatabaseException("主库文件缺失或为空但存在未提交的 WAL/Journal 残留文件");
            }
            verifySqliteHeaderIfNonEmpty(path);
            boolean existing = hasExistingDatabaseFiles(path);
            try (Connection connection = open(); Statement statement = connection.createStatement()) {
                if (existing) {
                    try (ResultSet rows = statement.executeQuery("PRAGMA quick_check(1)")) {
                        String status = rows.next() ? rows.getString(1) : "no result";
                        Checks.isTrue("ok".equalsIgnoreCase(status),
                            () -> new CorruptDatabaseException("SQLite 数据库未通过完整性检查（PRAGMA quick_check）：" + status));
                    }
                }
                statement.execute("PRAGMA journal_mode = WAL");
                for (String ddl : SCHEMA) {
                    statement.execute(ddl);
                }
                initializeSearch(statement);
                applyMigrations(connection, statement);
            }
            restrictDatabasePermissions(path);
            log.info("SQLite 存储已就绪: {}", path);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("初始化 SQLite 存储失败: " + path, e);
        }
    }

    /** 数据库保存了模型 API Key 等敏感配置，在 POSIX 文件系统上将权限收紧为仅当前用户可读写。 */
    private static void restrictDatabasePermissions(Path dbFile) {
        try {
            var ownerOnly = PosixFilePermissions.fromString("rw-------");
            if (Files.isRegularFile(dbFile)) {
                Files.setPosixFilePermissions(dbFile, ownerOnly);
            }
            for (String suffix : SIDECAR_SUFFIXES) {
                Path sidecar = sidecarPath(dbFile, suffix);
                if (Files.isRegularFile(sidecar)) {
                    Files.setPosixFilePermissions(sidecar, ownerOnly);
                }
            }
        } catch (UnsupportedOperationException | IOException | SecurityException ignored) {
            // Windows 或不支持 POSIX 权限的文件系统跳过
        }
    }

    private static Path sidecarPath(Path dbFile, String suffix) {
        return suffix.isEmpty() ? dbFile : Path.of(dbFile.toString() + suffix);
    }

    private static boolean hasExistingDatabaseFiles(Path dbFile) {
        try {
            if (Files.isRegularFile(dbFile) && Files.size(dbFile) > 0) {
                return true;
            }
            for (String suffix : SIDECAR_SUFFIXES) {
                Path sidecar = sidecarPath(dbFile, suffix);
                if (Files.isRegularFile(sidecar) && Files.size(sidecar) > 0) {
                    return true;
                }
            }
            return false;
        } catch (IOException ignored) {
            return false;
        }
    }

    /** 在打开原生 SQLite 连接前预检 16 字节魔数与最小页头长度，防止损坏/截断文件导致驱动清理残余 WAL 现场。 */
    private static void verifySqliteHeaderIfNonEmpty(Path dbFile) throws IOException {
        if (!Files.isRegularFile(dbFile)) {
            return;
        }
        long size = Files.size(dbFile);
        if (size == 0) {
            return;
        }
        if (size < SQLITE_MIN_HEADER_BYTES) {
            throw new CorruptDatabaseException("SQLite 数据库文件已截断（仅 " + size + " 字节）");
        }
        byte[] header = new byte[SQLITE_MAGIC.length];
        int read = 0;
        try (InputStream in = Files.newInputStream(dbFile)) {
            while (read < header.length) {
                int n = in.read(header, read, header.length - read);
                if (n < 0) {
                    break;
                }
                read += n;
            }
        }
        if (read < SQLITE_MAGIC.length || !Arrays.equals(header, SQLITE_MAGIC)) {
            throw new CorruptDatabaseException("SQLite 数据库文件头无效（file is not a database）");
        }
    }

    private static boolean hasNonEmptyRecoverySidecar(Path dbFile) throws IOException {
        for (String suffix : List.of("-wal", "-journal")) {
            Path sidecar = sidecarPath(dbFile, suffix);
            if (Files.isRegularFile(sidecar) && Files.size(sidecar) > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 严格判定是否为可隔离自愈的数据库文件损坏：
     * 明确排除锁冲突、权限不足、只读文件系统、磁盘满等环境错误，绝不误伤健康数据库。
     */
    static boolean isRecoverableCorruption(Path dbFile, Throwable error) {
        if (Files.isDirectory(dbFile) || Files.isSymbolicLink(dbFile) || !hasExistingDatabaseFiles(dbFile)
            || isBusy(error)) {
            return false;
        }
        boolean corrupt = false;
        Throwable cursor = error;
        for (int depth = 0; cursor != null && depth < 16; depth++, cursor = cursor.getCause()) {
            if (cursor instanceof AccessDeniedException) {
                return false;
            }
            if (cursor instanceof CorruptDatabaseException) {
                corrupt = true;
                continue;
            }
            if (cursor instanceof SQLException sql) {
                int code = sql.getErrorCode();
                int primary = code & 0xFF;
                // 3=PERM, 5=BUSY, 6=LOCKED, 7=NOMEM, 8=READONLY, 13=FULL, 14=CANTOPEN
                if (primary == 3 || primary == 5 || primary == 6 || primary == 7 || primary == 8 || primary == 13
                    || primary == 14) {
                    return false;
                }
                String lower = sql.getMessage() == null ? "" : sql.getMessage().toLowerCase(Locale.ROOT);
                if (lower.contains("readonly") || lower.contains("permission denied") || lower.contains("disk is full")
                    || lower.contains("unable to open database file") || lower.contains("database is locked")) {
                    return false;
                }
                // 11=SQLITE_CORRUPT, 26=SQLITE_NOTADB, 522=SQLITE_IOERR_SHORT_READ
                // 注意：778 为 SQLITE_IOERR_WRITE（磁盘满/写入失败），266 为 SQLITE_IOERR_READ，均不得误判为库损坏
                if (primary == 11 || primary == 26 || code == 522 || lower.contains("sqlite_corrupt")
                    || lower.contains("sqlite_notadb") || lower.contains("file is not a database")
                    || lower.contains("database disk image is malformed")
                    || lower.contains("malformed database schema")) {
                    corrupt = true;
                }
            }
        }
        return corrupt;
    }

    private static String corruptionSummary(Throwable error) {
        Throwable cursor = error;
        for (int depth = 0; cursor != null && depth < 16; depth++, cursor = cursor.getCause()) {
            if (cursor instanceof CorruptDatabaseException || cursor instanceof SQLException) {
                String message = cursor.getMessage();
                if (message != null && !message.isBlank()) {
                    return message;
                }
            }
        }
        return error.getMessage() == null || error.getMessage().isBlank() ? "数据库完整性校验失败" : error.getMessage();
    }

    private static Path quarantineCorruptDatabase(Path dbFile, RuntimeException cause) {
        Path backupBase = allocateCorruptBackupPath(dbFile);
        List<Map.Entry<Path, Path>> moved = new ArrayList<>();
        try {
            for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
                Path source = sidecarPath(dbFile, suffix);
                if (!Files.exists(source)) {
                    continue;
                }
                Path target = sidecarPath(backupBase, suffix);
                moveWithRetry(source, target);
                moved.add(Map.entry(source, target));
            }
        } catch (IOException moveFailure) {
            for (int i = moved.size() - 1; i >= 0; i--) {
                Map.Entry<Path, Path> pair = moved.get(i);
                try {
                    moveWithRetry(pair.getValue(), pair.getKey());
                } catch (IOException rollbackFailure) {
                    moveFailure.addSuppressed(rollbackFailure);
                }
            }
            moveFailure.addSuppressed(cause);
            throw new IllegalStateException("检测到 SQLite 数据库损坏，但隔离备份失败，已保留原文件现场: " + dbFile, moveFailure);
        }
        restrictDatabasePermissions(backupBase);
        return backupBase;
    }

    private static Path allocateCorruptBackupPath(Path dbFile) {
        Path parent = dbFile.getParent();
        String baseName = dbFile.getFileName().toString();
        String stamp = CORRUPT_TIMESTAMP.format(Instant.now());
        for (int index = 0; index < 10_000; index++) {
            String name = index == 0 ? baseName + ".corrupt." + stamp : baseName + ".corrupt." + stamp + "-" + index;
            Path candidate = parent == null ? Path.of(name) : parent.resolve(name);
            if (!anyDatabaseGroupFileExists(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("无法为损坏数据库分配唯一备份路径: " + dbFile);
    }

    private static boolean anyDatabaseGroupFileExists(Path base) {
        if (Files.exists(base)) {
            return true;
        }
        for (String suffix : SIDECAR_SUFFIXES) {
            if (Files.exists(sidecarPath(base, suffix))) {
                return true;
            }
        }
        return false;
    }

    private static void moveWithRetry(Path source, Path target) throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= QUARANTINE_MOVE_ATTEMPTS; attempt++) {
            try {
                try {
                    Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(source, target);
                }
                return;
            } catch (IOException failure) {
                last = failure;
                if (attempt >= QUARANTINE_MOVE_ATTEMPTS) {
                    break;
                }
                try {
                    Thread.sleep(QUARANTINE_MOVE_DELAY_MS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        throw last;
    }

    private static final class CorruptDatabaseException extends IllegalStateException {
        CorruptDatabaseException(String message) {
            super(message);
        }
    }
}
