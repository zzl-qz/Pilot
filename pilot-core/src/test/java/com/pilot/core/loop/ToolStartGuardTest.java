package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;

class ToolStartGuardTest {
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final AtomicReference<Message> pending = new AtomicReference<>();
    private final ToolStartGuard guard = new ToolStartGuard(cancelled::get, pending::get);

    @Test
    void allowsTheToolWhenNothingIsPending() {
        assertNull(guard.get());
        assertNull(guard.correction());
    }

    @Test
    void blankTextIsNotAUserCorrection() {
        pending.set(Message.user("   "));

        assertNull(guard.get());
        assertNotNull(guard.correction());
        assertFalse(guard.correction().hasInput());
    }

    @Test
    void capturesTheCorrectionThatArrivedBeforeTheSideEffect() {
        Message correction = Message.user("换成另一种做法");
        pending.set(correction);

        assertNotNull(guard.get());
        assertSame(correction, guard.correction());
    }

    @Test
    void cancellationWinsOverPendingInput() {
        cancelled.set(true);
        pending.set(Message.user("纠正"));

        String reason = guard.get();

        assertNotNull(reason);
        assertTrue(reason.contains("暂停") || reason.contains("取消"));
    }
}
