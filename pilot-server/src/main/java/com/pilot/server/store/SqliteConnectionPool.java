// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.server.store;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.kit.util.Checks;

/**
 * 面向单用户本机 SQLite（WAL 模式）的轻量连接复用池：每条物理连接只在建连时执行一次 PRAGMA，
 * 回收时对未提交事务强制回滚并丢弃脏连接，并在关池或 Windows 备份前支持释放全部空闲句柄。
 */
public final class SqliteConnectionPool implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(SqliteConnectionPool.class);
    public static final int DEFAULT_MAX_IDLE = 6;

    private final String jdbcUrl;
    private final int maxIdle;
    private final Deque<Connection> idleConnections = new ArrayDeque<>();
    private final Object poolLock = new Object();
    private boolean isClosed;

    /**
     * 创建指定最大空闲连接数的 SQLite 连接池。
     *
     * <p>示例：
     * <pre>{@code
     * try (SqliteConnectionPool pool = new SqliteConnectionPool("jdbc:sqlite:pilot.db", 6)) {
     *     try (Connection connection = pool.borrowConnection()) {
     *         connection.isValid(1);
     *     }
     * }
     * }</pre>
     */
    public SqliteConnectionPool(String jdbcUrl, int maxIdle) {
        this.jdbcUrl = Checks.isNotBlank(jdbcUrl, () -> new IllegalArgumentException(
            "Invalid jdbcUrl \"%s\": expected non-blank JDBC SQLite URL".formatted(jdbcUrl)));
        Checks.isTrue(maxIdle >= 1,
            () -> new IllegalArgumentException("Invalid maxIdle \"%d\": expected integer >= 1".formatted(maxIdle)));
        this.maxIdle = maxIdle;
    }

    /**
     * 借出一条已初始化 PRAGMA 的 SQLite 连接；调用返回的 {@code close()} 将自动归还池中。
     *
     * <p>示例：
     * <pre>{@code
     * try (Connection connection = pool.borrowConnection()) {
     *     connection.createStatement().execute("SELECT 1");
     * }
     * }</pre>
     */
    public Connection borrowConnection() throws SQLException {
        Connection physical = pollHealthyIdleConnection();
        if (physical == null) {
            physical = openConfiguredConnection(jdbcUrl);
        }
        return wrapPooledConnection(physical);
    }

    /**
     * 立即关闭池内全部空闲连接（供 Windows 备份/恢复切换数据库文件前释放句柄）。
     *
     * <p>示例：
     * <pre>{@code
     * pool.drainIdleConnections();
     * }</pre>
     */
    public void drainIdleConnections() {
        List<Connection> snapshot;
        synchronized (poolLock) {
            snapshot = new ArrayList<>(idleConnections);
            idleConnections.clear();
        }
        for (Connection connection : snapshot) {
            closePhysicalQuietly(connection, "drain");
        }
    }

    /**
     * 关闭连接池并销毁全部空闲物理连接。
     *
     * <p>示例：
     * <pre>{@code
     * pool.close();
     * }</pre>
     */
    @Override
    public void close() {
        synchronized (poolLock) {
            isClosed = true;
        }
        drainIdleConnections();
    }

    /**
     * 打开一条独立物理连接并应用标准 WAL/并发 PRAGMA（供独占写锁或非池化调用复用）。
     *
     * <p>示例：
     * <pre>{@code
     * try (Connection connection = SqliteConnectionPool.openConfiguredConnection("jdbc:sqlite::memory:")) {
     *     connection.createStatement().execute("SELECT 1");
     * }
     * }</pre>
     */
    public static Connection openConfiguredConnection(String jdbcUrl) throws SQLException {
        Connection connection = DriverManager.getConnection(jdbcUrl);
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout = 4000");
            statement.execute("PRAGMA foreign_keys = ON");
            statement.execute("PRAGMA synchronous = NORMAL");
            statement.execute("PRAGMA temp_store = MEMORY");
            statement.execute("PRAGMA wal_autocheckpoint = 1000");
            return connection;
        } catch (SQLException | RuntimeException initError) {
            closeWithSuppressed(connection, initError);
            throw initError;
        }
    }

    private Connection pollHealthyIdleConnection() throws SQLException {
        while (true) {
            Connection candidate;
            synchronized (poolLock) {
                Checks.isTrue(!isClosed,
                    () -> new SQLException("Connection pool is closed: expected open SqliteConnectionPool"));
                candidate = idleConnections.pollFirst();
            }
            if (candidate == null) {
                return null;
            }
            if (isConnectionHealthy(candidate)) {
                return candidate;
            }
            closePhysicalQuietly(candidate, "stale");
        }
    }

    private record PooledHandle(Connection physical, AtomicBoolean isReleased) {
    }

    private Connection wrapPooledConnection(Connection physical) {
        PooledHandle handle = new PooledHandle(physical, new AtomicBoolean(false));
        return (Connection)Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
            (proxy, method, arguments) -> handleProxyCall(proxy, handle, method, arguments));
    }

    private Object handleProxyCall(Object proxy, PooledHandle handle, Method method, Object[] arguments)
        throws Throwable {
        String methodName = method.getName();
        if ("equals".equals(methodName)) {
            return proxy == arguments[0];
        }
        if ("hashCode".equals(methodName)) {
            return System.identityHashCode(proxy);
        }
        if ("toString".equals(methodName)) {
            return "PooledSqliteConnection[closed=" + handle.isReleased().get() + "]";
        }
        return invokeConnectionMethod(handle, method, arguments);
    }

    private Object invokeConnectionMethod(PooledHandle handle, Method method, Object[] arguments) throws Throwable {
        String methodName = method.getName();
        if ("close".equals(methodName)) {
            releaseConnection(handle.physical(), handle.isReleased());
            return null;
        }
        if ("isClosed".equals(methodName)) {
            return handle.isReleased().get() || handle.physical().isClosed();
        }
        Checks.isTrue(!handle.isReleased().get(),
            () -> new SQLException("Connection already returned to pool: expected active borrowed Connection"));
        return invokePhysical(handle.physical(), method, arguments);
    }

    private Object invokePhysical(Connection physical, Method method, Object[] arguments) throws Throwable {
        try {
            return method.invoke(physical, arguments);
        } catch (InvocationTargetException invocationError) {
            throw invocationError.getCause();
        }
    }

    private void releaseConnection(Connection physical, AtomicBoolean isReleased) {
        if (!isReleased.compareAndSet(false, true)) {
            return;
        }
        if (!canRecycleConnection(physical)) {
            closePhysicalQuietly(physical, "dirty-or-closed");
            return;
        }
        boolean isStored;
        synchronized (poolLock) {
            isStored = !isClosed && idleConnections.size() < maxIdle;
            if (isStored) {
                idleConnections.addFirst(physical);
            }
        }
        if (!isStored) {
            closePhysicalQuietly(physical, "overflow");
        }
    }

    private static boolean canRecycleConnection(Connection connection) {
        try {
            if (connection.isClosed()) {
                return false;
            }
            // 若调用方关闭了 autoCommit 却未恢复，严禁直接 setAutoCommit(true)（会静默 COMMIT 脏事务）；先回滚再丢弃。
            if (!connection.getAutoCommit()) {
                connection.rollback();
                return false;
            }
            return true;
        } catch (SQLException recycleError) {
            LOGGER.warn("Discarding dirty or unrecyclable SQLite connection", recycleError);
            return false;
        }
    }

    private static boolean isConnectionHealthy(Connection connection) {
        try {
            return !connection.isClosed() && connection.getAutoCommit();
        } catch (SQLException probeError) {
            LOGGER.debug("Discarding unhealthy idle SQLite connection", probeError);
            return false;
        }
    }

    private static void closePhysicalQuietly(Connection connection, String reason) {
        try {
            connection.close();
        } catch (SQLException closeError) {
            LOGGER.warn("Closing SQLite connection failed during {}", reason, closeError);
        }
    }

    private static void closeWithSuppressed(Connection connection, Throwable primaryError) {
        try {
            connection.close();
        } catch (SQLException closeError) {
            primaryError.addSuppressed(closeError);
        }
    }
}
