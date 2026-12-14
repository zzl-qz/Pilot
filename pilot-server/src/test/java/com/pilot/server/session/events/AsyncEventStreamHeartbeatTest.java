package com.pilot.server.session.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * 验证 {@link AsyncEventStream} 心跳发出命名 SSE 事件（而非被浏览器 EventSource 吞掉的注释帧），
 * 并确保不覆盖 {@code Last-Event-ID}、遵守节流周期且心跳异常时正确关闭流。
 */
class AsyncEventStreamHeartbeatTest {

    private final SseStreamTransport transport = new SseStreamTransport();

    @AfterEach
    void tearDown() {
        transport.shutdown();
    }

    @Test
    void emitsNamedHeartbeatEventFrameWithoutLastEventIdAndThrottlesByInterval() throws Exception {
        CapturingOutputStream output = new CapturingOutputStream();
        AtomicInteger callbackCount = new AtomicInteger();
        CountDownLatch firstBeat = new CountDownLatch(1);
        CountDownLatch secondBeat = new CountDownLatch(2);
        AsyncEventStream stream = openStream(output, () -> {
            callbackCount.incrementAndGet();
            firstBeat.countDown();
            secondBeat.countDown();
        }, () -> {
        });

        try {
            long firstTick = System.nanoTime() + AsyncEventStream.HEARTBEAT_INTERVAL_NANOS + 1_000_000L;
            stream.checkAt(firstTick);
            assertTrue(firstBeat.await(3, TimeUnit.SECONDS), "到达心跳间隔后应触发首次心跳");
            waitForOutput(output, "event:heartbeat\ndata:{}\n\n");

            String firstPayload = output.text();
            assertEquals("event:heartbeat\ndata:{}\n\n", firstPayload);
            assertFalse(firstPayload.startsWith(":"), "不能发会被浏览器 EventSource 忽略的 SSE 注释帧");
            assertFalse(firstPayload.contains("id:"), "心跳帧不能带 id: 字段以免覆盖前端 Last-Event-ID");

            // 未满下一次心跳间隔，不应重复发送
            stream.checkAt(firstTick + AsyncEventStream.HEARTBEAT_INTERVAL_NANOS / 2);
            Thread.sleep(50);
            assertEquals(1, callbackCount.get());
            assertEquals("event:heartbeat\ndata:{}\n\n", output.text());

            // 满下一次心跳间隔，发出第二次心跳
            stream.checkAt(firstTick + AsyncEventStream.HEARTBEAT_INTERVAL_NANOS + 1_000_000L);
            assertTrue(secondBeat.await(3, TimeUnit.SECONDS), "到达第二个心跳间隔后应再次触发心跳");
            waitForOutput(output, "event:heartbeat\ndata:{}\n\nevent:heartbeat\ndata:{}\n\n");
            assertEquals(2, callbackCount.get());
        } finally {
            stream.close();
        }
    }

    @Test
    void heartbeatCallbackFailureTerminatesStreamAndRunsOnClosed() throws Exception {
        CapturingOutputStream output = new CapturingOutputStream();
        CountDownLatch closedLatch = new CountDownLatch(1);
        AsyncEventStream stream = openStream(output, () -> {
            throw new IllegalStateException("heartbeat probe failed");
        }, closedLatch::countDown);

        try {
            stream.checkAt(System.nanoTime() + AsyncEventStream.HEARTBEAT_INTERVAL_NANOS + 1_000_000L);
            assertTrue(closedLatch.await(3, TimeUnit.SECONDS), "心跳回调抛异常后应触发 onClosed");
            assertTrue(stream.isClosed(), "心跳失败后流应标记为已关闭");
            assertEquals("", output.text(), "心跳回调失败时不应再写出心跳帧");
        } finally {
            stream.close();
        }
    }

    private AsyncEventStream openStream(CapturingOutputStream output, Runnable heartbeat, Runnable onClosed)
        throws IOException {
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        AsyncContext asyncContext = mock(AsyncContext.class);
        when(request.startAsync()).thenReturn(asyncContext);
        when(response.getOutputStream()).thenReturn(output);
        AsyncEventStream stream =
            new AsyncEventStream(transport, request, response, 65536, Duration.ofSeconds(5), onClosed, heartbeat);
        output.notifyWritable();
        return stream;
    }

    private static void waitForOutput(CapturingOutputStream output, String expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            if (expected.equals(output.text())) {
                return;
            }
            Thread.sleep(10);
        }
        assertEquals(expected, output.text());
    }

    private static final class CapturingOutputStream extends ServletOutputStream {
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final AtomicReference<WriteListener> listener = new AtomicReference<>();

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setWriteListener(WriteListener writeListener) {
            listener.set(writeListener);
        }

        void notifyWritable() throws IOException {
            WriteListener current = listener.get();
            if (current != null) {
                current.onWritePossible();
            }
        }

        @Override
        public synchronized void write(int b) {
            buffer.write(b);
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) {
            buffer.write(b, off, len);
        }

        synchronized String text() {
            return buffer.toString(StandardCharsets.UTF_8);
        }
    }
}
