package com.pilot.core.event;

import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.block.AssistantBlockToolCall;

/**
 * 临时助手块预览事件（协议 v2）：不落库，只推给实时订阅者并进入 {@code LiveOutputCache} 快照。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AssistantBlockPreview(String blockId, int ordinal, AssistantBlockKind kind, int revision, String delta,
    AssistantBlockToolCall toolCall, Boolean reset, AssistantBlockPhase phase) implements SessionEvent {

    public AssistantBlockPreview {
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
        boolean isReset = Boolean.TRUE.equals(reset);
        if (kind == AssistantBlockKind.TOOL && !isReset) {
            Objects.requireNonNull(toolCall, "toolCall must not be null for tool block preview");
        }
        if (kind != AssistantBlockKind.TOOL && delta == null) {
            delta = "";
        }
    }

    public static AssistantBlockPreview textDelta(String blockId, int ordinal, int revision, String delta,
        AssistantBlockPhase phase) {
        return new AssistantBlockPreview(blockId, ordinal, AssistantBlockKind.TEXT, revision,
            delta == null ? "" : delta, null, null, phase);
    }

    public static AssistantBlockPreview reasoningDelta(String blockId, int ordinal, int revision, String delta) {
        return new AssistantBlockPreview(blockId, ordinal, AssistantBlockKind.REASONING, revision,
            delta == null ? "" : delta, null, null, null);
    }

    public static AssistantBlockPreview toolUpdate(String blockId, int ordinal, int revision,
        AssistantBlockToolCall toolCall) {
        return new AssistantBlockPreview(blockId, ordinal, AssistantBlockKind.TOOL, revision, null, toolCall, null,
            null);
    }

    public static AssistantBlockPreview resetBlock(String blockId, int ordinal, AssistantBlockKind kind, int revision) {
        return new AssistantBlockPreview(blockId, ordinal, kind, revision, kind == AssistantBlockKind.TOOL ? null : "",
            null, Boolean.TRUE, null);
    }

    @JsonIgnore
    public boolean isReset() {
        return Boolean.TRUE.equals(reset);
    }

    @Override
    public EventType type() {
        return EventType.ASSISTANT_BLOCK_PREVIEW;
    }

    @Override
    public int protocolVersion() {
        return 2;
    }
}
