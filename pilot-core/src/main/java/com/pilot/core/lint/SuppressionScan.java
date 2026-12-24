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
            "phpcs:disable", "phpcs:ignore", "stylelint-disable", "prettier-ignore", "checkstyle:suppress"); // 注释体中禁止新增的各语言 lint 闭嘴标记
    private static final String ANNOTATION_MARKER = "@suppresswarnings"; // Java/Kotlin 抑制注解关键字
    private static final String RUST_ALLOW_MARKER = "#[allow("; // Rust 抑制 lint 属性前缀
    private static final Set<String> SLASH_EXTS = Set.of(
            "java", "kt", "kts", "js", "jsx", "mjs", "cjs", "ts", "tsx", "mts", "cts", "go", "rs",
            "c", "cc", "cpp", "h", "hpp", "cs", "swift", "scala", "groovy", "gradle", "dart",
            "css", "scss", "less", "php"); // 使用 // 与 /* */ 注释的语言扩展名
    private static final Set<String> HASH_EXTS = Set.of(
            "py", "pyi", "sh", "bash", "zsh", "rb", "rake", "yml", "yaml", "toml", "pl", "r"); // 使用 # 注释的语言扩展名
    private static final Set<String> DASH_EXTS = Set.of("sql", "lua", "hs", "elm", "ada"); // 使用 -- 注释的语言扩展名
    private static final Set<String> HTML_EXTS = Set.of("html", "htm", "xml", "svg", "vue", "svelte", "md", "mdx"); // 使用 <!-- --> 注释的标记语言扩展名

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

    /** 判断单行是否属于 lint 抑制语句：代码段查 @SuppressWarnings/#[allow(，注释段查闭嘴标记 */
    private static boolean isSuppression(String line, CommentSyntax syntax, boolean allowRustAttr) {
        if (line == null || line.isBlank()) {
            return false;
        }
        // 1. 先按注释语法拆开代码与注释，代码里出现 @SuppressWarnings 或 Rust #[allow( 直接命中
        SplitLine split = splitCodeAndComment(line, syntax);
        String codeLower = split.getCodeWithoutStrings().toLowerCase(Locale.ROOT);
        if (codeLower.contains(ANNOTATION_MARKER) || (allowRustAttr && codeLower.contains(RUST_ALLOW_MARKER))) {
            return true;
        }

        // 2. 再检查注释正文是否含 eslint-disable / noqa / nolint 等抑制关键字（避免把字符串常量里的字面量误报）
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
        // 块注释续行（以 * 开头但不是闭合 */）整行直接按注释处理
        String trimmed = line.stripLeading();
        if (syntax.isSlash() && trimmed.startsWith("*") && !trimmed.startsWith("*/")) {
            return new SplitLine("", trimmed);
        }

        // 逐字符扫描：跳过单/双/反引号字符串与转义字符，只把真正出现在字符串外的注释起点作为分界
        StringBuilder code = new StringBuilder();
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (quote != 0 && escaped) {
                escaped = false;
                continue;
            }
            if (quote != 0 && ch == '\\' && quote != '`') {
                escaped = true;
                continue;
            }
            if (quote != 0 && ch == quote) {
                quote = 0;
                continue;
            }
            if (quote != 0) continue;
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

    /** 判断当前字符位置是否命中该语言启用的某种注释起始符（# / // / /* / -- / <!--） */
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

    /** 按文件扩展名映射得到的注释语法开关集合 */
    @Getter
    private static class CommentSyntax {
        private static final CommentSyntax ALL = new CommentSyntax(true, true, true, true); // 未知扩展名时启用全部注释语法兜底

        private final boolean slash; // 是否支持 // 与 /* */ 注释
        private final boolean hash; // 是否支持 # 注释
        private final boolean dash; // 是否支持 -- 注释
        private final boolean html; // 是否支持 <!-- --> 注释

        /** 构造指定语言的注释语法组合 */
        CommentSyntax(boolean slash, boolean hash, boolean dash, boolean html) {
            this.slash = slash;
            this.hash = hash;
            this.dash = dash;
            this.html = html;
        }

        /** 按文件路径扩展名推导注释语法；PHP 同时支持 //、# 和 HTML 注释，未识别扩展名回退全量识别 */
        static CommentSyntax forPath(String filePath) {
            if (filePath == null || filePath.isBlank()) {
                return ALL;
            }
            int dot = filePath.lastIndexOf('.');
            if (dot < 0 || dot == filePath.length() - 1) {
                return ALL;
            }
            // PHP 混写场景特殊处理，其余语言按扩展名表精确开启对应注释前缀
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

    /** 单行代码拆分后的「去字符串代码段 + 注释段」视图 */
    @Getter
    private static class SplitLine {
        private final String codeWithoutStrings; // 剔除字符串字面量后的代码前缀
        private final String comment; // 该行识别出的注释正文

        /** 构造单行拆分结果 */
        SplitLine(String codeWithoutStrings, String comment) {
            this.codeWithoutStrings = codeWithoutStrings;
            this.comment = comment;
        }
    }
}
