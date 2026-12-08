package com.pilot.server.store;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import com.pilot.kit.util.Checks;

/** 跨数据库和文件的操作在同一维护窗口内排空。 */
public final class DataMaintenance {
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock(true);
    private volatile String blocked;

    /** 文件恢复冲突时停止后续存储活动，保留现场等待重启恢复。 */
    public void block(String reason) {
        blocked = reason == null || reason.isBlank() ? "存储维护锁定中，请重启后重试" : reason;
    }

    public void requireHealthy() {
        Checks.isTrue(blocked == null, () -> new Busy(blocked));
    }

    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    public static final class Busy extends IllegalStateException {
        public Busy(String message) {
            super(message);
        }
    }

    public Scope activity() {
        requireHealthy();
        lock.readLock().lock();
        return checkedScope(lock.readLock());
    }

    public Scope tryActivity() {
        if (blocked != null) {
            return null;
        }
        try {
            if (!lock.readLock().tryLock(0, TimeUnit.NANOSECONDS)) {
                return null;
            }
            try {
                return checkedScope(lock.readLock());
            } catch (Busy unavailable) {
                return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private Scope checkedScope(Lock acquired) {
        try {
            requireHealthy();
            return acquired::unlock;
        } catch (Busy unavailable) {
            acquired.unlock();
            throw unavailable;
        }
    }

    public void whenAvailable(Runnable action) {
        try (Scope scope = tryActivity()) {
            if (scope != null) {
                action.run();
            }
        }
    }

    public Scope exclusive(Duration timeout) {
        requireHealthy();
        Checks.isTrue(lock.getReadHoldCount() <= 0 || lock.isWriteLockedByCurrentThread(),
            () -> new Busy("当前操作尚未结束，请稍后进入维护"));
        Duration wait = timeout == null || timeout.isNegative() ? Duration.ZERO : timeout;
        try {
            if (lock.writeLock().tryLock(wait.toNanos(), TimeUnit.NANOSECONDS)) {
                return checkedScope(lock.writeLock());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Busy("维护已中断，请重试");
        }
        throw new Busy("仍有任务或写入正在进行，请等操作结束后重试");
    }
}
