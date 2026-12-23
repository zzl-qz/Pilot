package com.pilot.core.tool;

import com.pilot.core.message.Attachment;
import com.pilot.kit.util.Copies;

import java.util.List;

/**
 * 工具的结构化执行结果
 * <p>
 * {@link #text()} 是回传给模型的正文；改动路径与检查项由执行循环汇总，
 * {@link #images()} 在本批工具结果之后作为带图消息提交给模型。普通工具继续实现 {@link Tool#execute} 即可。
 */
public record ToolResult(
        String text,
        List<String> changedPaths,
        List<String> checks,
        List<Attachment> images) {

    public ToolResult {
        text = Copies.text(text);
        changedPaths = normalized(changedPaths);
        checks = normalized(checks);
        images = images == null ? List.of()
                : images.stream().filter(image -> image != null && image.image()).distinct().toList();
    }

    public ToolResult(String text, List<String> changedPaths, List<String> checks) {
        this(text, changedPaths, checks, List.of());
    }

    public static ToolResult text(String text) {
        return new ToolResult(text, List.of(), List.of(), List.of());
    }

    /**
     * 带图片的结果；失败文本（ERROR 开头）不应携带图片
     */
    public static ToolResult withImages(String text, List<Attachment> images) {
        return new ToolResult(text, List.of(), List.of(), images);
    }

    private static List<String> normalized(List<String> values) {
        return values == null ? List.of()
                : values.stream()
                        .filter(value -> value != null && !value.isBlank())
                        .map(String::strip)
                        .distinct()
                        .toList();
    }
}
