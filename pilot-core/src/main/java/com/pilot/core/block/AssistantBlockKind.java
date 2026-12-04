package com.pilot.core.block;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/** 助手消息块类型：正文、推理思考与工具调用按出现顺序统一建模。 */
public enum AssistantBlockKind {
    TEXT("text"), REASONING("reasoning"), TOOL("tool");

    private final String wireName;

    AssistantBlockKind(String wireName) {
        this.wireName = wireName;
    }

    @JsonValue
    public String wireName() {
        return wireName;
    }

    @JsonCreator
    public static AssistantBlockKind fromWire(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("block kind must not be blank");
        }
        return switch (raw.strip().toLowerCase()) {
            case "text" -> TEXT;
            case "reasoning" -> REASONING;
            case "tool", "tool-call" -> TOOL;
            default -> throw new IllegalArgumentException("unsupported assistant block kind: " + raw);
        };
    }
}
