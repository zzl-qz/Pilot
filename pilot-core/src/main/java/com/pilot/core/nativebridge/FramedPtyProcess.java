package com.pilot.core.nativebridge;

import com.pilot.kit.util.Checks;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 封装 pilot-exec pty --framed 子进程的透明 Process 视图
 * <p>
 * 写入 getOutputStream() 时自动按 1 MiB 上限分片编码为二进制数据帧（0x01 + u32 + payload）；
 * resize(cols, rows) 直接发送 5 字节窗口尺寸帧（0x02 + u16 cols + u16 rows），实现 0ms 即时 resize；
 * getInputStream() 直接透传 PTY 原始输出流，零额外拷贝。
 */
@Slf4j
public class FramedPtyProcess extends Process {

    private static final int FRAME_DATA = 0x01; // 数据帧类型标记
    private static final int FRAME_RESIZE = 0x02; // 窗口尺寸控制帧标记
    private static final int FRAME_EOF = 0x03; // 输入结束帧标记
    private static final int MAX_FRAME_CHUNK_BYTES = 1024 * 1024; // 单帧最大载荷（1 MiB）

    private final Process delegate; // 底层 pilot-exec 子进程
    private final OutputStream rawOut; // 子进程原始标准输入流
    private final Object writeLock = new Object(); // 数据帧与 resize 帧互斥写锁
    private final OutputStream framedOut; // 对外暴露的帧编码输出流
    private boolean closed; // 输入流是否已关闭

    FramedPtyProcess(Process delegate) {
        this.delegate = Checks.isNotNull(delegate, "delegate 不能为空");
        this.rawOut = delegate.getOutputStream();
        this.framedOut = new FramedOutputStream();
    }

    /**
     * 即时同步三端 PTY/ConPTY 窗口尺寸（线程安全，与输入流互斥写帧）
     */
    public void resize(int cols, int rows) throws IOException {
        // 先把行列夹紧到安全范围，再持写锁发 5 字节大端控制帧（避免与输入数据帧写串字节）
        int safeCols = Math.clamp(cols, 20, 400);
        int safeRows = Math.clamp(rows, 5, 200);
        synchronized (writeLock) {
            if (closed || !delegate.isAlive()) {
                return;
            }
            byte[] frame = new byte[] {
                    FRAME_RESIZE,
                    (byte) ((safeCols >> 8) & 0xFF),
                    (byte) (safeCols & 0xFF),
                    (byte) ((safeRows >> 8) & 0xFF),
                    (byte) (safeRows & 0xFF)
            };
            rawOut.write(frame);
            rawOut.flush();
        }
    }

    @Override
    public OutputStream getOutputStream() {
        return framedOut;
    }

    @Override
    public InputStream getInputStream() {
        return delegate.getInputStream();
    }

    @Override
    public InputStream getErrorStream() {
        return delegate.getErrorStream();
    }

    @Override
    public int waitFor() throws InterruptedException {
        return delegate.waitFor();
    }

    @Override
    public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
        return delegate.waitFor(timeout, unit);
    }

    @Override
    public int exitValue() {
        return delegate.exitValue();
    }

    @Override
    public void destroy() {
        delegate.destroy();
    }

    @Override
    public Process destroyForcibly() {
        return delegate.destroyForcibly();
    }

    @Override
    public boolean isAlive() {
        return delegate.isAlive();
    }

    @Override
    public long pid() {
        return delegate.pid();
    }

    @Override
    public ProcessHandle toHandle() {
        return delegate.toHandle();
    }

    @Override
    public ProcessHandle.Info info() {
        return delegate.info();
    }

    @Override
    public boolean supportsNormalTermination() {
        return delegate.supportsNormalTermination();
    }

    @Override
    public CompletableFuture<Process> onExit() {
        return delegate.onExit().thenApply(ignored -> this);
    }

    private class FramedOutputStream extends OutputStream {

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        // 按 1 MiB 切片封装为数据帧（0x01 + 4 字节大端长度 + 载荷），持锁写入防止与 resize 帧交错
        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, b.length);
            if (len == 0) {
                return;
            }
            synchronized (writeLock) {
                if (closed) {
                    throw new IOException("PTY stdin stream closed");
                }

                // 超过 1 MiB 的大块粘贴输入拆成多帧顺序写完，最后统一 flush
                int cursor = off;
                int remaining = len;
                while (remaining > 0) {
                    int chunk = Math.min(remaining, MAX_FRAME_CHUNK_BYTES);
                    byte[] header = new byte[] {
                            FRAME_DATA,
                            (byte) ((chunk >> 24) & 0xFF),
                            (byte) ((chunk >> 16) & 0xFF),
                            (byte) ((chunk >> 8) & 0xFF),
                            (byte) (chunk & 0xFF)
                    };
                    rawOut.write(header);
                    rawOut.write(b, cursor, chunk);
                    cursor += chunk;
                    remaining -= chunk;
                }
                rawOut.flush();
            }
        }

        @Override
        public void flush() throws IOException {
            synchronized (writeLock) {
                if (!closed) {
                    rawOut.flush();
                }
            }
        }

        // 先尽力发 1 字节 FRAME_EOF 通知远端关闭 PTY 输入，再关闭底层管道
        @Override
        public void close() throws IOException {
            synchronized (writeLock) {
                if (closed) return;
                closed = true;
                try {
                    rawOut.write(FRAME_EOF);
                    rawOut.flush();
                } catch (IOException ignored) {
                    log.trace("关闭 PTY 帧输入流时忽略 EOF 写入失败：{}", ignored.getMessage());
                } finally {
                    rawOut.close();
                }
            }
        }
    }
}
