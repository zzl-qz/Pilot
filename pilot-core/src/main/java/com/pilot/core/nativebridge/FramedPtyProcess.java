package com.pilot.core.nativebridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 封装 {@code pilot-exec pty --framed} 子进程的透明 {@link Process} 视图：
 * <ul>
 *   <li>{@link #getOutputStream()} 自动把写入字节按 1 MiB 上限分片编码为二进制数据帧（{@code 0x01 + u32 + payload}）；</li>
 *   <li>{@link #resize(int, int)} 直接发送 5 字节窗口尺寸帧（{@code 0x02 + u16 cols + u16 rows}），实现 0ms 即时 resize；</li>
 *   <li>{@link #getInputStream()} 直接透传 PTY 原始输出流，零额外拷贝。</li>
 * </ul>
 */
public final class FramedPtyProcess extends Process {
    private static final Logger LOG = LoggerFactory.getLogger(FramedPtyProcess.class);
    private static final int FRAME_DATA = 0x01;
    private static final int FRAME_RESIZE = 0x02;
    private static final int FRAME_EOF = 0x03;
    private static final int MAX_FRAME_CHUNK_BYTES = 1024 * 1024;

    private final Process delegate;
    private final OutputStream rawOut;
    private final Object writeLock = new Object();
    private final OutputStream framedOut;
    private boolean closed;

    FramedPtyProcess(Process delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
        this.rawOut = delegate.getOutputStream();
        this.framedOut = new FramedOutputStream();
    }

    /** 即时同步三端 PTY/ConPTY 窗口尺寸（线程安全，与输入流互斥写帧）。 */
    public void resize(int cols, int rows) throws IOException {
        int safeCols = Math.clamp(cols, 20, 400);
        int safeRows = Math.clamp(rows, 5, 200);
        synchronized (writeLock) {
            if (closed || !delegate.isAlive()) {
                return;
            }
            byte[] frame = new byte[] {FRAME_RESIZE, (byte)((safeCols >> 8) & 0xFF), (byte)(safeCols & 0xFF),
                (byte)((safeRows >> 8) & 0xFF), (byte)(safeRows & 0xFF)};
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

    private final class FramedOutputStream extends OutputStream {
        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte)b}, 0, 1);
        }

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
                int cursor = off;
                int remaining = len;
                while (remaining > 0) {
                    int chunk = Math.min(remaining, MAX_FRAME_CHUNK_BYTES);
                    byte[] header = new byte[] {FRAME_DATA, (byte)((chunk >> 24) & 0xFF), (byte)((chunk >> 16) & 0xFF),
                        (byte)((chunk >> 8) & 0xFF), (byte)(chunk & 0xFF)};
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

        @Override
        public void close() throws IOException {
            synchronized (writeLock) {
                if (!closed) {
                    closed = true;
                    try {
                        rawOut.write(FRAME_EOF);
                        rawOut.flush();
                    } catch (IOException ignored) {
                        LOG.trace("关闭 PTY 帧输入流时忽略 EOF 写入失败：{}", ignored.getMessage());
                    } finally {
                        rawOut.close();
                    }
                }
            }
        }
    }
}
