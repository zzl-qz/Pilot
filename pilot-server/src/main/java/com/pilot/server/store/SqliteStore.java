package com.pilot.server.store;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;

/**
 * SQLite 存储门面：管理连接获取、SQL 读写与生命周期入口；
 * 事务协调、建表、版本迁移、损坏自愈与运维清理分别委托给 SqliteTransactionManager、
 * SqliteSchema、SqliteSchemaMigrator、SqliteRecoveryHelper 与 SqliteStoreMaintenance
 */
@Slf4j
public class SqliteStore implements AutoCloseable {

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

    /** 仍保留在 events 表中的运行与会话引用快照 */
    public record EventReferences(Set<String> runs, Set<String> sessions) {
    }

    public static final String ACTIVE_CHECKPOINT_STATUSES = "'RUNNING', 'INTERRUPTED', 'PAUSED'";
    public static final int SCHEMA_VERSION = SqliteSchemaMigrator.CURRENT_VERSION; // 当前 SQLite schema 版本

    private static final Binder NO_BIND = statement -> {
    };
    private static final DateTimeFormatter INSTANT_FORMAT =
        new DateTimeFormatterBuilder().appendInstant(9).toFormatter();

    private final String url; // SQLite JDBC 连接串
    private final Path path; // 规范化后的主库绝对路径
    private final SqliteConnectionPool connectionPool; // 池化模式下复用的连接池（非池化模式为 null）
    private final SqliteTransactionManager transactions = new SqliteTransactionManager(); // 线程级共享事务管理器

    public SqliteStore(Path path) {
        this(path, true, false);
    }

    private SqliteStore(Path path, boolean initialize) {
        this(path, initialize, false);
    }

    /** 普通访问可以复用连接，离线维护和已有库检查还可以单独关闭初始化或连接池。 */
    private SqliteStore(Path path, boolean initialize, boolean pooled) {
        this.path = Checks.isNotNull(path, "数据库路径不能为空").toAbsolutePath().normalize();
        this.url = jdbcUrl(this.path);
        this.connectionPool = pooled ? new SqliteConnectionPool(this.url, SqliteConnectionPool.DEFAULT_MAX_IDLE) : null;
        if (!initialize) return;
        try {
            initialize();
        } catch (RuntimeException | Error initError) {
            // 初始化或自检失败时立即关闭连接池，避免 Windows 下残留句柄阻断损坏库隔离搬迁
            close();
            throw initError;
        }
    }

    /** 生产环境启用连接复用池，避免热路径每次查询新建物理连接并重跑 PRAGMA */
    public static SqliteStore openPooled(Path path) {
        return new SqliteStore(path, true, true);
    }

    /** 生产环境带自检与隔离恢复的池化数据库入口 */
    public static SqliteStore openPooledOrRecover(Path path, StorageHealthService storageHealth) {
        return openOrRecover(path, storageHealth, true);
    }

    /** 非池化带自检与损坏隔离恢复的数据库入口 */
    public static SqliteStore openOrRecover(Path path, StorageHealthService storageHealth) {
        return openOrRecover(path, storageHealth, false);
    }

    /** 确认是数据库损坏才把原件另存并重建，其他错误照常交给调用方。 */
    private static SqliteStore openOrRecover(Path path, StorageHealthService storageHealth, boolean pooled) {
        Path normalized = Checks.isNotNull(path, "数据库路径不能为空").toAbsolutePath().normalize();
        try {
            return new SqliteStore(normalized, true, pooled);
        } catch (RuntimeException failure) {
            // 文件被占用等临时问题也会导致打开失败，不能据此重建空库。
            if (!isRecoverableCorruption(normalized, failure)) {
                throw failure;
            }
            String detail = SqliteRecoveryHelper.corruptionSummary(failure);
            Path backup = SqliteRecoveryHelper.quarantineCorruptDatabase(normalized, failure);
            log.warn("已将损坏的 SQLite 数据库隔离备份至 {}，准备重建空库（原因：{}）", backup, detail);

            // 原库已经移到备份位置，新库也得通过完整性检查才能交给服务使用。
            SqliteStore recovered = new SqliteStore(normalized, true, pooled);
            Checks.isTrue(recovered.quickCheck(),
                () -> new IllegalStateException("重建后的 SQLite 数据库未通过完整性校验: " + normalized));
            log.error("检测到 SQLite 数据库损坏，已将原文件隔离备份至 {} 并重建空库（原因：{}）", backup, detail, failure);
            // 新库能打开不代表旧数据找回来了，要把备份位置留在存储告警里。
            if (storageHealth != null) {
                storageHealth.markDegraded("database",
                    "检测到 SQLite 数据库损坏，已隔离备份至 " + backup + " 并重建空库（原因：" + detail + "）");
            }
            return recovered;
        }
    }

    /** 打开已存在的数据库文件且不重复执行初始化建表 */
    public static SqliteStore existing(Path path) {
        Checks.isNotNull(path, "数据库路径不能为空");
        Checks.isTrue(Files.isRegularFile(path), () -> new IllegalArgumentException("数据库文件不存在：" + path));
        return new SqliteStore(path, false);
    }

    public Path path() {
        return path;
    }

    /** 释放池内空闲句柄，供 Windows 备份/恢复文件操作前安全解占用 */
    public void drainIdleConnections() {
        if (connectionPool != null) {
            connectionPool.drainIdleConnections();
        }
    }

    /** 打开独立非池化物理连接，供在线备份 BEGIN IMMEDIATE 等独占写锁场景使用 */
    public Connection openUnpooled() throws SQLException {
        return SqliteConnectionPool.openConfiguredConnection(url);
    }

    @Override
    public void close() {
        if (connectionPool != null) {
            connectionPool.close();
        }
    }

    /** 同一线程、同一数据库的仓储调用共享事务；内层不能提前提交或关闭连接 */
    public <T> T transaction(Supplier<T> work) {
        return transactions.execute(this::openDirect, work);
    }

    /** 查询多行并返回不可变列表；非共享事务读路径遇短暂 SQLITE_BUSY 自动退避重试 */
    public <T> List<T> query(String sql, Binder binder, RowMapper<T> mapper, String failure) {
        return executeWithBusyRetry(() -> queryOnce(sql, binder, mapper), failure);
    }

    /** 查询多行（无参数）并返回不可变列表 */
    public <T> List<T> query(String sql, RowMapper<T> mapper, String failure) {
        return query(sql, NO_BIND, mapper, failure);
    }

    /** 查询单行，无结果时返回空 */
    public <T> Optional<T> queryOne(String sql, Binder binder, RowMapper<T> mapper, String failure) {
        List<T> rows = query(sql, binder, mapper, failure);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /** 执行一条写语句并返回影响行数；非共享事务写路径遇短暂 SQLITE_BUSY 自动退避重试 */
    public int update(String sql, Binder binder, String failure) {
        return executeWithBusyRetry(() -> {
            try (Connection connection = open()) {
                return exec(connection, sql, binder);
            }
        }, failure);
    }

    /** 执行一条无参写语句并返回影响行数 */
    public int update(String sql, String failure) {
        return update(sql, NO_BIND, failure);
    }

    /** 事务内执行无返回值工作；抛异常自动回滚，成功后提交 */
    public void inTransaction(TransactionWork work, String failure) {
        inTransaction(connection -> {
            work.run(connection);
            return null;
        }, failure);
    }

    /** 事务内执行并返回结果；抛异常自动回滚，成功后提交 */
    public <T> T inTransaction(TransactionQuery<T> work, String failure) {
        return transaction(() -> {
            try (Connection connection = open()) {
                return work.run(connection);
            } catch (SQLException e) {
                throw new IllegalStateException(failure, e);
            }
        });
    }

    /** 在已有连接上执行单条写语句 */
    public int exec(Connection connection, String sql, Binder binder) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            binder.bind(statement);
            return statement.executeUpdate();
        }
    }

    /** 在已有连接上执行批量写语句 */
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

    /** 获取当前可用连接：共享事务中返回受保护代理连接，否则从连接池借用或直连 */
    public Connection open() throws SQLException {
        Connection shared = transactions.currentConnection();
        if (shared != null) {
            return shared;
        }
        return openDirect();
    }

    public Optional<String> historyCommit(String operationId) {
        return SqliteStoreMaintenance.historyCommit(this, operationId);
    }

    public void commitHistoryOperation(String operationId, String result) {
        SqliteStoreMaintenance.commitHistoryOperation(this, operationId, result);
    }

    public boolean validationPending(String sessionId) {
        return SqliteStoreMaintenance.validationPending(this, sessionId);
    }

    public List<String> pendingValidationSessions() {
        return SqliteStoreMaintenance.pendingValidationSessions(this);
    }

    public void setValidationPending(String sessionId, boolean pending) {
        SqliteStoreMaintenance.setValidationPending(this, sessionId, pending);
    }

    /** 删除早于 cutoff 的历史事件并返回删除条数 */
    public int deleteEventsBefore(Instant cutoff) {
        return deleteEventsBefore(cutoff, Set.of());
    }

    /** 删除早于 cutoff 且不属于活跃/保护会话的历史事件，并同步递增受影响会话的 history_revision */
    public int deleteEventsBefore(Instant cutoff, Set<String> liveSessions) {
        return SqliteStoreMaintenance.deleteEventsBefore(this, cutoff, liveSessions);
    }

    public Set<String> activeRunIds() {
        return SqliteStoreMaintenance.recoverableIds(this, "run_id", null, "读取可恢复运行失败");
    }

    public Set<String> activeRunIds(Instant interruptedNotBefore) {
        return SqliteStoreMaintenance.recoverableIds(this, "run_id", interruptedNotBefore, "读取可恢复运行失败");
    }

    public Set<String> activeSessionIds() {
        return SqliteStoreMaintenance.recoverableIds(this, "session_id", null, "读取可恢复会话失败");
    }

    public Set<String> activeSessionIds(Instant interruptedNotBefore) {
        return SqliteStoreMaintenance.recoverableIds(this, "session_id", interruptedNotBefore, "读取可恢复会话失败");
    }

    /** 查询 events 表中仍存在引用的所有运行 ID 与会话 ID */
    public EventReferences retainedEventReferences() {
        return SqliteStoreMaintenance.retainedEventReferences(this);
    }

    /** 收缩 WAL 文件：删除大量行后截断日志，避免磁盘占用只涨不落 */
    public void checkpoint() {
        SqliteStoreMaintenance.checkpoint(this);
    }

    /** 读取当前数据库的 PRAGMA user_version */
    public int schemaVersion() {
        try (Connection connection = open(); Statement statement = connection.createStatement()) {
            return SqliteSchemaMigrator.readUserVersion(statement);
        } catch (SQLException e) {
            throw new IllegalStateException("读取 SQLite schema 版本失败", e);
        }
    }

    /** 执行轻量 SQLite 完整性检查，供启动期与诊断接口核验底层页结构 */
    public boolean quickCheck() {
        try (Connection connection = open()) {
            return SqliteRecoveryHelper.quickCheck(connection);
        } catch (SQLException e) {
            return false;
        }
    }

    /** 将时间格式化为固定 9 位纳秒精度的 ISO-8601 UTC 字符串，保证 SQLite 字典序与时间序一致 */
    public static String canonicalInstant(Instant instant) {
        return instant == null ? null : INSTANT_FORMAT.format(instant);
    }

    /** 判断异常链中是否包含 SQLite 锁竞争错误（SQLITE_BUSY / SQLITE_LOCKED 及扩展码） */
    public static boolean isBusy(Throwable error) {
        return SqliteRecoveryHelper.isBusy(error);
    }

    static String jdbcUrl(Path normalizedPath) {
        return SqliteRecoveryHelper.jdbcUrl(normalizedPath);
    }

    static boolean isRecoverableCorruption(Path dbFile, Throwable error) {
        return SqliteRecoveryHelper.isRecoverableCorruption(dbFile, error);
    }

    static boolean sleepBeforeRetry(int attempt) {
        return SqliteTransactionManager.sleepBeforeRetry(attempt);
    }

    private Connection openDirect() throws SQLException {
        if (connectionPool != null) {
            return connectionPool.borrowConnection();
        }
        return SqliteConnectionPool.openConfiguredConnection(url);
    }

    /** 事务里的单条语句不自行重试，遇到占用由外层决定是否从头再做整个事务。 */
    private <T> T executeWithBusyRetry(SqlAction<T> action, String failure) {
        int maxAttempts = transactions.isActive() ? 1 : SqliteTransactionManager.WRITE_RETRY_ATTEMPTS;
        SQLException last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return action.run();
            } catch (SQLException e) {
                last = e;
                rethrowOrWaitForRetry(e, attempt, maxAttempts, failure);
            }
        }
        throw new IllegalStateException(failure, last);
    }

    private static void rethrowOrWaitForRetry(SQLException e, int attempt, int maxAttempts, String failure) {
        if (!isBusy(e) || attempt >= maxAttempts || !sleepBeforeRetry(attempt)) {
            throw new IllegalStateException(failure, e);
        }
    }

    /** 在查询连接还开着时把结果逐行读完，不能把游标带出这个范围。 */
    private <T> List<T> queryOnce(String sql, Binder binder, RowMapper<T> mapper) throws SQLException {
        try (Connection connection = open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            binder.bind(statement);
            try (ResultSet rows = statement.executeQuery()) {
                return mapRows(rows, mapper);
            }
        }
    }

    private static <T> List<T> mapRows(ResultSet rows, RowMapper<T> mapper) throws SQLException {
        ArrayList<T> result = new ArrayList<>();
        while (rows.next()) {
            result.add(mapper.map(rows));
        }
        return List.copyOf(result);
    }

    /** 打开前检查已有文件和目录，建表迁移结束后再限制数据库文件的权限。 */
    private void initialize() {
        try {
            SqliteRecoveryHelper.prepareDirectoryAndVerifyFiles(path);
            boolean existing = SqliteRecoveryHelper.hasExistingDatabaseFiles(path);
            bootstrapDatabase(existing);
            SqliteRecoveryHelper.restrictDatabasePermissions(path);
            log.info("SQLite 存储已就绪: {}", path);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("初始化 SQLite 存储失败: " + path, e);
        }
    }

    /** 已经存有数据的库先检查完整性，确认可用再修改日志模式和表结构。 */
    private void bootstrapDatabase(boolean existing) throws SQLException {
        try (Connection connection = open(); Statement statement = connection.createStatement()) {
            if (existing) SqliteRecoveryHelper.verifyQuickCheck(statement);
            statement.execute("PRAGMA journal_mode = WAL");
            SqliteSchema.bootstrap(statement);
            SqliteSchemaMigrator.applyMigrations(statement);
        }
    }

    @FunctionalInterface
    private interface SqlAction<T> {
        T run() throws SQLException;
    }
}
