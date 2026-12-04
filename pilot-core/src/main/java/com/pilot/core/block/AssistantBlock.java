package com.pilot.core.block;

import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.pilot.core.util.Texts;

/** 助手消息的有序类型化块快照，用于实时恢复、物化存储与跨端一致渲染。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AssistantBlock(String blockId, int ordinal, AssistantBlockKind kind, int revision, boolean settled,
    Boolean aborted, AssistantBlockPhase phase, String text, AssistantBlockToolCall toolCall, String provenance) {

    public static final String PROVENANCE_STREAMED = "streamed";
    public static final String PROVENANCE_RECONSTRUCTED = "reconstructed";

    public AssistantBlock {
        validateHeader(blockId, ordinal, kind, revision);
        if (kind == AssistantBlockKind.TOOL) {
            Objects.requireNonNull(toolCall, "toolCall must not be null for tool block");
        } else if (text == null) {
            text = "";
        }
        if (provenance != null && provenance.isBlank()) {
            provenance = null;
        }
    }

    /** 统一校验块标识、序号、类型与版本号，供块快照、持久化事件与预览事件共享。 */
    public static void validateHeader(String blockId, int ordinal, AssistantBlockKind kind, int revision) {
        Texts.requireNonBlank(blockId, "blockId must not be blank");
        if (ordinal < 0) {
            throw new IllegalArgumentException("ordinal must not be negative");
        }
        Objects.requireNonNull(kind, "kind must not be null");
        if (revision < 1) {
            throw new IllegalArgumentException("revision must start at 1");
        }
    }

    @JsonIgnore
    public boolean isAborted() {
        return Boolean.TRUE.equals(aborted);
    }

    @JsonIgnore
    public boolean isFinalText() {
        return kind == AssistantBlockKind.TEXT && !isAborted() && phase != AssistantBlockPhase.COMMENTARY;
    }

    @JsonIgnore
    public boolean isCommentary() {
        return kind == AssistantBlockKind.TEXT && !isAborted() && phase == AssistantBlockPhase.COMMENTARY;
    }
}
