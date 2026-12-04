package com.pilot.core.event;

import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.pilot.core.block.AssistantBlock;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.block.AssistantBlockToolCall;

/**
 * 持久化助手块事件（协议 v2）：承载块增量、定稿全文或重试作废审计。
 * 定稿事件（{@code settled=true}）携带完整内容，供搜索、导出、书签和历史回放直接消费。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AssistantBlockEvent(String blockId, int ordinal, AssistantBlockKind kind, int revision, String delta,
    String text, AssistantBlockToolCall toolCall, boolean settled, Boolean aborted,
    AssistantBlockPhase phase) implements SessionEvent {

    public AssistantBlockEvent {
        if (blockId == null || blockId.isBlank()) {
            throw new IllegalArgumentException("blockId must not be blank");
        }
        if (ordinal < 0) {
            throw new IllegalArgumentException("ordinal must not be negative");
        }
        Objects.requireNonNull(kind, "kind must not be null");
        if (revision < 1) {
            throw new IllegalArgumentException("revision must start at 1");
        }
        boolean isAborted = Boolean.TRUE.equals(aborted);
        if (kind == AssistantBlockKind.TOOL && !isAborted) {
            Objects.requireNonNull(toolCall, "toolCall must not be null for tool block");
        }
        if (settled && kind != AssistantBlockKind.TOOL && text == null) {
            text = "";
        }
    }

    public static AssistantBlockEvent settledText(String blockId, int ordinal, int revision, String text,
        AssistantBlockPhase phase) {
        return new AssistantBlockEvent(blockId, ordinal, AssistantBlockKind.TEXT, revision, null,
            text == null ? "" : text, null, true, null, phase);
    }

    public static AssistantBlockEvent settledReasoning(String blockId, int ordinal, int revision, String text) {
        return new AssistantBlockEvent(blockId, ordinal, AssistantBlockKind.REASONING, revision, null,
            text == null ? "" : text, null, true, null, null);
    }

    public static AssistantBlockEvent settledTool(String blockId, int ordinal, int revision,
        AssistantBlockToolCall toolCall) {
        return new AssistantBlockEvent(blockId, ordinal, AssistantBlockKind.TOOL, revision, null, null, toolCall, true,
            null, null);
    }

    public static AssistantBlockEvent aborted(String blockId, int ordinal, AssistantBlockKind kind, int revision) {
        return new AssistantBlockEvent(blockId, ordinal, kind, revision, null, null, null, false, Boolean.TRUE, null);
    }

    public AssistantBlock toBlock() {
        return new AssistantBlock(blockId, ordinal, kind, revision, settled, aborted, phase,
            kind == AssistantBlockKind.TOOL ? null : text != null ? text : delta == null ? "" : delta, toolCall,
            AssistantBlock.PROVENANCE_STREAMED);
    }

    @JsonIgnore
    public boolean isAborted() {
        return Boolean.TRUE.equals(aborted);
    }

    @Override
    public EventType type() {
        return EventType.ASSISTANT_BLOCK;
    }

    @Override
    public int protocolVersion() {
        return 2;
    }
}
