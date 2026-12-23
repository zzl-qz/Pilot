package com.pilot.core.tool;

import com.pilot.core.message.ToolCall;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 工具实现公共助手：证据脱敏、参数取值、路径解析与有序参数签名
 */
public final class ToolSupport {

    private ToolSupport() {
    }

    /**
     * 工具观察写入事件或复核上下文前统一脱敏
     */
    public static String scrubEvidence(String text) {
        return SecretScrubber.scrub(text);
    }

    public static String evidencePreview(String text, int maxChars) {
        return Texts.oneLine(scrubEvidence(text), maxChars);
    }

    /**
     * 读取字符串参数，空白视为未提供
     */
    public static String stringArg(Map<String, Object> args, String name) {
        Object value = args == null ? null : args.get(name);
        if (value == null) {
            return null;
        }
        String text = value.toString().strip();
        return text.isEmpty() ? null : text;
    }

    /**
     * 解析单文件工具用于记录改动的工作区展示路径
     */
    public static String changedWorkspacePath(PathValidator paths, ToolCall call) {
        String rawPath = stringArg(call == null ? null : call.args(), "path");
        if (rawPath == null) {
            return null;
        }
        try {
            return paths.display(paths.resolve(rawPath));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 生成键有序的参数签名（空值按 nullValue 占位）
     */
    public static String argumentSignature(Object value, String nullValue) {
        return argumentSignature(value, item -> Objects.toString(item, nullValue));
    }

    /**
     * 按调用方给定的标量渲染规则生成参数签名，供跨包（如工具调用账本）复用同一套键排序
     */
    public static String argumentSignature(Object value, Function<Object, String> scalar) {
        if (value instanceof Map<?, ?> map) {
            return map.entrySet().stream()
                    .sorted(Comparator.comparing(entry -> String.valueOf(entry.getKey())))
                    .map(entry -> entry.getKey() + "=" + argumentSignature(entry.getValue(), scalar))
                    .collect(Collectors.joining(",", "{", "}"));
        }
        if (value instanceof List<?> list) {
            return list.stream()
                    .map(item -> argumentSignature(item, scalar))
                    .collect(Collectors.joining(",", "[", "]"));
        }
        return scalar.apply(value);
    }
}
