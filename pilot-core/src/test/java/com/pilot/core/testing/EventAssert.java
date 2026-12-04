package com.pilot.core.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.EventType;
import com.pilot.core.event.SessionEvent;

/** 事件序列测试断言工具（P1）：统一校验事件类型顺序、过滤用量事件及持久化序号严格单调递增。 */
public final class EventAssert {
    private EventAssert() {
    }

    public static List<EventType> types(List<SessionEvent> events) {
        return events.stream().map(SessionEvent::type).toList();
    }

    public static List<EventType> typesWithoutUsage(List<SessionEvent> events) {
        return events.stream().map(SessionEvent::type)
            .filter(type -> type != EventType.RUN_USAGE_UPDATED && type != EventType.MODEL_REQUEST_COMPLETED).toList();
    }

    public static void assertOrder(List<SessionEvent> events, EventType... expected) {
        assertEquals(List.of(expected), typesWithoutUsage(events));
    }

    public static void assertContainsType(List<SessionEvent> events, EventType expected) {
        assertTrue(events.stream().anyMatch(e -> e.type() == expected),
            "期望事件序列包含 " + expected + "，实际为 " + types(events));
    }

    public static void assertNoType(List<SessionEvent> events, EventType forbidden) {
        assertFalse(events.stream().anyMatch(e -> e.type() == forbidden),
            "事件序列不应包含 " + forbidden + "，实际为 " + types(events));
    }

    public static void assertMonotonicSequences(List<EventEnvelope> envelopes) {
        long previous = 0;
        for (EventEnvelope envelope : envelopes) {
            assertTrue(envelope.sequence() > previous, "事件序号必须严格递增：prev=" + previous + ", cur=" + envelope.sequence());
            previous = envelope.sequence();
        }
    }
}
