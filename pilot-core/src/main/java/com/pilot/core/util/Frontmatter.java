package com.pilot.core.util;

import java.util.List;

import org.yaml.snakeyaml.LoaderOptions;

import com.pilot.kit.util.Checks;

/**
 * Markdown 头部 YAML frontmatter 的分隔与安全加载参数。
 *
 * <p>技能说明与代理定义来自用户可写目录，两边必须是同一套解析边界：先按 {@code ---} 拆出头部，
 * 再用 {@link #loaderOptions(int)} 限制别名、嵌套与码点，避免一份文件把解析器拖垮。
 */
public final class Frontmatter {
    /** 头部长度上限；两处调用共享，避免一边 16k、另一边无上限。 */
    public static final int MAX_HEADER_CHARS = 16_384;

    private Frontmatter() {
    }

    /** 拆分后的头部行与正文；正文已裁剪首尾空白。 */
    public record Split(List<String> headerLines, String body) {
    }

    /** 去掉 BOM，要求首行是 {@code ---} 且存在结束分隔符；{@code label} 用于错误信息。 */
    public static Split split(String text, String label) {
        String normalized = text == null ? "" : text;
        if (normalized.startsWith("\ufeff")) {
            normalized = normalized.substring(1);
        }
        List<String> lines = normalized.lines().toList();
        Checks.isTrue(!lines.isEmpty() && "---".equals(lines.getFirst().strip()),
            () -> new IllegalArgumentException(label + " 必须以 --- 开头声明 frontmatter"));
        int end = -1;
        for (int i = 1; i < lines.size(); i++) {
            if ("---".equals(lines.get(i).strip())) {
                end = i;
                break;
            }
        }
        Checks.isTrue(end >= 0, () -> new IllegalArgumentException("frontmatter 缺少结束分隔符 ---"));
        return new Split(List.copyOf(lines.subList(1, end)),
            String.join("\n", lines.subList(end + 1, lines.size())).strip());
    }

    /** 不可信 frontmatter 的 YAML 安全参数：禁重复键并限制别名、嵌套与码点。 */
    public static LoaderOptions loaderOptions(int codePointLimit) {
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(20);
        options.setNestingDepthLimit(20);
        options.setCodePointLimit(codePointLimit);
        return options;
    }
}
