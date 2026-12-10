package com.pilot.server.pipeline;

import java.util.List;
import java.util.Locale;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 可持久化、可版本控制的确定性代码选择器定义（存于 {@code .pilot/selectors/<name>.yaml}）。
 *
 * <p>支持三种确定性选择引擎：
 * <ul>
 *   <li>{@code regex}：跨平台确定性正则 + 上下文窗口匹配；</li>
 *   <li>{@code symbol}：基于 {@code CodeIndex} 跨语言结构化符号提取器（类/方法/函数/接口/测试）的 AST 级匹配；</li>
 *   <li>{@code ast_grep}：优先调用本机 {@code ast-grep}/{@code sg}（Tree-sitter）CLI，不可用时显式标注并回退内置结构/正则匹配。</li>
 * </ul>
 */
public record SelectorDefinition(String name, String version, String description, String kind, String language,
    List<String> includeGlobs, List<String> excludeGlobs, String pattern, String symbolKind, int contextLines,
    int maxCandidates, String source) {

    public static final String KIND_REGEX = "regex";
    public static final String KIND_SYMBOL = "symbol";
    public static final String KIND_AST_GREP = "ast_grep";

    public static final int DEFAULT_CONTEXT_LINES = 3;
    public static final int DEFAULT_MAX_CANDIDATES = 200;

    public SelectorDefinition {
        name = Checks.isNotBlank(name, () -> new IllegalArgumentException("选择器名称不能为空")).strip();
        version = version == null || version.isBlank() ? "1.0" : version.strip();
        description = Copies.trimmed(description);
        kind = normalizeKind(kind);
        language = Copies.trimmed(language).toLowerCase(Locale.ROOT);
        includeGlobs = Copies.list(includeGlobs);
        excludeGlobs = Copies.list(excludeGlobs);
        pattern = Checks.isNotBlank(pattern, () -> new IllegalArgumentException("选择器 pattern 不能为空")).strip();
        symbolKind = Copies.trimmed(symbolKind).toLowerCase(Locale.ROOT);
        contextLines = contextLines < 0 ? DEFAULT_CONTEXT_LINES : Math.min(contextLines, 20);
        maxCandidates = maxCandidates <= 0 ? DEFAULT_MAX_CANDIDATES : Math.min(maxCandidates, 1_000);
        source = source == null || source.isBlank() ? "project" : source.strip().toLowerCase(Locale.ROOT);
    }

    private static String normalizeKind(String raw) {
        if (raw == null || raw.isBlank()) {
            return KIND_REGEX;
        }
        String normalized = raw.strip().toLowerCase(Locale.ROOT).replace('-', '_');
        return switch (normalized) {
            case KIND_REGEX, KIND_SYMBOL, KIND_AST_GREP -> normalized;
            case "tree_sitter", "treesitter", "ast" -> KIND_AST_GREP;
            default -> throw new IllegalArgumentException("不支持的选择器类型：" + raw + "（可用：regex / symbol / ast_grep）");
        };
    }
}
