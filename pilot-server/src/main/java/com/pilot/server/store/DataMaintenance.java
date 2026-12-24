package com.pilot.server.store;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import com.pilot.kit.util.Checks;

/**
 * 跨数据库与文件的维护窗口协调锁：普通存储活动持共享读锁，备份/恢复等独占维护持写锁排空
 */
public class DataMaintenance {

    /** 维护锁作用域，关闭时自动释放对应读写锁 */
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    /** 存储正处于维护窗口、故障锁定或排空超时时抛出的忙态异常 */
    public static class Busy extends IllegalStateException {

        public Busy(String message) {
            super(message);
        }
    }

    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock(true); // 公平读写锁：普通活动持读锁，独占维护持写锁
    private volatile String blocked; // 故障锁死原因（非空时拒绝一切新活动并保留现场）

    /** 文件恢复冲突时停止后续存储活动，保留现场等待重启恢复 */
    public void block(String reason) {
        blocked = reason == null || reason.isBlank() ? "存储维护锁定中，请重启后重试" : reason;
    }

    /** 校验当前存储未被故障锁死，否则立即抛出 Busy */
    public void requireHealthy() {
        Checks.isTrue(blocked == null, () -> new Busy(blocked));
    }

    /** 进入常规存储活动（阻塞获取读锁并在拿锁后复检健康状态） */
    public Scope activity() {
        requireHealthy();
        lock.readLock().lock();
        return checkedScope(lock.readLock());
    }

    /** 非阻塞尝试进入常规存储活动；若处于维护窗口或已被锁定则返回 null */
    public Scope tryActivity() {
        if (blocked != null) {
            return null;
        }
        try {
            // 普通请求不能一直等维护结束，拿不到锁就交给调用方稍后重试。
            if (!lock.readLock().tryLock(0, TimeUnit.NANOSECONDS)) {
                return null;
            }
            try {
                // 等到拿锁时可能已经因为恢复失败暂停访问，需要再检查一遍。
                return checkedScope(lock.readLock());
            } catch (Busy unavailable) {
                return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** 在存储空闲可用时执行给定回调，否则跳过 */
    public void whenAvailable(Runnable action) {
        try (Scope scope = tryActivity()) {
            if (scope != null) {
                action.run();
            }
        }
    }

    /** 在给定超时内排空所有进行中活动并获取独占维护写锁 */
    public Scope exclusive(Duration timeout) {
        requireHealthy();
        // 自己还占着读锁就去等写锁，会把自己也挡在外面。
        Checks.isTrue(lock.getReadHoldCount() <= 0 || lock.isWriteLockedByCurrentThread(),
            () -> new Busy("当前操作尚未结束，请稍后进入维护"));
        Duration wait = timeout == null || timeout.isNegative() ? Duration.ZERO : timeout;
        try {
            // 等现有请求退出的时间有限，超时由调用方决定何时再试。
            if (lock.writeLock().tryLock(wait.toNanos(), TimeUnit.NANOSECONDS)) {
                return checkedScope(lock.writeLock());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Busy("维护已中断，请重试");
        }
        throw new Busy("仍有任务或写入正在进行，请等操作结束后重试");
    }

    /** 拿到锁后如果发现数据不可用，抛错前必须把刚拿的锁放回去。 */
    private Scope checkedScope(Lock acquired) {
        try {
            requireHealthy();
            return acquired::unlock;
        } catch (Busy unavailable) {
            acquired.unlock();
            throw unavailable;
        }
    }
}
