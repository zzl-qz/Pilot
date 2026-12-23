package com.pilot.core.lint;

import lombok.Getter;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 新增 lint 抑制注释扫描器：仅拦截本次新增的抑制注释或属性，旧代码原有抑制不阻塞任务；
 * 按文件扩展名识别注释语法并跳过字符串字面量，防止误报检查器源码或正常字面量
 */
final class SuppressionScan {

    private static final int MAX_SUPPRESSIONS = 8; // 单文件最多上报的新增抑制行数
    private static final List<String> COMMENT_MARKERS = List.of(
            "eslint-disable", "biome-ignore", "@ts-ignore", "@ts-nocheck", "@ts-expect-error", "noqa",
            "type: ignore", "pyright: ignore", "nolint", "nosonar", "noinspection", "rubocop:disable",
            "phpcs:disable", "phpcs:ignore", "stylelint-disable", "prettier-ignore", "checkstyle:suppress");
    private static final String ANNOTATION_MARKER = "@suppresswarnings"; // Java/Kotlin 抑制注解关键字
    private static final String RUST_ALLOW_MARKER = "#[allow("; // Rust 抑制 lint 属性前缀
    private static final Set<String> SLASH_EXTS = Set.of(
            "java", "kt", "kts", "js", "jsx", "mjs", "cjs", "ts", "tsx", "mts", "cts", "go", "rs",
            "c", "cc", "cpp", "h", "hpp", "cs", "swift", "scala", "groovy", "gradle", "dart",
            "css", "scss", "less", "php");
    private static final Set<String> HASH_EXTS = Set.of(
            "py", "pyi", "sh", "bash", "zsh", "rb", "rake", "yml", "yaml", "toml", "pl", "r");
    private static final Set<String> DASH_EXTS = Set.of("sql", "lua", "hs", "elm", "ada");
    private static final Set<String> HTML_EXTS = Set.of("html", "htm", "xml", "svg", "vue", "svelte", "md", "mdx");

    private SuppressionScan() {
    }

    static List<String> added(String before, String after) {
        return added("", before, after);
    }

    /**
     * 按文件路径对应的注释语法，返回本次新增的抑制注释/属性行列表
     */
    static List<String> added(String filePath, String before, String after) {
        CommentSyntax syntax = CommentSyntax.forPath(filePath);
        boolean allowRustAttr = filePath != null && filePath.toLowerCase(Locale.ROOT).endsWith(".rs");
        List<String> added = new ArrayList<>();
        BuiltinLint.diffAdded(before, after, line -> isSuppression(line, syntax, allowRustAttr), (number, key) -> {
            if (added.size() < MAX_SUPPRESSIONS) {
                added.add(key);
            }
        });
        return List.copyOf(added);
    }

    private static boolean isSuppression(String line, CommentSyntax syntax, boolean allowRustAttr) {
        if (line == null || line.isBlank()) {
            return false;
        }
        SplitLine split = splitCodeAndComment(line, syntax);
        String codeLower = split.getCodeWithoutStrings().toLowerCase(Locale.ROOT);
        if (codeLower.contains(ANNOTATION_MARKER) || (allowRustAttr && codeLower.contains(RUST_ALLOW_MARKER))) {
            return true;
        }
        String commentLower = split.getComment().toLowerCase(Locale.ROOT);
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

    /**
     * 将单行拆为「去字符串后的代码段」与「注释段」，按语言注释语法解析并跳过字符串字面量
     */
    private static SplitLine splitCodeAndComment(String line, CommentSyntax syntax) {
        String trimmed = line.stripLeading();
        if (syntax.isSlash() && trimmed.startsWith("*") && !trimmed.startsWith("*/")) {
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
            if (startsCommentAt(line, i, ch, syntax)) {
                return new SplitLine(code.toString(), line.substring(i));
            }
            code.append(ch);
        }
        return new SplitLine(code.toString(), "");
    }

    private static boolean startsCommentAt(String line, int index, char ch, CommentSyntax syntax) {
        if (syntax.isHash() && ch == '#') {
            return true;
        }
        if (syntax.isSlash() && ch == '/' && index + 1 < line.length()
                && (line.charAt(index + 1) == '/' || line.charAt(index + 1) == '*')) {
            return true;
        }
        if (syntax.isDash() && ch == '-' && index + 1 < line.length() && line.charAt(index + 1) == '-') {
            return true;
        }
        return syntax.isHtml() && ch == '<' && line.startsWith("<!--", index);
    }

    @Getter
    private static class CommentSyntax {
        private static final CommentSyntax ALL = new CommentSyntax(true, true, true, true);

        private final boolean slash; // 是否支持 // 与 /* */ 注释
        private final boolean hash; // 是否支持 # 注释
        private final boolean dash; // 是否支持 -- 注释
        private final boolean html; // 是否支持 <!-- --> 注释

        CommentSyntax(boolean slash, boolean hash, boolean dash, boolean html) {
            this.slash = slash;
            this.hash = hash;
            this.dash = dash;
            this.html = html;
        }

        static CommentSyntax forPath(String filePath) {
            if (filePath == null || filePath.isBlank()) {
                return ALL;
            }
            int dot = filePath.lastIndexOf('.');
            if (dot < 0 || dot == filePath.length() - 1) {
                return ALL;
            }
            String ext = filePath.substring(dot + 1).toLowerCase(Locale.ROOT);
            if ("php".equals(ext)) {
                return new CommentSyntax(true, true, false, true);
            }
            boolean slash = SLASH_EXTS.contains(ext);
            boolean hash = HASH_EXTS.contains(ext);
            boolean dash = DASH_EXTS.contains(ext);
            boolean html = HTML_EXTS.contains(ext);
            if (!slash && !hash && !dash && !html) {
                return ALL;
            }
            return new CommentSyntax(slash, hash, dash, html);
        }
    }

    @Getter
    private static class SplitLine {
        private final String codeWithoutStrings; // 剔除字符串字面量后的代码前缀
        private final String comment; // 该行识别出的注释正文

        SplitLine(String codeWithoutStrings, String comment) {
            this.codeWithoutStrings = codeWithoutStrings;
            this.comment = comment;
        }
    }
}
