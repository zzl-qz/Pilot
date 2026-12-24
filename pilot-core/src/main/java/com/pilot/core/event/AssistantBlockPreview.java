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

    // 校验预览块头；非重置的 tool 预览必须带 toolCall，文本类预览把 null 增量转空串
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

    // 构造流式正文增量预览事件
    public static AssistantBlockPreview textDelta(
            String blockId, int ordinal, int revision, String delta, AssistantBlockPhase phase) {
        return new AssistantBlockPreview(
                blockId, ordinal, AssistantBlockKind.TEXT, revision, Copies.text(delta), null, null, phase);
    }

    // 构造流式思考过程增量预览事件
    public static AssistantBlockPreview reasoningDelta(String blockId, int ordinal, int revision, String delta) {
        return new AssistantBlockPreview(
                blockId, ordinal, AssistantBlockKind.REASONING, revision, Copies.text(delta), null, null, null);
    }

    // 构造工具调用实时状态更新预览事件
    public static AssistantBlockPreview toolUpdate(
            String blockId, int ordinal, int revision, AssistantBlockToolCall toolCall) {
        return new AssistantBlockPreview(
                blockId, ordinal, AssistantBlockKind.TOOL, revision, null, toolCall, null, null);
    }

    // 构造重置块预览事件（流式重试时通知前端清空当前半截内容）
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
