package com.pilot.core.runtime.bootstrap;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;

/**
 * 跨窗口与跨进程的环境安装文件锁，异常和中断时自动释放文件句柄
 * <p>
 * 供 JEP 458 源码直启编译，须保持零外部依赖，仅使用 JDK 内置 API。
 */
class BootstrapLock implements AutoCloseable {

    private static final long POLL_INTERVAL_MS = 100L; // 锁竞争时的轮询间隔（毫秒）

    private final FileChannel channel; // 锁文件通道
    private final FileLock lock; // 持有的操作系统文件锁

    private BootstrapLock(FileChannel channel, FileLock lock) {
        this.channel = channel;
        this.lock = lock;
    }

    /**
     * 在指定超时时间内获取排他文件锁；超时或被中断时关闭通道并抛出异常
     */
    static BootstrapLock acquire(Path file, Duration timeout) throws Exception {
        Files.createDirectories(file.getParent());
        FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            return new BootstrapLock(channel, awaitLock(channel, deadline));
        } catch (Exception e) {
            channel.close();
            throw e;
        }
    }

    // 在截止时间前按 100ms 间隔轮询抢占排他文件锁，超时直接报错不无限挂起
    private static FileLock awaitLock(FileChannel channel, long deadline) throws Exception {
        while (System.nanoTime() < deadline) {
            FileLock lock = tryLockOnce(channel);
            if (lock != null) return lock;
            Thread.sleep(POLL_INTERVAL_MS);
        }
        throw new IOException("等待另一个环境准备进程超时");
    }

    // 非阻塞尝试加锁一次，同 JVM 重入冲突转为返回 null 交给上层轮询等待
    private static FileLock tryLockOnce(FileChannel channel) throws IOException {
        try {
            return channel.tryLock();
        } catch (OverlappingFileLockException e) {
            // 同一 JVM 的另一个窗口拥有此锁，等待其释放后重试
            return null;
        }
    }

    @Override
    public void close() throws IOException {
        try {
            lock.release();
        } finally {
            channel.close();
        }
    }
}
