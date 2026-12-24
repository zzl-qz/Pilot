package com.pilot.core.block;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.pilot.kit.util.Checks;

/**
 * 助手消息的有序类型化块快照，用于实时恢复、物化存储与跨端一致渲染
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonAutoDetect(isGetterVisibility = JsonAutoDetect.Visibility.NONE)
public record AssistantBlock(
        String blockId,
        int ordinal,
        AssistantBlockKind kind,
        int revision,
        boolean settled,
        Boolean aborted,
        AssistantBlockPhase phase,
        String text,
        AssistantBlockToolCall toolCall,
        String provenance) {

    public static final String PROVENANCE_STREAMED = "streamed"; // 默认来源标记：由本轮流式生成

    // 工具卡片必须能找到对应的调用，文字块还没收到内容时可以先留空
    public AssistantBlock {
        validateHeader(blockId, ordinal, kind, revision);
        if (kind == AssistantBlockKind.TOOL) {
            Checks.isNotNull(toolCall, "tool 块的 toolCall 不能为空");
        } else if (text == null) {
            text = "";
        }
        if (provenance != null && provenance.isBlank()) {
            provenance = null;
        }
    }

    /**
     * 统一校验块标识、序号、类型与版本号，供块快照、持久化事件与预览事件共享
     */
    public static void validateHeader(String blockId, int ordinal, AssistantBlockKind kind, int revision) {
        Checks.isNotBlank(blockId, "blockId 不能为空");
        Checks.isTrue(ordinal >= 0, "ordinal 不能为负数");
        // 对抗测试与上层事件契约要求 kind 缺失时抛出 NullPointerException
        Checks.isNotNull(kind, () -> new NullPointerException("kind 不能为空"));
        Checks.isTrue(revision >= 1, "revision 必须大于等于 1");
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
