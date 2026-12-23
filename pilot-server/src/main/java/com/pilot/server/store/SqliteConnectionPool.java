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

import com.pilot.kit.util.Checks;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 面向单用户本机 SQLite（WAL 模式）的轻量连接复用池：每条物理连接只在建连时执行一次 PRAGMA，
 * 回收时对未提交事务强制回滚并丢弃脏连接，并在关池或 Windows 备份前支持释放全部空闲句柄
 */
@Slf4j
public class SqliteConnectionPool implements AutoCloseable {

    public static final int DEFAULT_MAX_IDLE = 6; // 默认最大空闲连接数

    @Getter
    private static class PooledHandle {

        private final Connection physical; // 底层物理 JDBC 连接
        private final AtomicBoolean released = new AtomicBoolean(false); // 代理句柄是否已归还

        private PooledHandle(Connection physical) {
            this.physical = physical;
        }
    }

    private final String jdbcUrl; // SQLite JDBC 连接串
    private final int maxIdle; // 允许缓存的空闲物理连接上限
    private final Deque<Connection> idleConnections = new ArrayDeque<>(); // 空闲连接栈（LIFO 优先复用热连接）
    private final Object poolLock = new Object(); // 保护 idleConnections 与 closed 状态的监视器锁
    private boolean closed; // 连接池关闭标记

    /** 创建指定最大空闲连接数的 SQLite 连接池 */
    public SqliteConnectionPool(String jdbcUrl, int maxIdle) {
        this.jdbcUrl = Checks.isNotBlank(jdbcUrl, "jdbcUrl 不能为空");
        Checks.isTrue(maxIdle >= 1, "maxIdle 不能小于 1");
        this.maxIdle = maxIdle;
    }

    /** 借出一条已初始化 PRAGMA 的 SQLite 连接；调用返回的 close() 将自动归还池中 */
    public Connection borrowConnection() throws SQLException {
        Connection physical = pollHealthyIdleConnection();
        if (physical == null) {
            physical = openConfiguredConnection(jdbcUrl);
        }
        return wrapPooledConnection(physical);
    }

    /** 立即关闭池内全部空闲连接，供 Windows 备份/恢复切换数据库文件前释放句柄 */
    public void drainIdleConnections() {
        List<Connection> snapshot;
        synchronized (poolLock) {
            snapshot = new ArrayList<>(idleConnections);
            idleConnections.clear();
        }
        for (Connection connection : snapshot) {
            closePhysicalQuietly(connection, "排空空闲连接");
        }
    }

    /** 关闭连接池并销毁全部空闲物理连接 */
    @Override
    public void close() {
        synchronized (poolLock) {
            closed = true;
        }
        drainIdleConnections();
    }

    /** 打开一条独立物理连接并应用标准 WAL/并发 PRAGMA，供独占写锁或非池化调用复用 */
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
                Checks.isTrue(!closed, () -> new SQLException("SQLite 连接池已关闭"));
                candidate = idleConnections.pollFirst();
            }
            if (candidate == null) {
                return null;
            }
            if (isConnectionHealthy(candidate)) {
                return candidate;
            }
            closePhysicalQuietly(candidate, "淘汰失效连接");
        }
    }

    private Connection wrapPooledConnection(Connection physical) {
        PooledHandle handle = new PooledHandle(physical);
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
            return "PooledSqliteConnection[closed=" + handle.getReleased().get() + "]";
        }
        return invokeConnectionMethod(handle, method, arguments);
    }

    private Object invokeConnectionMethod(PooledHandle handle, Method method, Object[] arguments) throws Throwable {
        String methodName = method.getName();
        if ("close".equals(methodName)) {
            releaseConnection(handle.getPhysical(), handle.getReleased());
            return null;
        }
        if ("isClosed".equals(methodName)) {
            return handle.getReleased().get() || handle.getPhysical().isClosed();
        }
        Checks.isTrue(!handle.getReleased().get(), () -> new SQLException("SQLite 连接已归还至连接池，不能继续使用"));
        return invokePhysical(handle.getPhysical(), method, arguments);
    }

    private Object invokePhysical(Connection physical, Method method, Object[] arguments) throws Throwable {
        try {
            return method.invoke(physical, arguments);
        } catch (InvocationTargetException invocationError) {
            throw invocationError.getCause();
        }
    }

    private void releaseConnection(Connection physical, AtomicBoolean released) {
        if (!released.compareAndSet(false, true)) {
            return;
        }
        if (!canRecycleConnection(physical)) {
            closePhysicalQuietly(physical, "丢弃脏连接");
            return;
        }
        boolean stored;
        synchronized (poolLock) {
            stored = !closed && idleConnections.size() < maxIdle;
            if (stored) {
                idleConnections.addFirst(physical);
            }
        }
        if (!stored) {
            closePhysicalQuietly(physical, "超出空闲上限");
        }
    }

    private static boolean canRecycleConnection(Connection connection) {
        try {
            if (connection.isClosed()) {
                return false;
            }
            // 若调用方关闭了 autoCommit 却未恢复，严禁直接 setAutoCommit(true)（会静默 COMMIT 脏事务）；先回滚再丢弃
            if (!connection.getAutoCommit()) {
                connection.rollback();
                return false;
            }
            return true;
        } catch (SQLException recycleError) {
            log.warn("丢弃异常或不可回收的 SQLite 连接", recycleError);
            return false;
        }
    }

    private static boolean isConnectionHealthy(Connection connection) {
        try {
            return !connection.isClosed() && connection.getAutoCommit();
        } catch (SQLException probeError) {
            log.debug("丢弃不可用的空闲 SQLite 连接", probeError);
            return false;
        }
    }

    private static void closePhysicalQuietly(Connection connection, String reason) {
        try {
            connection.close();
        } catch (SQLException closeError) {
            log.warn("关闭 SQLite 物理连接失败（{}）", reason, closeError);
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
