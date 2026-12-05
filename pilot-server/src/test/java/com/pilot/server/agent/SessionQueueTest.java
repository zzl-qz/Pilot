package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import com.pilot.server.run.RunStarter;
import com.pilot.server.store.QueuedMessageRepository;

class SessionQueueTest {
    private final QueuedMessageRepository repository = new QueuedMessageRepository();
    private final AtomicBoolean active = new AtomicBoolean(true);
    private final SessionQueue queue = new SessionQueue(repository, sessionId -> active.get());

    @Test
    void enqueueOnlyAcceptsWhenTheSessionHasAnActiveRun() {
        active.set(false);
        assertFalse(queue.enqueue("s", raw("ignored")));
        assertEquals(List.of(), repository.load("s"));

        active.set(true);
        assertTrue(queue.enqueue("s", raw("hello")));
        assertEquals(List.of("hello"), queue.contents("s"));
        assertEquals(1, queue.messages("s").size());
    }

    @Test
    void updateChecksTheRevisionBeforeApplyingTheEdit() {
        queue.enqueue("s", raw("a"));
        String revision = RunStarter.queueRevision(queue.messages("s"));

        assertFalse(queue.update("s", "stale", items -> {
            items.clear();
            return true;
        }));
        assertTrue(queue.update("s", revision, items -> {
            items.add(raw("b"));
            return true;
        }));
        assertEquals(List.of("a", "b"), queue.contents("s"));
    }

    @Test
    void steeringAndHoldStateStayInTheRepository() {
        queue.saveSteering("s", List.of(raw("steer")));
        assertEquals(List.of(raw("steer")), queue.steering("s"));

        queue.setHeld("s", true);
        assertTrue(queue.held("s"));
        queue.clearHold("s");
        assertFalse(queue.held("s"));
    }

    private static String raw(String content) {
        return QueuedMessageCodec.encode(new RunStarter.QueuedMessage(content, List.of(), List.of()));
    }
}
