package com.pilot.core.lint;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 只认本次新加的抑制注释。文件里原来就有的不算，避免旧代码把任务卡住；
 * 同时跳过字符串字面量，避免检查器源码或测试夹具中的字面量触发误报。
 */
final class SuppressionScan {
    private static final List<String> COMMENT_MARKERS =
        List.of("eslint-disable", "biome-ignore", "@ts-ignore", "@ts-nocheck", "@ts-expect-error", "noqa",
            "type: ignore", "pyright: ignore", "nolint", "nosonar", "noinspection", "rubocop:disable", "phpcs:disable",
            "phpcs:ignore", "stylelint-disable", "prettier-ignore", "checkstyle:suppress");
    private static final String ANNOTATION_MARKER = "@suppresswarnings";

    private SuppressionScan() {
    }

    static List<String> added(String before, String after) {
        List<String> added = new ArrayList<>();
        BuiltinLint.diffAdded(before, after, SuppressionScan::isSuppression, (number, key) -> {
            if (added.size() < 8) {
                added.add(key);
            }
        });
        return List.copyOf(added);
    }

    private static boolean isSuppression(String line) {
        if (line == null || line.isBlank()) {
            return false;
        }
        SplitLine split = splitCodeAndComment(line);
        if (split.codeWithoutStrings().toLowerCase(Locale.ROOT).contains(ANNOTATION_MARKER)) {
            return true;
        }
        String commentLower = split.comment().toLowerCase(Locale.ROOT);
        if (commentLower.isEmpty()) {
            return false;
        }
        for (String marker : COMMENT_MARKERS) {
            if (commentLower.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private record SplitLine(String codeWithoutStrings, String comment) {
    }

    /** 将单行拆为「去字符串后的代码段」与「注释段」，支持单行/块注释、井号、双横线、HTML 注释及字符串字面量。 */
    private static SplitLine splitCodeAndComment(String line) {
        String trimmed = line.stripLeading();
        if (trimmed.startsWith("*") && !trimmed.startsWith("*/")) {
            return new SplitLine("", trimmed);
        }
        StringBuilder code = new StringBuilder();
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (quote != 0) {
                if (escaped) {
                    escaped = false;
                    continue;
                }
                if (ch == '\\' && quote != '`') {
                    escaped = true;
                    continue;
                }
                if (ch == quote) {
                    quote = 0;
                }
                continue;
            }
            if (ch == '"' || ch == '\'' || ch == '`') {
                quote = ch;
                continue;
            }
            if (ch == '#'
                || (ch == '/' && i + 1 < line.length() && (line.charAt(i + 1) == '/' || line.charAt(i + 1) == '*'))
                || (ch == '-' && i + 1 < line.length() && line.charAt(i + 1) == '-')
                || (ch == '<' && line.startsWith("<!--", i))) {
                return new SplitLine(code.toString(), line.substring(i));
            }
            code.append(ch);
        }
        return new SplitLine(code.toString(), "");
    }
}
