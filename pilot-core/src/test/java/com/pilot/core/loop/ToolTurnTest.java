package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;

class ToolTurnTest {
    private static ToolCall call(String id) {
        return new ToolCall(id, "read_file", Map.of("path", "a.txt"));
    }

    @Test
    void skipCallsFillsEveryRemainingToolResult() {
        List<Message> messages = new ArrayList<>();
        List<ToolCall> calls = List.of(call("c1"), call("c2"), call("c3"));

        ToolTurn.skipCalls(messages, calls, 1, "用户已纠正当前任务，本次调用未执行。");

        assertEquals(2, messages.size());
        assertEquals("tool", messages.getFirst().role());
        assertEquals("c2", messages.getFirst().toolCallId());
        assertEquals("c3", messages.getLast().toolCallId());
        assertTrue(messages.getFirst().content().contains("用户已纠正"));
    }

    @Test
    void skipCallsFromTheEndAddsNothing() {
        List<Message> messages = new ArrayList<>();

        ToolTurn.skipCalls(messages, List.of(call("c1")), 1, "未执行");

        assertTrue(messages.isEmpty());
    }
}
