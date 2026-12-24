package com.pilot.server.pipeline;

import java.util.List;
import java.util.Locale;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 一份选择器写清楚去哪些文件里、用什么方式找代码，以及每处命中带多少上下文。
 * 项目规则可以保存到 {@code .pilot/selectors/} 跟着代码一起提交。
 */
public record SelectorDefinition(String name, String version, String description, String kind, String language,
    List<String> includeGlobs, List<String> excludeGlobs, String pattern, String symbolKind, int contextLines,
    int maxCandidates, String source) {

    public static final String KIND_REGEX = "regex"; // 正则与上下文窗口匹配引擎
    public static final String KIND_SYMBOL = "symbol"; // 跨语言结构化符号提取匹配引擎
    public static final String KIND_AST_GREP = "ast_grep"; // 外部 ast-grep（Tree-sitter）引擎

    public static final int DEFAULT_CONTEXT_LINES = 3; // 默认正则命中前后上下文行数
    public static final int DEFAULT_MAX_CANDIDATES = 200; // 默认单次最大候选数量

    /** 允许只看命中行，也给上下文行数和候选总量设上限，避免一份规则带回太多代码。 */
    public SelectorDefinition {
        name = Checks.isNotBlank(name, "选择器名称不能为空");
        version = version == null || version.isBlank() ? "1.0" : version.strip();
        description = Copies.trimmed(description);
        kind = normalizeKind(kind);
        language = Copies.trimmed(language).toLowerCase(Locale.ROOT);
        includeGlobs = Copies.list(includeGlobs);
        excludeGlobs = Copies.list(excludeGlobs);
        pattern = Checks.isNotBlank(pattern, "选择器 pattern 不能为空");
        symbolKind = Copies.trimmed(symbolKind).toLowerCase(Locale.ROOT);
        contextLines = contextLines < 0 ? DEFAULT_CONTEXT_LINES : Math.min(contextLines, 20);
        maxCandidates = maxCandidates <= 0 ? DEFAULT_MAX_CANDIDATES : Math.min(maxCandidates, 1_000);
        source = source == null || source.isBlank() ? "project" : source.strip().toLowerCase(Locale.ROOT);
    }

    /** 未指定时按正则处理，常见的语法树写法统一交给 ast-grep。 */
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
