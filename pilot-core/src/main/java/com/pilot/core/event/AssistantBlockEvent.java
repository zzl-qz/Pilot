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
 * 持久化助手块事件，承载块增量、定稿全文或重试作废审计（settled=true 时携带完整内容）
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonAutoDetect(isGetterVisibility = JsonAutoDetect.Visibility.NONE)
public record AssistantBlockEvent(
        String blockId,
        int ordinal,
        AssistantBlockKind kind,
        int revision,
        String delta,
        String text,
        AssistantBlockToolCall toolCall,
        boolean settled,
        Boolean aborted,
        AssistantBlockPhase phase) implements SessionEvent {

    // 校验块头字段；非作废的 tool 块必须带 toolCall，定稿的文本/思考块把 null 归一成空串
    public AssistantBlockEvent {
        AssistantBlock.validateHeader(blockId, ordinal, kind, revision);
        boolean isAborted = Boolean.TRUE.equals(aborted);
        if (kind == AssistantBlockKind.TOOL && !isAborted) {
            Checks.isNotNull(toolCall, "tool 块的 toolCall 不能为空");
        }
        if (settled && kind != AssistantBlockKind.TOOL && text == null) {
            text = "";
        }
    }

    // 构造已定稿的正文块事件
    public static AssistantBlockEvent settledText(
            String blockId, int ordinal, int revision, String text, AssistantBlockPhase phase) {
        return new AssistantBlockEvent(
                blockId, ordinal, AssistantBlockKind.TEXT, revision, null, Copies.text(text), null, true, null, phase);
    }

    // 构造已定稿的思考过程块事件
    public static AssistantBlockEvent settledReasoning(String blockId, int ordinal, int revision, String text) {
        return new AssistantBlockEvent(
                blockId, ordinal, AssistantBlockKind.REASONING, revision, null, Copies.text(text), null, true, null,
                null);
    }

    // 构造已定稿的工具调用块事件
    public static AssistantBlockEvent settledTool(
            String blockId, int ordinal, int revision, AssistantBlockToolCall toolCall) {
        return new AssistantBlockEvent(
                blockId, ordinal, AssistantBlockKind.TOOL, revision, null, null, toolCall, true, null, null);
    }

    // 构造重试/撤回作废的审计块事件
    public static AssistantBlockEvent aborted(String blockId, int ordinal, AssistantBlockKind kind, int revision) {
        return new AssistantBlockEvent(blockId, ordinal, kind, revision, null, null, null, false, Boolean.TRUE, null);
    }

    // 转成持久化用的 AssistantBlock 实体（非工具块优先取定稿全文，否则取增量片段）
    public AssistantBlock toBlock() {
        String blockText = kind == AssistantBlockKind.TOOL ? null : (text != null ? text : Copies.text(delta));
        return new AssistantBlock(
                blockId, ordinal, kind, revision, settled, aborted, phase, blockText, toolCall,
                AssistantBlock.PROVENANCE_STREAMED);
    }

    public boolean isAborted() {
        return Boolean.TRUE.equals(aborted);
    }

    @Override
    public EventType type() {
        return EventType.ASSISTANT_BLOCK;
    }
}
