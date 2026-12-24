package com.pilot.core.session;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * 从首条用户消息提取可读标题的纯静态工具，不依赖浏览器或额外模型调用
 */
public final class SessionTitles {

    private static final int MAX_TITLE_CODE_POINTS = 32; // 自动标题最大字符（Unicode 码点）数
    private static final Pattern LEADING_MARKDOWN_PREFIX = Pattern.compile("^(?:#{1,6}\\s+|[-*+]\\s+|\\d+[.)]\\s+)");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Set<String> PLACEHOLDER_TITLES = Set.of("新对话", "新任务", "未命名会话", "New conversation");

    private SessionTitles() {
    }

    /**
     * 取首条非空、非代码块围栏的行并清理 Markdown 前缀与多余空白，超长按码点截断
     */
    public static String from(String input) {
        // 跳过空行和代码块围栏行，取第一行有效正文并去掉标题井号、列表符号
        String text = input == null ? "" : input.strip();
        String firstLine = text.lines()
                .map(String::strip)
                .filter(line -> !line.isBlank())
                .filter(line -> !line.startsWith("```"))
                .map(line -> LEADING_MARKDOWN_PREFIX.matcher(line).replaceFirst(""))
                .findFirst()
                .orElse("");

        // 合并连续空白；纯发图或空文本时给默认标题，超长按 Unicode 码点截断防止劈断 emoji
        String normalized = WHITESPACE.matcher(firstLine).replaceAll(" ").strip();
        if (normalized.isBlank()) {
            return "附件任务";
        }
        int length = normalized.codePointCount(0, normalized.length());
        return length <= MAX_TITLE_CODE_POINTS
                ? normalized
                : normalized.substring(0, normalized.offsetByCodePoints(0, MAX_TITLE_CODE_POINTS)) + "…";
    }

    /**
     * 判断给定标题是否属于可被首条消息覆盖的默认占位标题
     */
    public static boolean placeholder(String title) {
        return title != null && PLACEHOLDER_TITLES.contains(title);
    }
}
