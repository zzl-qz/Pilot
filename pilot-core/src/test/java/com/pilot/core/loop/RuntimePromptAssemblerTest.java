package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;

class RuntimePromptAssemblerTest {
    private final RuntimePromptAssembler assembler = new RuntimePromptAssembler();

    @Test
    void appendsSingleCacheSafeTailUserMessageWithoutMutatingHistory() {
        List<Message> history = new ArrayList<>(List.of(Message.system("稳定系统提示"), Message.user("原始输入")));
        List<Message> request =
            assembler.assemble(new RuntimePromptAssembler.Input(history, "提醒模型", "阶段提示", "[路径规则]\n仅限 src"));

        assertEquals(2, history.size());
        assertEquals(3, request.size());
        assertEquals(1, request.stream().filter(m -> "system".equals(m.role())).count(),
            "运行中途绝不能追加新的 system 消息击穿 KV Cache 前缀");
        Message tail = request.getLast();
        assertEquals("user", tail.role());
        assertTrue(tail.isEphemeralRuntimeContext());
        assertTrue(tail.isInternalUserMessage());
        assertFalse(tail.isRealUserTurn());
        assertTrue(tail.content().contains("阶段提示"));
        assertTrue(tail.content().contains("提醒模型"));
        assertTrue(tail.content().contains("[路径规则]"));
        assertThrows(UnsupportedOperationException.class, () -> request.add(Message.user("禁止修改")));
    }

    @Test
    void splitsGuidanceAndCheckpointIntoCacheSafeEphemeralUserMessages() {
        List<Message> request = assembler.assemble(
            new RuntimePromptAssembler.Input(List.of(), "说明\n\n" + Message.RUNTIME_CHECKPOINT_MARKER + " 收敛", "", ""));

        assertEquals(2, request.size());
        assertEquals(0, request.stream().filter(m -> "system".equals(m.role())).count(), "任何运行时引导或检查点均不得使用 system 角色");
        Message guidance = request.get(0);
        assertEquals("user", guidance.role());
        assertTrue(guidance.isEphemeralRuntimeContext());
        assertTrue(guidance.isInternalUserMessage());
        assertFalse(guidance.isRealUserTurn());
        assertTrue(guidance.content().contains("说明"));
        Message checkpoint = request.get(1);
        assertEquals("user", checkpoint.role());
        assertTrue(checkpoint.isEphemeralRuntimeContext());
        assertTrue(checkpoint.isInternalUserMessage());
        assertFalse(checkpoint.isRealUserTurn());
        assertTrue(checkpoint.content().startsWith(Message.RUNTIME_CHECKPOINT_MARKER + " 收敛"));
    }
}
