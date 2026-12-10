package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.pilot.server.run.RunStarter;
import com.pilot.server.store.QueuedMessageRepository;

class SessionQueueTest {
    @Test
    void encapsulatesLockAcrossForgetAndConcurrentQueueOperations() throws Exception {
        var repo = new QueuedMessageRepository();
        var queue = new SessionQueue(repo, id -> true);
        String sessionId = "ses_race";

        var insideLock = new CountDownLatch(1);
        var releaseLock = new CountDownLatch(1);
        var concurrentOverlap = new AtomicInteger();

        try (var pool = Executors.newFixedThreadPool(3)) {
            Future<?> holder = pool.submit(() -> queue.withLock(sessionId, () -> {
                queue.enqueue(sessionId,
                    QueuedMessageCodec.encode(new RunStarter.QueuedMessage("first", List.of(), List.of())));
                insideLock.countDown();
                try {
                    assertTrue(releaseLock.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));

            assertTrue(insideLock.await(5, TimeUnit.SECONDS));

            // 另一个线程在 forget 后再尝试入队：必须等第一把锁释放，绝不因 forget 丢锁而与持锁线程重叠
            Future<?> forgetter = pool.submit(() -> {
                queue.forget(sessionId);
                if (releaseLock.getCount() > 0) {
                    concurrentOverlap.incrementAndGet();
                }
            });
            Future<?> appender = pool.submit(() -> {
                queue.appendSteering(sessionId,
                    QueuedMessageCodec.encode(new RunStarter.QueuedMessage("steer-1", List.of(), List.of())));
                if (releaseLock.getCount() > 0) {
                    concurrentOverlap.incrementAndGet();
                }
            });

            Thread.sleep(60);
            assertEquals(0, concurrentOverlap.get(), "forget/steering 必须等待同一会话的稳定分段锁释放");
            releaseLock.countDown();
            holder.get(5, TimeUnit.SECONDS);
            forgetter.get(5, TimeUnit.SECONDS);
            appender.get(5, TimeUnit.SECONDS);
        }

        assertEquals(0, concurrentOverlap.get());
        assertTrue(queue.hasSteering(sessionId));
        assertEquals("steer-1", QueuedMessageCodec.decode(queue.pollSteeringRaw(sessionId)).content());
        assertFalse(queue.hasSteering(sessionId));
        assertNull(queue.pollSteeringRaw(sessionId));
    }

    @Test
    void concurrentEnqueueAndUpdateRemainConsistent() throws Exception {
        var repo = new QueuedMessageRepository();
        var queue = new SessionQueue(repo, id -> true);
        String sessionId = "ses_parallel";
        int writers = 8;
        int perWriter = 10;
        var start = new CountDownLatch(1);

        try (var pool = Executors.newFixedThreadPool(writers)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int w = 0; w < writers; w++) {
                int worker = w;
                futures.add(pool.submit(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    for (int i = 0; i < perWriter; i++) {
                        queue.enqueue(sessionId, QueuedMessageCodec
                            .encode(new RunStarter.QueuedMessage("m-" + worker + "-" + i, List.of(), List.of())));
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        }
        assertEquals(writers * perWriter, queue.contents(sessionId).size());
        queue.clear(sessionId);
        assertTrue(queue.contents(sessionId).isEmpty());
    }
}
