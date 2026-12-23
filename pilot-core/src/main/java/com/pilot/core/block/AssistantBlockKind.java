package com.pilot.core.block;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.pilot.kit.util.Checks;

import java.util.Locale;

/**
 * 助手消息块类型：正文、推理思考与工具调用按出现顺序统一建模
 */
public enum AssistantBlockKind {

    TEXT("text"),
    REASONING("reasoning"),
    TOOL("tool");

    private final String wireName; // 序列化协议名

    AssistantBlockKind(String wireName) {
        this.wireName = wireName;
    }

    @JsonValue
    public String wireName() {
        return wireName;
    }

    @JsonCreator
    public static AssistantBlockKind fromWire(String raw) {
        String normalized = Checks.isNotBlank(raw, "块类型不能为空").toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "text" -> TEXT;
            case "reasoning" -> REASONING;
            case "tool", "tool-call" -> TOOL;
            default -> throw new IllegalArgumentException("不支持的助手块类型：" + raw);
        };
    }
}
