package com.pilot.core.event;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.pilot.core.block.AssistantBlock;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.block.AssistantBlockToolCall;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 临时助手块预览事件：不落库，仅推给实时订阅者并进入实时快照缓存
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonAutoDetect(isGetterVisibility = JsonAutoDetect.Visibility.NONE)
public record AssistantBlockPreview(
        String blockId,
        int ordinal,
        AssistantBlockKind kind,
        int revision,
        String delta,
        AssistantBlockToolCall toolCall,
        Boolean reset,
        AssistantBlockPhase phase) implements SessionEvent {

    public AssistantBlockPreview {
        AssistantBlock.validateHeader(blockId, ordinal, kind, revision);
        boolean isReset = Boolean.TRUE.equals(reset);
        if (kind == AssistantBlockKind.TOOL && !isReset) {
            // 对抗测试契约要求非重置的 tool 块预览缺少 toolCall 时抛出 NullPointerException
            Checks.isNotNull(toolCall, () -> new NullPointerException("tool 块预览的 toolCall 不能为空"));
        }
        if (kind != AssistantBlockKind.TOOL && delta == null) {
            delta = "";
        }
    }

    public static AssistantBlockPreview textDelta(
            String blockId, int ordinal, int revision, String delta, AssistantBlockPhase phase) {
        return new AssistantBlockPreview(
                blockId, ordinal, AssistantBlockKind.TEXT, revision, Copies.text(delta), null, null, phase);
    }

    public static AssistantBlockPreview reasoningDelta(String blockId, int ordinal, int revision, String delta) {
        return new AssistantBlockPreview(
                blockId, ordinal, AssistantBlockKind.REASONING, revision, Copies.text(delta), null, null, null);
    }

    public static AssistantBlockPreview toolUpdate(
            String blockId, int ordinal, int revision, AssistantBlockToolCall toolCall) {
        return new AssistantBlockPreview(
                blockId, ordinal, AssistantBlockKind.TOOL, revision, null, toolCall, null, null);
    }

    public static AssistantBlockPreview resetBlock(String blockId, int ordinal, AssistantBlockKind kind, int revision) {
        return new AssistantBlockPreview(
                blockId, ordinal, kind, revision, kind == AssistantBlockKind.TOOL ? null : "", null, Boolean.TRUE,
                null);
    }

    public boolean isReset() {
        return Boolean.TRUE.equals(reset);
    }

    @Override
    public EventType type() {
        return EventType.ASSISTANT_BLOCK_PREVIEW;
    }
}
