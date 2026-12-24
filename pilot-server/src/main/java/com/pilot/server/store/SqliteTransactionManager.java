package com.pilot.server.store;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.function.Supplier;

import com.pilot.kit.util.Checks;

import lombok.Getter;
import lombok.Setter;

/**
 * SQLite 线程级共享事务与 SQLITE_BUSY 退避重试管理器：
 * 外层统一开启 BEGIN IMMEDIATE 事务，内层复用代理连接并禁止提前提交或关闭
 */
class SqliteTransactionManager {

    @FunctionalInterface
    interface ConnectionOpener {
        Connection open() throws SQLException;
    }

    static final int WRITE_RETRY_ATTEMPTS = 4; // 锁竞争最大重试次数

    private static final long[] WRITE_RETRY_DELAYS_MS = {25L, 60L, 120L}; // 退避重试等待毫秒表

    @Getter
    private static class TransactionScope {

        private final Connection connection; // 共享事务持有的物理或池化连接
        @Setter
        private boolean rollbackOnly; // 内层失败或主动回滚时置位，禁止外层提交半截修改

        private TransactionScope(Connection connection) {
            this.connection = connection;
        }
    }

    private final ThreadLocal<TransactionScope> currentScope = new ThreadLocal<>(); // 当前线程绑定的共享事务

    /** 当前线程是否处于共享事务内 */
    boolean isActive() {
        return currentScope.get() != null;
    }

    /** 若当前线程处于共享事务内，返回受保护的代理连接；否则返回 null */
    Connection currentConnection() {
        TransactionScope active = currentScope.get();
        return active == null ? null : wrapTransactionConnection(active);
    }

    /** 在共享事务内执行工作；内层调用复用外层事务，外层遇 SQLITE_BUSY 自动退避重试 */
    <T> T execute(ConnectionOpener opener, Supplier<T> work) {
        TransactionScope existing = currentScope.get();
        if (existing != null) return executeNested(existing, work);

        RuntimeException lastRuntime = null;
        SQLException lastSql = null;
        for (int attempt = 1; attempt <= WRITE_RETRY_ATTEMPTS; attempt++) {
            try {
                return runTransactionAttempt(opener, work);
            } catch (SQLException failure) {
                lastSql = failure;
                waitOrFailSql(failure, attempt);
            } catch (RuntimeException failure) {
                lastRuntime = failure;
                waitOrFailRuntime(failure, attempt);
            }
        }
        if (lastRuntime != null) throw lastRuntime;
        throw new IllegalStateException("历史事务失败", lastSql);
    }

    private <T> T executeNested(TransactionScope existing, Supplier<T> work) {
        try {
            return work.get();
        } catch (RuntimeException | Error failure) {
            existing.setRollbackOnly(true);
            throw failure;
        }
    }

    private <T> T runTransactionAttempt(ConnectionOpener opener, Supplier<T> work) throws SQLException {
        try (Connection connection = opener.open(); Statement statement = connection.createStatement()) {
            statement.execute("BEGIN IMMEDIATE");
            return executeInScope(connection, statement, work);
        }
    }

    private <T> T executeInScope(Connection connection, Statement statement, Supplier<T> work) throws SQLException {
        TransactionScope scope = new TransactionScope(connection);
        currentScope.set(scope);
        try {
            T result = work.get();
            Checks.isTrue(!scope.isRollbackOnly(), () -> new IllegalStateException("事务已标记回滚，不能提交部分历史修改"));
            statement.execute("COMMIT");
            return result;
        } catch (RuntimeException | Error | SQLException failure) {
            rollbackQuietly(statement, failure);
            throw failure;
        } finally {
            currentScope.remove();
        }
    }

    private static void rollbackQuietly(Statement statement, Throwable failure) {
        try {
            statement.execute("ROLLBACK");
        } catch (SQLException rollback) {
            failure.addSuppressed(rollback);
        }
    }

    private static void waitOrFailSql(SQLException failure, int attempt) {
        Checks.isTrue(SqliteRecoveryHelper.isBusy(failure) && attempt < WRITE_RETRY_ATTEMPTS,
            () -> new IllegalStateException("历史事务失败", failure));
        if (!sleepBeforeRetry(attempt)) throw new IllegalStateException("历史事务等待锁时被中断", failure);
    }

    private static void waitOrFailRuntime(RuntimeException failure, int attempt) {
        if (!SqliteRecoveryHelper.isBusy(failure) || attempt >= WRITE_RETRY_ATTEMPTS) throw failure;
        if (!sleepBeforeRetry(attempt)) throw failure;
    }

    /** 按重试序号执行退避休眠；若线程被中断则恢复中断标志并返回 false */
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

    private static Connection wrapTransactionConnection(TransactionScope scope) {
        return (Connection)Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "close", "commit" -> null;
                case "setAutoCommit" -> {
                    Checks.isTrue(!Boolean.TRUE.equals(args[0]), () -> new SQLException("不能在共享事务中开启自动提交"));
                    yield null;
                }
                case "rollback" -> {
                    scope.setRollbackOnly(true);
                    yield null;
                }
                default -> {
                    try {
                        yield method.invoke(scope.getConnection(), args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                }
            });
    }
}
