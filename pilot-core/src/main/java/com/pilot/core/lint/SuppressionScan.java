package com.pilot.core.lint;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 只认本次新加的抑制注释。文件里原来就有的不算，避免旧代码把任务卡住；
 * 按文件扩展名区分注释语法并跳过字符串字面量，避免检查器源码或无关语法触发误报。
 */
final class SuppressionScan {
    private static final List<String> COMMENT_MARKERS =
        List.of("eslint-disable", "biome-ignore", "@ts-ignore", "@ts-nocheck", "@ts-expect-error", "noqa",
            "type: ignore", "pyright: ignore", "nolint", "nosonar", "noinspection", "rubocop:disable", "phpcs:disable",
            "phpcs:ignore", "stylelint-disable", "prettier-ignore", "checkstyle:suppress");
    private static final String ANNOTATION_MARKER = "@suppresswarnings";
    private static final String RUST_ALLOW_MARKER = "#[allow(";
    private static final Set<String> SLASH_EXTS =
        Set.of("java", "kt", "kts", "js", "jsx", "mjs", "cjs", "ts", "tsx", "mts", "cts", "go", "rs", "c", "cc", "cpp",
            "h", "hpp", "cs", "swift", "scala", "groovy", "gradle", "dart", "css", "scss", "less", "php");
    private static final Set<String> HASH_EXTS =
        Set.of("py", "pyi", "sh", "bash", "zsh", "rb", "rake", "yml", "yaml", "toml", "pl", "r");
    private static final Set<String> DASH_EXTS = Set.of("sql", "lua", "hs", "elm", "ada");
    private static final Set<String> HTML_EXTS = Set.of("html", "htm", "xml", "svg", "vue", "svelte", "md", "mdx");

    private record CommentSyntax(boolean slash, boolean hash, boolean dash, boolean html) {
        static CommentSyntax forPath(String filePath) {
            if (filePath == null || filePath.isBlank()) {
                return new CommentSyntax(true, true, true, true);
            }
            int dot = filePath.lastIndexOf('.');
            if (dot < 0 || dot == filePath.length() - 1) {
                return new CommentSyntax(true, true, true, true);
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
                return new CommentSyntax(true, true, true, true);
            }
            return new CommentSyntax(slash, hash, dash, html);
        }
    }

    private SuppressionScan() {
    }

    static List<String> added(String before, String after) {
        return added("", before, after);
    }

    static List<String> added(String filePath, String before, String after) {
        CommentSyntax syntax = CommentSyntax.forPath(filePath);
        boolean allowRustAttr = filePath != null && filePath.toLowerCase(Locale.ROOT).endsWith(".rs");
        List<String> added = new ArrayList<>();
        BuiltinLint.diffAdded(before, after, line -> isSuppression(line, syntax, allowRustAttr), (number, key) -> {
            if (added.size() < 8) {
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
        String codeLower = split.codeWithoutStrings().toLowerCase(Locale.ROOT);
        if (codeLower.contains(ANNOTATION_MARKER) || (allowRustAttr && codeLower.contains(RUST_ALLOW_MARKER))) {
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

    /** 将单行拆为「去字符串后的代码段」与「注释段」，按文件语言注释语法解析并跳过字符串字面量。 */
    private static SplitLine splitCodeAndComment(String line, CommentSyntax syntax) {
        String trimmed = line.stripLeading();
        if (syntax.slash() && trimmed.startsWith("*") && !trimmed.startsWith("*/")) {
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
        if (syntax.hash() && ch == '#') {
            return true;
        }
        if (syntax.slash() && ch == '/' && index + 1 < line.length()
            && (line.charAt(index + 1) == '/' || line.charAt(index + 1) == '*')) {
            return true;
        }
        if (syntax.dash() && ch == '-' && index + 1 < line.length() && line.charAt(index + 1) == '-') {
            return true;
        }
        return syntax.html() && ch == '<' && line.startsWith("<!--", index);
    }
}
