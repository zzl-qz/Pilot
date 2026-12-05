package com.pilot.core.block;

import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;

/** 助手消息的有序类型化块快照，用于实时恢复、物化存储与跨端一致渲染。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonAutoDetect(isGetterVisibility = JsonAutoDetect.Visibility.NONE)
public record AssistantBlock(String blockId, int ordinal, AssistantBlockKind kind, int revision, boolean settled,
    Boolean aborted, AssistantBlockPhase phase, String text, AssistantBlockToolCall toolCall, String provenance) {

    public static final String PROVENANCE_STREAMED = "streamed";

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
        Checks.isTrue(!(ordinal < 0), () -> new IllegalArgumentException("ordinal must not be negative"));
        Objects.requireNonNull(kind, "kind must not be null");
        Checks.isTrue(!(revision < 1), () -> new IllegalArgumentException("revision must start at 1"));
    }

    public boolean isAborted() {
        return Boolean.TRUE.equals(aborted);
    }

    public boolean isFinalText() {
        return kind == AssistantBlockKind.TEXT && !isAborted() && phase != AssistantBlockPhase.COMMENTARY;
    }

    public boolean isCommentary() {
        return kind == AssistantBlockKind.TEXT && !isAborted() && phase == AssistantBlockPhase.COMMENTARY;
    }
}
