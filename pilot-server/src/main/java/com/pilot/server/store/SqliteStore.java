package com.pilot.server.store;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import lombok.extern.slf4j.Slf4j;

/**
 * SQLite 连接与建表。
 *
 * <p>单用户本地应用，直接用 DriverManager 取连接、不引入连接池；
 * 通过 {@code busy_timeout} 与 WAL 降低并发写冲突。
 */
@Slf4j
public final class SqliteStore {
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
    private static final int WRITE_RETRY_ATTEMPTS = 4;
    private static final long[] WRITE_RETRY_DELAYS_MS = {25L, 60L, 120L};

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
            CREATE TABLE IF NOT EXISTS session_note_sources (
                note_id TEXT PRIMARY KEY,
                sequence INTEGER,
                excerpt TEXT NOT NULL,
                role TEXT
            )""", """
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
                parent_session_id TEXT
            )""", """
            CREATE TABLE IF NOT EXISTS projects (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                base_commit TEXT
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
                created_at TEXT NOT NULL,
                PRIMARY KEY (session_id, seq)
            )""", """
            CREATE TABLE IF NOT EXISTS plan_items (
                session_id TEXT NOT NULL,
                ord INTEGER NOT NULL,
                step TEXT NOT NULL,
                status TEXT NOT NULL,
                PRIMARY KEY (session_id, ord)
            )""",
        // events 的主键 (session_id, sequence) 本身就是最左前缀索引，
        // 再建一个 idx_events_session 只会让每次写入多维护一棵 B 树
        "DROP INDEX IF EXISTS idx_events_session",
        "CREATE INDEX IF NOT EXISTS idx_runs_session ON runs(session_id, status)",
        // idx_sessions_project 依赖 migrate() 补的 project_id 列，不能在补列之前建
        "CREATE TABLE IF NOT EXISTS queued_messages (session_id TEXT NOT NULL, position INTEGER NOT NULL, content TEXT NOT NULL, PRIMARY KEY (session_id, position))",
        // 会话想法：只属于用户和当前会话，不进入事件与执行队列，按 seq 记录写入先后
        """
            CREATE TABLE IF NOT EXISTS session_notes (
                id TEXT PRIMARY KEY,
                session_id TEXT NOT NULL,
                seq INTEGER NOT NULL,
                content TEXT NOT NULL,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )""", "CREATE INDEX IF NOT EXISTS idx_session_notes_session ON session_notes(session_id, seq)",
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
                created_at TEXT NOT NULL,
                PRIMARY KEY (run_id, call_id)
            )""",
        "CREATE INDEX IF NOT EXISTS idx_tool_observations_session ON tool_observations(session_id, created_at)",
        "CREATE INDEX IF NOT EXISTS idx_events_result_time ON events(type, created_at DESC)",
        "CREATE INDEX IF NOT EXISTS idx_events_run_sequence ON events(run_id, sequence DESC)",
        "CREATE TABLE IF NOT EXISTS validation_pending (session_id TEXT PRIMARY KEY)",
        "CREATE TABLE IF NOT EXISTS schema_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS history_commits (operation_id TEXT PRIMARY KEY, result TEXT NOT NULL)"};

    private final String url;
    private final Path path;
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
                    if (scope.rollbackOnly) {
                        throw new IllegalStateException("事务已标记回滚，不能提交部分历史修改");
                    }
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
                if (!isBusy(failure) || attempt >= WRITE_RETRY_ATTEMPTS) {
                    throw new IllegalStateException("历史事务失败", failure);
                }
                sleepBeforeRetry(attempt);
            } catch (RuntimeException failure) {
                lastRuntime = failure;
                if (!isBusy(failure) || attempt >= WRITE_RETRY_ATTEMPTS) {
                    throw failure;
                }
                sleepBeforeRetry(attempt);
            }
        }
        if (lastRuntime != null) {
            throw lastRuntime;
        }
        throw new IllegalStateException("历史事务失败", lastSql);
    }

    public SqliteStore(Path path) {
        this(path, true);
    }

    private SqliteStore(Path path, boolean initialize) {
        this.path = path.toAbsolutePath().normalize();
        this.url = "jdbc:sqlite:" + this.path;
        if (initialize) {
            initialize();
        }
    }

    public static SqliteStore existing(Path path) {
        if (!Files.isRegularFile(path)) {
            throw new IllegalArgumentException("数据库文件不存在：" + path);
        }
        return new SqliteStore(path, false);
    }

    public Path path() {
        return path;
    }

    /** 查询多行；返回不可变列表。 */
    public <T> List<T> query(String sql, Binder binder, RowMapper<T> mapper, String failure) {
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
            throw new IllegalStateException(failure, e);
        }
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
                if (!isBusy(e) || attempt >= maxAttempts) {
                    break;
                }
                sleepBeforeRetry(attempt);
            }
        }
        throw new IllegalStateException(failure, last);
    }

    /** 判断异常链中是否包含 SQLite 锁竞争错误（SQLITE_BUSY / SQLITE_LOCKED / database is locked）。 */
    public static boolean isBusy(Throwable error) {
        Throwable cursor = error;
        for (int depth = 0; cursor != null && depth < 8; depth++, cursor = cursor.getCause()) {
            if (cursor instanceof SQLException sql) {
                int code = sql.getErrorCode();
                if (code == 5 || code == 6) {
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

    static void sleepBeforeRetry(int attempt) {
        int index = Math.min(Math.max(0, attempt - 1), WRITE_RETRY_DELAYS_MS.length - 1);
        try {
            Thread.sleep(WRITE_RETRY_DELAYS_MS[index]);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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
                            if (Boolean.TRUE.equals(args[0])) {
                                throw new SQLException("不能在共享事务中开启自动提交");
                            }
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
        Connection connection = DriverManager.getConnection(url);
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout = 4000");
            statement.execute("PRAGMA foreign_keys = ON");
            statement.execute("PRAGMA synchronous = NORMAL");
            statement.execute("PRAGMA temp_store = MEMORY");
        }
        return connection;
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

    /**
     * 删除早于 {@code cutoff} 的事件，返回删除条数。
     *
     * <p>旧数据的 {@link java.time.Instant#toString()} 小数精度不固定，比较前统一补齐到纳秒精度。
     */
    public int deleteEventsBefore(Instant cutoff) {
        return deleteEventsBefore(cutoff, Set.of());
    }

    public int deleteEventsBefore(Instant cutoff, Set<String> liveSessions) {
        String timestamp = canonicalInstant(cutoff);
        String createdAt = normalizedInstantSql("created_at");
        String excludeLive = liveSessions.isEmpty() ? ""
            : " AND session_id NOT IN (" + String.join(",", Collections.nCopies(liveSessions.size(), "?")) + ")";
        return transaction(() -> {
            try (Connection connection = open();
                PreparedStatement statement =
                    connection.prepareStatement("DELETE FROM events WHERE " + createdAt + " < ? "
                        + "AND NOT EXISTS (SELECT 1 FROM run_checkpoints c WHERE c.session_id = events.session_id "
                        + "AND c.status IN (" + ACTIVE_CHECKPOINT_STATUSES + "))" + excludeLive
                        + " RETURNING session_id")) {
                statement.setString(1, timestamp);
                int parameter = 2;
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
        return recoverableIds("run_id", "读取可恢复运行失败");
    }

    public Set<String> activeSessionIds() {
        return recoverableIds("session_id", "读取可恢复会话失败");
    }

    private Set<String> recoverableIds(String column, String failure) {
        return Set.copyOf(query(
            "SELECT DISTINCT " + column + " FROM run_checkpoints WHERE status IN (" + ACTIVE_CHECKPOINT_STATUSES + ")",
            rows -> rows.getString(1), failure));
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

    /** Normalize legacy Instant text with variable fractional precision for lexical SQL comparison. */
    public static String normalizedInstantSql(String column) {
        String fraction = "CASE WHEN instr(" + column + ",'.') = 0 THEN '' ELSE substr(" + column + ",instr(" + column
            + ",'.') + 1,instr(" + column + ",'Z') - instr(" + column + ",'.') - 1) END";
        return "(substr(" + column + ",1,19) || '.' || substr((" + fraction + ") || '000000000',1,9) || 'Z')";
    }

    public static String canonicalInstant(Instant instant) {
        return INSTANT_FORMAT.format(instant);
    }

    /** 收缩 WAL：删除大量行之后，把日志文件截回去，避免磁盘只涨不落。 */
    public void checkpoint() {
        try (Connection connection = open(); Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA wal_checkpoint(TRUNCATE)");
        } catch (SQLException e) {
            log.debug("WAL checkpoint 失败（不影响使用）", e);
        }
    }

    /**
     * 老库补列。
     *
     * <p>{@code CREATE TABLE IF NOT EXISTS} 对已存在的表什么都不做，加列只能靠 {@code ALTER TABLE}；
     * SQLite 没提供 {@code ADD COLUMN IF NOT EXISTS}，先查一次表结构再补。
     * 老会话的 project_id 留空，由界面归到「未分组」，不强行猜项目；
     * 老会话一律视为「非空白、未归档」，保持原样。
     */
    private static void migrate(Statement statement) throws SQLException {
        addColumnIfMissing(statement, "sessions", "history_revision", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(statement, "sessions", "project_id", "TEXT");
        addColumnIfMissing(statement, "sessions", "is_blank", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(statement, "sessions", "archived", "INTEGER NOT NULL DEFAULT 0");
        // 侧边对话：从哪条主对话分叉出来。老库里的会话一律没有父会话，保持为普通对话
        addColumnIfMissing(statement, "sessions", "parent_session_id", "TEXT");
        addColumnIfMissing(statement, "sessions", "updated_at", "TEXT");
        addColumnIfMissing(statement, "sessions", "pinned", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(statement, "sessions", "unread", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(statement, "sessions", "title_manual", "INTEGER NOT NULL DEFAULT 0");
        // 老会话用最后一条事件回填活动时间；无事件时沿用创建时间。仅迁移一次。
        statement.execute("UPDATE sessions SET updated_at = COALESCE((SELECT created_at FROM events "
            + "WHERE session_id = sessions.id ORDER BY sequence DESC LIMIT 1), created_at) WHERE updated_at IS NULL");
        addColumnIfMissing(statement, "projects", "base_commit", "TEXT");
        addColumnIfMissing(statement, "projects", "constraints", "TEXT NOT NULL DEFAULT ''");
        // 图片附件已经由 AttachmentService 复制到稳定的数据目录；这里持久化引用，
        // 让 checkpoint / resume / 进程重启后仍能重建同一条多模态消息。
        addColumnIfMissing(statement, "conversation_messages", "attachments", "TEXT");
        addColumnIfMissing(statement, "conversation_messages", "image_positions", "TEXT");
        addColumnIfMissing(statement, "conversation_messages", "reasoning_content", "TEXT");
        // 想法从「只记下来」扩成「可转待办」：状态与关联目标单独成列，正文不动。
        // 老记录没有这一列时按 inbox 处理，语义正好是「只记下来、还没安排」。
        addColumnIfMissing(statement, "session_notes", "status", "TEXT NOT NULL DEFAULT 'inbox'");
        addColumnIfMissing(statement, "session_notes", "link_kind", "TEXT");
        addColumnIfMissing(statement, "session_notes", "link_id", "TEXT");
        addColumnIfMissing(statement, "plan_items", "note", "TEXT NOT NULL DEFAULT ''");
        addColumnIfMissing(statement, "run_checkpoints", "execution_mode", "TEXT NOT NULL DEFAULT 'act'");
        addColumnIfMissing(statement, "run_checkpoints", "skill", "TEXT");
        addColumnIfMissing(statement, "run_checkpoints", "journal_group_id", "TEXT");
        addColumnIfMissing(statement, "run_checkpoints", "deferred_tools", "TEXT NOT NULL DEFAULT '[]'");
        // 索引依赖上面补出来的列，必须放在补列之后
        statement.execute("CREATE INDEX IF NOT EXISTS idx_sessions_project ON sessions(project_id, created_at)");
        // 按父会话找侧边对话（关闭父对话时一并清理）走这条索引
        statement.execute("CREATE INDEX IF NOT EXISTS idx_sessions_parent ON sessions(parent_session_id)");
        statement.execute("DROP INDEX IF EXISTS idx_sessions_activity");
        statement.execute("DROP INDEX IF EXISTS idx_sessions_project_activity");
        String activityOrder = "pinned DESC, " + normalizedInstantSql("updated_at") + " DESC, id";
        statement
            .execute("CREATE INDEX IF NOT EXISTS idx_sessions_activity_instant ON sessions(" + activityOrder + ")");
        statement.execute("CREATE INDEX IF NOT EXISTS idx_sessions_project_activity_instant ON sessions(project_id, "
            + activityOrder + ")");
        initializeSearch(statement);
        // 记录结构版本，供数据迁移与备份恢复核对；写不进去不影响运行
        statement.execute("INSERT OR REPLACE INTO schema_meta (key, value) VALUES ('schema_version', '7')");
    }

    private static void initializeSearch(Statement s) throws SQLException {
        s.execute(
            "CREATE TABLE IF NOT EXISTS bookmark_imports (session_id TEXT NOT NULL, fingerprint TEXT NOT NULL, PRIMARY KEY(session_id,fingerprint))");
        s.execute(
            "CREATE TABLE IF NOT EXISTS message_bookmarks (session_id TEXT NOT NULL, sequence INTEGER NOT NULL, title TEXT NOT NULL, preview TEXT NOT NULL, created_at TEXT NOT NULL, block_id TEXT, PRIMARY KEY(session_id,sequence))");
        addColumnIfMissing(s, "message_bookmarks", "block_id", "TEXT");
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
            + "AND " + blockIsLatest + ") " + "OR (new.type = 'assistant.delta' AND NOT EXISTS ("
            + "SELECT 1 FROM assistant_blocks ab WHERE ab.session_id = new.session_id AND ab.run_id = new.run_id "
            + "AND ab.kind = 'text' AND ab.settled = 1 AND (ab.phase IS NULL OR ab.phase = 'final'))))";
        String pruneSupersededBlock = "DELETE FROM message_search WHERE new.type = 'assistant.block' "
            + "AND json_valid(new.payload) = 1 AND rowid IN ("
            + "SELECT prev.rowid FROM events prev WHERE prev.session_id = new.session_id "
            + "AND prev.type = 'assistant.block' AND json_valid(prev.payload) = 1 "
            + "AND json_extract(prev.payload,'$.blockId') = json_extract(new.payload,'$.blockId') "
            + "AND prev.rowid != new.rowid AND (" + "COALESCE(json_extract(new.payload,'$.aborted'), 0) = 1 "
            + "OR COALESCE(json_extract(prev.payload,'$.revision'), 0) < COALESCE(json_extract(new.payload,'$.revision'), 0))); ";
        String pruneDualWriteDelta = "DELETE FROM message_search WHERE new.type = 'assistant.block' "
            + "AND json_valid(new.payload) = 1 AND json_extract(new.payload,'$.kind') = 'text' "
            + "AND json_extract(new.payload,'$.settled') = 1 AND COALESCE(json_extract(new.payload,'$.aborted'), 0) = 0 "
            + "AND (json_extract(new.payload,'$.phase') IS NULL OR json_extract(new.payload,'$.phase') = 'final') "
            + "AND rowid IN (SELECT d.rowid FROM events d WHERE d.session_id = new.session_id "
            + "AND d.run_id = new.run_id AND d.type = 'assistant.delta'); ";
        s.execute("DROP TRIGGER IF EXISTS message_search_insert");
        s.execute("DROP TRIGGER IF EXISTS message_search_delete");
        s.execute("DROP TRIGGER IF EXISTS message_search_update");
        s.execute("CREATE TRIGGER message_search_insert AFTER INSERT ON events "
            + "WHEN new.type IN ('run.started','run.steered','assistant.delta','assistant.block') BEGIN "
            + pruneSupersededBlock + pruneDualWriteDelta + "INSERT INTO message_search(rowid,session_id,sequence,text) "
            + "SELECT new.rowid,new.session_id,new.sequence,"
            + "COALESCE(json_extract(new.payload,'$.input'),json_extract(new.payload,'$.text'),'') " + "WHERE "
            + indexedCondition + "; END");
        s.execute("CREATE TRIGGER message_search_delete AFTER DELETE ON events BEGIN "
            + "DELETE FROM message_search WHERE rowid=old.rowid; "
            + "DELETE FROM message_bookmarks WHERE session_id=old.session_id AND sequence=old.sequence; "
            + "DELETE FROM assistant_blocks WHERE session_id=old.session_id AND sequence=old.sequence; END");
        s.execute("CREATE TRIGGER message_search_update AFTER UPDATE ON events BEGIN "
            + "DELETE FROM message_search WHERE rowid=old.rowid; " + pruneSupersededBlock + pruneDualWriteDelta
            + "INSERT INTO message_search(rowid,session_id,sequence,text) "
            + "SELECT new.rowid,new.session_id,new.sequence,"
            + "COALESCE(json_extract(new.payload,'$.input'),json_extract(new.payload,'$.text'),'') " + "WHERE "
            + indexedCondition + "; END");
        int markers = 0;
        try (var marker =
            s.executeQuery("SELECT COUNT(*) FROM schema_meta WHERE key IN ('message_search_v1','message_search_v2')")) {
            if (marker.next()) {
                markers = marker.getInt(1);
            }
        }
        if (markers >= 2) {
            return;
        }
        s.execute("DELETE FROM message_search");
        s.execute("INSERT OR REPLACE INTO message_search(rowid,session_id,sequence,text) "
            + "SELECT e.rowid,e.session_id,e.sequence,"
            + "COALESCE(json_extract(e.payload,'$.input'),json_extract(e.payload,'$.text'),'') "
            + "FROM events e WHERE json_valid(e.payload) = 1 AND (" + "e.type IN ('run.started','run.steered') "
            + "OR (e.type = 'assistant.block' AND json_extract(e.payload,'$.kind') = 'text' "
            + "AND json_extract(e.payload,'$.settled') = 1 AND COALESCE(json_extract(e.payload,'$.aborted'), 0) = 0 "
            + "AND NOT EXISTS (SELECT 1 FROM events prev WHERE prev.session_id = e.session_id "
            + "AND prev.type = 'assistant.block' AND json_valid(prev.payload) = 1 "
            + "AND json_extract(prev.payload,'$.blockId') = json_extract(e.payload,'$.blockId') "
            + "AND prev.rowid != e.rowid AND (COALESCE(json_extract(prev.payload,'$.aborted'), 0) = 1 "
            + "OR COALESCE(json_extract(prev.payload,'$.revision'), 0) > COALESCE(json_extract(e.payload,'$.revision'), 0)))) "
            + "OR (e.type = 'assistant.delta' AND NOT EXISTS ("
            + "SELECT 1 FROM assistant_blocks ab WHERE ab.session_id = e.session_id AND ab.run_id = e.run_id "
            + "AND ab.kind = 'text' AND ab.settled = 1 AND (ab.phase IS NULL OR ab.phase = 'final'))))");
        s.execute("INSERT OR REPLACE INTO schema_meta(key,value) VALUES('message_search_v1','1')");
        s.execute("INSERT OR REPLACE INTO schema_meta(key,value) VALUES('message_search_v2','1')");
    }

    public static void addColumnIfMissing(Statement statement, String table, String column, String definition)
        throws SQLException {
        if (hasColumn(statement, table, column)) {
            return;
        }
        statement.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
        log.info("已为 {} 表补充 {} 列", table, column);
    }

    private static boolean hasColumn(Statement statement, String table, String column) throws SQLException {
        try (ResultSet rows = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rows.next()) {
                if (column.equals(rows.getString("name"))) {
                    return true;
                }
            }
            return false;
        }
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
            boolean existing = Files.isRegularFile(path) && Files.size(path) > 0;
            try (Connection connection = open(); Statement statement = connection.createStatement()) {
                if (existing) {
                    try (ResultSet rows = statement.executeQuery("PRAGMA quick_check(1)")) {
                        String status = rows.next() ? rows.getString(1) : "no result";
                        if (!"ok".equalsIgnoreCase(status)) {
                            throw new IllegalStateException("SQLite 数据库未通过完整性检查（PRAGMA quick_check）：" + status);
                        }
                    }
                }
                statement.execute("PRAGMA journal_mode = WAL");
                statement.execute("PRAGMA wal_autocheckpoint = 1000");
                for (String ddl : SCHEMA) {
                    statement.execute(ddl);
                }
                migrate(statement);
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
            for (String suffix : List.of("-wal", "-shm")) {
                Path sidecar = Path.of(dbFile.toString() + suffix);
                if (Files.isRegularFile(sidecar)) {
                    Files.setPosixFilePermissions(sidecar, ownerOnly);
                }
            }
        } catch (UnsupportedOperationException | IOException | SecurityException ignored) {
            // Windows 或不支持 POSIX 权限的文件系统跳过
        }
    }
}
