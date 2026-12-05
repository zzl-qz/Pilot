package com.pilot.server.interaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.session.SessionService;
import com.pilot.core.tool.runtime.QuestionBroker;

import tools.jackson.databind.json.JsonMapper;

class InteractionHubTest {
    private InteractionHub hub;

    @AfterEach
    void tearDown() {
        if (hub != null) {
            hub.shutdown();
        }
    }

    @Test
    void slowSubscriberDoesNotBlockPublishAndIsEvictedOnQueueOverflow() throws Exception {
        SessionService sessions = new SessionService(Clock.systemUTC());
        String sid = sessions.createSession("慢客户端测试").id();
        hub = new InteractionHub(new InMemoryApprovalBroker(Duration.ofMinutes(5)), new QuestionBroker(), sessions,
            JsonMapper.builder().build(), 8, 8, 16);

        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        BlockingEmitter slow = new BlockingEmitter(slowEntered, releaseSlow);
        RecordingEmitter fast = new RecordingEmitter();

        hub.subscribe(null, slow);
        hub.subscribe(null, fast);
        assertTrue(slowEntered.await(2, TimeUnit.SECONDS), "慢订阅者写线程应已进入发送");
        assertTrue(fast.awaitFrames(1, 2, TimeUnit.SECONDS), "健康订阅者应先收到初始快照");

        long startNanos = System.nanoTime();
        for (int i = 0; i < 6; i++) {
            hub.publishRunAttention(sid, "run_" + i, "done", "COMPLETED", null, "摘要 " + i);
        }
        assertTrue(fast.awaitFrames(7, 2, TimeUnit.SECONDS), "健康订阅者应先消费完第一批 6 条提醒");
        for (int i = 6; i < 12; i++) {
            hub.publishRunAttention(sid, "run_" + i, "done", "COMPLETED", null, "摘要 " + i);
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertTrue(elapsedMs < 1000, "发布事件不得被慢客户端阻塞，实际耗时 " + elapsedMs + "ms");

        assertEquals(1, hub.subscriberCount(), "队满的慢客户端应被驱逐，仅保留健康订阅者");
        assertTrue(slow.completed.get(), "被驱逐的慢客户端应收到完成/关闭信号");
        assertTrue(fast.awaitFrames(13, 2, TimeUnit.SECONDS), "健康订阅者应收到初始快照与全部 12 条提醒");
        releaseSlow.countDown();
    }

    @Test
    void enforcesMaxSubscriberLimitByEvictingOldest() {
        SessionService sessions = new SessionService(Clock.systemUTC());
        hub = new InteractionHub(new InMemoryApprovalBroker(Duration.ofMinutes(5)), new QuestionBroker(), sessions,
            JsonMapper.builder().build(), 3, 16, 16);

        RecordingEmitter e1 = new RecordingEmitter();
        RecordingEmitter e2 = new RecordingEmitter();
        RecordingEmitter e3 = new RecordingEmitter();
        RecordingEmitter e4 = new RecordingEmitter();
        RecordingEmitter e5 = new RecordingEmitter();
        hub.subscribe(null, e1);
        hub.subscribe(null, e2);
        hub.subscribe(null, e3);
        hub.subscribe(null, e4);
        hub.subscribe(null, e5);

        assertEquals(3, hub.subscriberCount(), "订阅总数不得超过上限");
        assertTrue(e1.completed.get());
        assertTrue(e2.completed.get());
        assertFalse(e5.completed.get());
    }

    @Test
    void replaysMissedRunAttentionEventsWithLastEventIdEvenWhenOffline() throws Exception {
        SessionService sessions = new SessionService(Clock.systemUTC());
        String sid = sessions.createSession("断线重连测试").id();
        hub = new InteractionHub(new InMemoryApprovalBroker(Duration.ofMinutes(5)), new QuestionBroker(), sessions,
            JsonMapper.builder().build(), 8, 16, 16);

        // 零在线订阅者期间发布的事件也必须写入重放环形缓冲区
        hub.publishRunAttention(sid, "run_1", "done", "COMPLETED", null, "第一条");
        hub.publishRunAttention(sid, "run_2", "failed", "FAILED", null, "第二条");
        hub.publishRunAttention(sid, "run_3", "attention", "NEED_INPUT", null, "第三条");

        RecordingEmitter reconnected = new RecordingEmitter();
        hub.subscribe("1", reconnected);
        assertTrue(reconnected.awaitFrames(3, 2, TimeUnit.SECONDS), "应收到 1 条初始快照 + 2 条补发提醒");
        List<String> frames = reconnected.frames;
        assertTrue(frames.get(0).contains("interactions.snapshot"), frames.toString());
        assertTrue(frames.get(1).contains("第二条") && frames.get(1).contains("id:2"), frames.toString());
        assertTrue(frames.get(2).contains("第三条") && frames.get(2).contains("id:3"), frames.toString());
        assertTrue(frames.stream().noneMatch(f -> f.contains("第一条")), "已确认的旧事件不得重复补发");

        // 非法或过期 Last-Event-ID 应平滑退化为仅发送当前快照，不抛错
        RecordingEmitter stale = new RecordingEmitter();
        hub.subscribe("9999", stale);
        assertTrue(stale.awaitFrames(1, 2, TimeUnit.SECONDS));
        assertTrue(stale.frames.get(0).contains("interactions.snapshot"));
    }

    private static final class RecordingEmitter extends SseEmitter {
        final CopyOnWriteArrayList<String> frames = new CopyOnWriteArrayList<>();
        final AtomicBoolean completed = new AtomicBoolean(false);

        RecordingEmitter() {
            super(0L);
        }

        @Override
        public void send(SseEventBuilder builder) {
            StringBuilder text = new StringBuilder();
            for (var part : builder.build()) {
                text.append(part.getData());
            }
            frames.add(text.toString());
        }

        @Override
        public void complete() {
            completed.set(true);
        }

        boolean awaitFrames(int expected, long timeout, TimeUnit unit) throws InterruptedException {
            long deadline = System.nanoTime() + unit.toNanos(timeout);
            while (frames.size() < expected && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            return frames.size() >= expected;
        }
    }

    private static final class BlockingEmitter extends SseEmitter {
        final CountDownLatch entered;
        final CountDownLatch release;
        final AtomicBoolean completed = new AtomicBoolean(false);

        BlockingEmitter(CountDownLatch entered, CountDownLatch release) {
            super(0L);
            this.entered = entered;
            this.release = release;
        }

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", interrupted);
            }
        }

        @Override
        public void complete() {
            completed.set(true);
        }
    }
}
