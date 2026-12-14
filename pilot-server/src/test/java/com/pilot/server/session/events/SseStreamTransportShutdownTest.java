package com.pilot.server.session.events;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

/** 验证容器发出 ContextClosedEvent 时 SseStreamTransport 立即释放活跃 SSE 流，避免优雅停机空等。 */
class SseStreamTransportShutdownTest {

    @Test
    void onContextClosedClosesAllRegisteredStreamsOnceAndIsolatesFailures() {
        SseStreamTransport transport = new SseStreamTransport();
        AtomicInteger closed = new AtomicInteger();
        AutoCloseable okStream = closed::incrementAndGet;
        AutoCloseable failingStream = () -> {
            closed.incrementAndGet();
            throw new IllegalStateException("already closed");
        };

        transport.register(okStream);
        transport.register(failingStream);

        transport.onContextClosed();
        assertEquals(2, closed.get(), "所有已登记的活跃 SSE 流应在 ContextClosedEvent 时立即关闭");

        // 幂等：重复调用不会重复关闭已移除的流
        transport.onContextClosed();
        assertEquals(2, closed.get());
        transport.shutdown();
    }
}
