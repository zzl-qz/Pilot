package com.pilot.core.block;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Locale;

/**
 * 正文块在回合中的语义阶段：工具调用前的过程说明，或最终答复
 */
public enum AssistantBlockPhase {

    COMMENTARY("commentary"),
    FINAL("final");

    private final String wireName; // 序列化协议名

    AssistantBlockPhase(String wireName) {
        this.wireName = wireName;
    }

    @JsonValue
    public String wireName() {
        return wireName;
    }

    // 解析阶段协议名；老数据或推理/工具块不带 phase 时允许返回 null
    @JsonCreator
    public static AssistantBlockPhase fromWire(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return switch (raw.strip().toLowerCase(Locale.ROOT)) {
            case "commentary" -> COMMENTARY;
            case "final" -> FINAL;
            default -> throw new IllegalArgumentException("不支持的助手块阶段：" + raw);
        };
    }
}
